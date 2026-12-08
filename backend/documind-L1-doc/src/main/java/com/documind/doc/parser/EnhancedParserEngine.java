package com.documind.doc.parser;

import com.documind.foundation.file.FileFormats;
import com.documind.foundation.http.PublicFileHttpClient;
import com.fasterxml.jackson.databind.*;

import okhttp3.*;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;

/** One external-enhancement engine; provider protocols remain private to this adapter. */
@Component
public class EnhancedParserEngine implements DocumentParserEngine {
    private static final Set<String> PROVIDERS =
            Set.of("mineru", "mineru_cloud", "paddleocr_vl", "paddleocr_vl_cloud");
    private static final OkHttpClient FALLBACK_HTTP = new OkHttpClient();
    private final DocumentParsingProperties properties;
    private final ObjectMapper json;
    private final PublicFileHttpClient downloads;
    private final OkHttpClient sharedHttp;

    public EnhancedParserEngine(
            DocumentParsingProperties properties,
            ObjectMapper json,
            PublicFileHttpClient downloads) {
        this(properties, json, downloads, FALLBACK_HTTP);
    }

    @Autowired
    public EnhancedParserEngine(
            DocumentParsingProperties properties,
            ObjectMapper json,
            PublicFileHttpClient downloads,
            @Qualifier("syncHttpClient") OkHttpClient sharedHttp) {
        this.properties = properties;
        this.json = json;
        this.downloads = downloads;
        this.sharedHttp = sharedHttp;
    }

    public String name() {
        return "enhanced";
    }

    public Set<String> formats() {
        return Set.of("pdf", "png", "jpg", "bmp", "tiff");
    }

    public Map<String, Object> capability() {
        var config = properties.getEnhanced();
        boolean ready = !config.getEndpoint().isBlank() && PROVIDERS.contains(config.getProvider());
        if (config.getProvider().endsWith("_cloud")) ready &= !config.getApiKey().isBlank();
        return Map.of(
                "name",
                name(),
                "description",
                "外部增强解析",
                "file_types",
                formats(),
                "available",
                ready,
                "ocr",
                true,
                "provider",
                config.getProvider(),
                "unavailable_reason",
                ready ? "" : "外部增强服务地址、协议或凭据未配置");
    }

    public String revision() {
        var config = properties.getEnhanced();
        return config.getProvider()
                + ":"
                + config.getEndpoint()
                + ":"
                + config.getProtocol()
                + ":"
                + config.getModel()
                + ":"
                + config.getRevision();
    }

    public DocumentExtraction parse(
            InputStream input, String filename, String format, Map<String, String> options)
            throws Exception {
        if (!Boolean.TRUE.equals(capability().get("available"))) throw new IOException("外部增强引擎未配置");
        byte[] bytes = input.readNBytes(Math.toIntExact(properties.getMaxFileBytes() + 1));
        if (bytes.length > properties.getMaxFileBytes()) throw new IOException("文件超过增强解析大小上限");
        var session = new Session();
        var parsed =
                switch (properties.getEnhanced().getProvider()) {
                    case "mineru" ->
                            properties.getEnhanced().getProtocol().equals("v1")
                                    ? mineruV1(session, bytes, filename, format, options)
                                    : mineru(session, bytes, filename, format, options);
                    case "mineru_cloud" -> mineruCloud(session, bytes, filename, options);
                    case "paddleocr_vl" -> {
                        var response =
                                session.post(
                                        "/layout-parsing",
                                        Map.of(
                                                "file",
                                                Base64.getEncoder().encodeToString(bytes),
                                                "fileType",
                                                format.equals("pdf") ? 0 : 1,
                                                "visualize",
                                                false,
                                                "useChartRecognition",
                                                true));
                        checkError(response);
                        yield paddle(response.path("result").path("layoutParsingResults"), session);
                    }
                    case "paddleocr_vl_cloud" -> paddleCloud(session, bytes, filename, format);
                    default -> throw new IOException("未知的外部增强提供者");
                };
        if (FileFormats.mime(format).startsWith("image/")) {
            String ref = "images/original." + format, prefix = "![原图](" + ref + ")\n\n";
            var assets = new ArrayList<>(parsed.assets());
            assets.add(
                    new DocumentExtraction.Asset(
                            ExtractionResults.sha256(bytes),
                            ref,
                            FileFormats.mime(format),
                            "",
                            "original_image",
                            bytes));
            var blocks =
                    parsed.sourceBlocks().stream()
                            .map(
                                    b ->
                                            new DocumentExtraction.SourceBlock(
                                                    b.start()
                                                            + prefix.codePointCount(
                                                                    0, prefix.length()),
                                                    b.end()
                                                            + prefix.codePointCount(
                                                                    0, prefix.length()),
                                                    b.locator()))
                            .toList();
            parsed =
                    new DocumentExtraction(
                            prefix + parsed.markdown(),
                            parsed.engine(),
                            parsed.metadata(),
                            blocks,
                            assets);
        }
        return parsed;
    }

    private DocumentExtraction mineru(
            Session s, byte[] data, String filename, String format, Map<String, String> options)
            throws Exception {
        var form =
                new MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart(
                                "files",
                                safeName(filename, format),
                                RequestBody.create(data, MediaType.get(FileFormats.mime(format))))
                        .addFormDataPart("return_md", "true")
                        .addFormDataPart("return_images", "true")
                        .addFormDataPart("return_content_list", "true")
                        .addFormDataPart("response_format_zip", "false")
                        .addFormDataPart("table_enable", "true")
                        .addFormDataPart("formula_enable", "true")
                        .addFormDataPart("parse_method", ocrMode(options))
                        .build();
        var response = s.request("POST", s.base + "/file_parse", form, true);
        JsonNode parsed = json.readTree(response), entry = parsed.path("results");
        if (entry.isObject()) entry = entry.elements().hasNext() ? entry.elements().next() : entry;
        if (entry.isArray()) entry = entry.get(0);
        if (entry.isMissingNode()) entry = parsed;
        return mineruResult(entry, Map.of(), s);
    }

    private DocumentExtraction mineruCloud(
            Session s, byte[] data, String filename, Map<String, String> options) throws Exception {
        var applied =
                s.post(
                        "/file-urls/batch",
                        Map.of(
                                "files",
                                List.of(
                                        Map.of(
                                                "name",
                                                safeName(filename, "pdf"),
                                                "data_id",
                                                UUID.randomUUID().toString())),
                                "model_version",
                                "vlm",
                                "enable_formula",
                                true,
                                "enable_table",
                                true,
                                "is_ocr",
                                !options.getOrDefault("ocr_mode", "auto").equals("off")));
        checkError(applied);
        String id = required(applied.path("data"), "batch_id");
        String target = applied.path("data").path("file_urls").path(0).asText();
        s.request(
                "PUT",
                target,
                RequestBody.create(data, MediaType.get("application/octet-stream")),
                false);
        while (true) {
            var status = s.get("/extract-results/batch/" + id);
            checkError(status);
            var entry = status.path("data").path("extract_result");
            if (entry.isArray()) entry = entry.path(0);
            if (entry.path("state").asText().equals("failed"))
                throw new IOException("MinerU Cloud 任务失败");
            if (entry.path("state").asText().equals("done")) {
                String url = entry.path("full_zip_url").asText();
                return url.isBlank()
                        ? mineruResult(entry, Map.of(), s)
                        : archive(s.download(url), s);
            }
            s.pause();
        }
    }

    private DocumentExtraction mineruV1(
            Session s, byte[] data, String filename, String format, Map<String, String> options)
            throws Exception {
        String sha = ExtractionResults.sha256(data);
        var upload =
                s.post(
                        "/v1/uploads",
                        Map.of(
                                "filename",
                                safeName(filename, format),
                                "bytes",
                                data.length,
                                "mime_type",
                                FileFormats.mime(format),
                                "purpose",
                                "parse",
                                "sha256sum",
                                sha));
        if (!upload.path("status").asText().equals("completed")) {
            String url =
                    URI.create(s.base + "/").resolve(required(upload, "upload_url")).toString();
            Map<String, String> headers =
                    upload.path("upload_headers").isObject()
                            ? json.convertValue(upload.path("upload_headers"), Map.class)
                            : Map.of();
            s.request(
                    upload.path("upload_method").asText("PUT"),
                    url,
                    RequestBody.create(data, MediaType.get("application/octet-stream")),
                    s.sameOrigin(url),
                    headers);
            upload =
                    s.post(
                            "/v1/uploads/" + required(upload, "id") + "/complete",
                            Map.of("sha256sum", sha));
        }
        String fileId = required(upload.path("file"), "id");
        var job =
                s.post(
                        "/v1/parse/jobs",
                        Map.of(
                                "files",
                                List.of(
                                        Map.of(
                                                "source",
                                                Map.of("type", "file_id", "file_id", fileId))),
                                "output_formats",
                                List.of("zip"),
                                "ocr_mode",
                                ocrMode(options)));
        String id = required(job, "job_id");
        try {
            while (true) {
                job = s.get("/v1/parse/jobs/" + id);
                String status = job.path("status").asText();
                if (Set.of("failed", "canceled", "partial").contains(status))
                    throw new IOException("MinerU 任务未完整成功: " + status);
                if (status.equals("completed")) {
                    String zip =
                            required(
                                    job.path("files").path(0).path("output_files").path("zip"),
                                    "file_id");
                    return archive(
                            s.request("GET", s.base + "/v1/files/" + zip + "/content", null, true),
                            s);
                }
                s.pause();
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException
                    || e instanceof java.util.concurrent.TimeoutException
                    || Thread.currentThread().isInterrupted()) {
                s.cancelJob(id);
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new IOException("MinerU 任务已取消，本次任务 ID: " + id, e);
            }
            throw e;
        }
    }

    private DocumentExtraction paddleCloud(Session s, byte[] bytes, String filename, String format)
            throws Exception {
        var body =
                new MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("model", properties.getEnhanced().getModel())
                        .addFormDataPart(
                                "optionalPayload",
                                json.writeValueAsString(Map.of("useChartRecognition", true)))
                        .addFormDataPart(
                                "file",
                                safeName(filename, format),
                                RequestBody.create(bytes, MediaType.get(FileFormats.mime(format))))
                        .build();
        var submitted = json.readTree(s.request("POST", s.base, body, true));
        checkError(submitted);
        String id = required(submitted.path("data"), "jobId");
        while (true) {
            var status = s.get("/" + id);
            checkError(status);
            var result = status.path("data");
            if (result.path("state").asText().equals("failed"))
                throw new IOException("PaddleOCR-VL Cloud 任务失败");
            if (result.path("state").asText().equals("done")) {
                String jsonl =
                        new String(
                                s.download(required(result.path("resultUrl"), "jsonUrl")),
                                StandardCharsets.UTF_8);
                var pages = json.createArrayNode();
                for (String line : jsonl.split("\\R"))
                    if (!line.isBlank())
                        for (var page :
                                json.readTree(line).path("result").path("layoutParsingResults"))
                            pages.add(page);
                return paddle(pages, s);
            }
            s.pause();
        }
    }

    private DocumentExtraction paddle(JsonNode pages, Session session) throws Exception {
        var text = new StringBuilder();
        var units = new ArrayList<SourceAnchorAligner.Unit>();
        var assets = new ArrayList<DocumentExtraction.Asset>();
        int page = 0;
        for (var item : pages) {
            page++;
            String markdown = item.path("markdown").path("text").asText();
            if (!text.isEmpty()) text.append("\n\n");
            text.append(markdown);
            var images = item.path("markdown").path("images").fields();
            while (images.hasNext()) {
                var image = images.next();
                assets.add(asset(image.getKey(), image.getValue().asText(), session));
            }
            var layout = item.path("prunedResult").path("parsing_res_list");
            double width = item.path("prunedResult").path("width").asDouble(),
                    height = item.path("prunedResult").path("height").asDouble();
            if (layout.isArray() && !layout.isEmpty() && width > 0 && height > 0) {
                for (var unit : layout) {
                    var locator = new LinkedHashMap<String, Object>();
                    locator.put("type", "pdf");
                    locator.put("page", page);
                    var box = unit.path("block_bbox");
                    if (box.size() == 4
                            && box.get(2).asDouble() > box.get(0).asDouble()
                            && box.get(3).asDouble() > box.get(1).asDouble())
                        locator.put(
                                "bbox",
                                List.of(
                                        clamp(box.get(0).asDouble() / width),
                                        clamp(box.get(1).asDouble() / height),
                                        clamp(box.get(2).asDouble() / width),
                                        clamp(box.get(3).asDouble() / height)));
                    units.add(
                            new SourceAnchorAligner.Unit(
                                    org.jsoup.Jsoup.parseBodyFragment(
                                                    unit.path("block_content").asText())
                                            .text(),
                                    locator));
                }
            } else
                for (String paragraph : markdown.split("\n\n"))
                    if (!paragraph.isBlank())
                        units.add(
                                new SourceAnchorAligner.Unit(
                                        paragraph, Map.of("type", "pdf", "page", page)));
        }
        return new DocumentExtraction(
                text.toString(),
                name(),
                Map.of(
                        "provider",
                        properties.getEnhanced().getProvider(),
                        "page_count",
                        page,
                        "ocr_complete",
                        true),
                SourceAnchorAligner.align(text.toString(), units),
                assets);
    }

    private static double clamp(double value) {
        return Math.max(0, Math.min(1, value));
    }

    private DocumentExtraction mineruResult(
            JsonNode entry, Map<String, byte[]> files, Session session) throws Exception {
        String markdown =
                entry.path("md_content")
                        .asText(entry.path("markdown").asText(entry.path("content").asText("")));
        var assets = new ArrayList<DocumentExtraction.Asset>();
        var images = entry.path("images").fields();
        while (images.hasNext()) {
            var image = images.next();
            assets.add(asset(image.getKey(), image.getValue().asText(), session));
        }
        for (var file : files.entrySet())
            if (FileFormats.mime(FileFormats.extension(file.getKey())).startsWith("image/")) {
                String ref = file.getKey();
                if (markdown.contains(ref))
                    assets.add(
                            new DocumentExtraction.Asset(
                                    ExtractionResults.sha256(file.getValue()),
                                    ref,
                                    FileFormats.mime(FileFormats.extension(ref)),
                                    "",
                                    "enhanced_image",
                                    file.getValue()));
                else if (markdown.contains("images/" + ref.substring(ref.lastIndexOf('/') + 1))) {
                    ref = "images/" + ref.substring(ref.lastIndexOf('/') + 1);
                    assets.add(
                            new DocumentExtraction.Asset(
                                    ExtractionResults.sha256(file.getValue()),
                                    ref,
                                    FileFormats.mime(FileFormats.extension(ref)),
                                    "",
                                    "enhanced_image",
                                    file.getValue()));
                }
            }
        var units = new ArrayList<SourceAnchorAligner.Unit>();
        var list = entry.path("content_list");
        if (list.isTextual()) list = json.readTree(list.asText());
        int index = 0;
        for (var item : list) {
            if (!item.has("page_idx") || item.path("page_idx").asInt(-1) < 0) continue;
            var content = new StringBuilder(item.path("text").asText());
            for (String field : List.of("table_caption", "image_caption", "list_items")) {
                var value = item.path(field);
                if (value.isArray())
                    for (var part : value) content.append(' ').append(part.asText());
                else if (value.isTextual()) content.append(' ').append(value.asText());
            }
            content.append(' ')
                    .append(
                            org.jsoup.Jsoup.parseBodyFragment(item.path("table_body").asText())
                                    .text())
                    .append(' ')
                    .append(item.path("code_body").asText());
            var locator = new LinkedHashMap<String, Object>();
            locator.put("type", "pdf");
            locator.put("page", item.path("page_idx").asInt() + 1);
            locator.put(
                    "source_id", "mineru:legacy:" + item.path("page_idx").asInt() + ":" + index++);
            var box = item.path("bbox");
            if (validBox(box, 1000))
                locator.put(
                        "bbox",
                        List.of(
                                box.get(0).asDouble() / 1000,
                                box.get(1).asDouble() / 1000,
                                box.get(2).asDouble() / 1000,
                                box.get(3).asDouble() / 1000));
            units.add(new SourceAnchorAligner.Unit(content.toString(), locator));
        }
        var middle = entry.path("middle_json");
        if (middle.path("schema").asText().equals("docvortex.middle")
                && middle.path("schema_version").asText().equals("2.0")) {
            var precise = new ArrayList<SourceAnchorAligner.Unit>();
            int previousPage = -1;
            for (var page : middle.path("pages")) {
                int number = page.path("page_idx").asInt(-1);
                if (number <= previousPage) throw new IOException("MinerU 页面顺序无效");
                previousPage = number;
                int previousBlock = -1;
                for (var block : page.path("blocks")) {
                    int current = block.path("index").asInt(-1);
                    if (current <= previousBlock) throw new IOException("MinerU 结构顺序无效");
                    previousBlock = current;
                    middleUnits(
                            block, number + 1, "mineru:2:" + number + ":" + current, null, precise);
                }
            }
            if (!precise.isEmpty()) units = precise;
        }
        return new DocumentExtraction(
                markdown,
                name(),
                Map.of("provider", properties.getEnhanced().getProvider(), "ocr_complete", true),
                SourceAnchorAligner.align(markdown, units),
                assets);
    }

    private static boolean validBox(JsonNode box, double maximum) {
        return box != null
                && box.size() == 4
                && box.get(0).asDouble() >= 0
                && box.get(1).asDouble() >= 0
                && box.get(2).asDouble() <= maximum
                && box.get(3).asDouble() <= maximum
                && box.get(2).asDouble() > box.get(0).asDouble()
                && box.get(3).asDouble() > box.get(1).asDouble();
    }

    private static void middleUnits(
            JsonNode block,
            int page,
            String id,
            JsonNode parent,
            List<SourceAnchorAligner.Unit> units) {
        var box = block.has("bbox") ? block.get("bbox") : parent;
        String type = block.path("type").asText();
        if (Set.of("list", "index", "table", "image", "chart", "code").contains(type)) {
            int i = 0;
            for (var child : block.path("content"))
                middleUnits(child, page, id + "/" + i++, box, units);
            return;
        }
        var locator = new LinkedHashMap<String, Object>();
        locator.put("type", "pdf");
        locator.put("page", page);
        locator.put("source_id", id);
        if (validBox(box, 1))
            locator.put(
                    "bbox",
                    List.of(
                            box.get(0).asDouble(),
                            box.get(1).asDouble(),
                            box.get(2).asDouble(),
                            box.get(3).asDouble()));
        String content = middleText(block.path("content"));
        if (type.equals("table_body") || type.equals("chart_body"))
            content = org.jsoup.Jsoup.parseBodyFragment(content).text();
        if (!content.isBlank()) units.add(new SourceAnchorAligner.Unit(content, locator));
    }

    private static String middleText(JsonNode value) {
        if (value.isTextual()) return value.asText();
        if (value.isObject()) return middleText(value.path("content"));
        var text = new StringBuilder();
        if (value.isArray()) for (var part : value) text.append(middleText(part));
        return text.toString();
    }

    private DocumentExtraction archive(byte[] bytes, Session s) throws Exception {
        var files = new LinkedHashMap<String, byte[]>();
        long total = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (entry.isDirectory()) continue;
                byte[] data = zip.readNBytes(properties.getMaxResponseBytes() + 1);
                total += data.length;
                if (total > properties.getMaxResponseBytes() || files.size() >= 2000)
                    throw new IOException("增强解析结果解压后超过上限");
                files.put(entry.getName(), data);
            }
        }
        var entry = json.createObjectNode();
        for (var file : files.entrySet()) {
            if (file.getKey().endsWith(".md"))
                entry.put("markdown", new String(file.getValue(), StandardCharsets.UTF_8));
            if (file.getKey().endsWith("content_list.json"))
                entry.set("content_list", json.readTree(file.getValue()));
            if (file.getKey().endsWith("middle_json.json"))
                entry.set("middle_json", json.readTree(file.getValue()));
        }
        return mineruResult(entry, files, s);
    }

    private DocumentExtraction.Asset asset(String ref, String encoded, Session session)
            throws Exception {
        byte[] data;
        if (encoded.startsWith("http://") || encoded.startsWith("https://"))
            data = session.download(encoded);
        else
            data =
                    Base64.getDecoder()
                            .decode(
                                    encoded.startsWith("data:")
                                            ? encoded.substring(encoded.indexOf(',') + 1)
                                            : encoded);
        var format =
                FileFormats.detect(new BufferedInputStream(new ByteArrayInputStream(data)), ref);
        if (!format.mimeType().startsWith("image/")) throw new IOException("增强引擎返回的资产不是图片");
        return new DocumentExtraction.Asset(
                ExtractionResults.sha256(data), ref, format.mimeType(), "", "enhanced_image", data);
    }

    private static String required(JsonNode node, String key) throws IOException {
        String result = node.path(key).asText();
        if (result.isBlank()) throw new IOException("解析服务缺少字段: " + key);
        return result;
    }

    private static void checkError(JsonNode node) throws IOException {
        if (node.path("code").asInt() != 0 || node.path("errorCode").asInt() != 0)
            throw new IOException("外部解析服务返回错误");
    }

    private static String ocrMode(Map<String, String> options) {
        return switch (options.getOrDefault("ocr_mode", "auto")) {
            case "always" -> "ocr";
            case "off" -> "txt";
            default -> "auto";
        };
    }

    private static String safeName(String name, String format) {
        return (name == null ? "document" : name.replaceAll("[\\r\\n\"/\\\\]", "_")) + "." + format;
    }

    private final class Session {
        final String base = properties.getEnhanced().getEndpoint().replaceAll("/+$", "");
        final long deadline =
                System.nanoTime() + TimeUnit.SECONDS.toNanos(properties.getServiceTimeoutSeconds());
        final OkHttpClient http =
                sharedHttp.newBuilder().followRedirects(false).followSslRedirects(false).build();

        boolean sameOrigin(String url) {
            var a = URI.create(base);
            var b = URI.create(url);
            return Objects.equals(a.getScheme(), b.getScheme())
                    && Objects.equals(a.getAuthority(), b.getAuthority());
        }

        JsonNode post(String path, Object body) throws Exception {
            return json.readTree(
                    request(
                            "POST",
                            base + path,
                            RequestBody.create(
                                    json.writeValueAsBytes(body),
                                    MediaType.get("application/json")),
                            true));
        }

        JsonNode get(String path) throws Exception {
            return json.readTree(request("GET", base + path, null, true));
        }

        void pause() throws Exception {
            if (System.nanoTime() >= deadline) throw new IOException("增强解析任务超时");
            Thread.sleep(1000);
        }

        byte[] download(String url) throws Exception {
            if (sameOrigin(url)) return request("GET", url, null, true);
            try (var file = downloads.openStream(url, Map.of(), properties.getMaxResponseBytes())) {
                return file.bodyStream().readAllBytes();
            }
        }

        void cancelJob(String id) {
            boolean interrupted = Thread.interrupted();
            try {
                var request = new Request.Builder().url(base + "/v1/parse/jobs/" + id).delete();
                if (!properties.getEnhanced().getApiKey().isBlank())
                    request.header(
                            "Authorization", "Bearer " + properties.getEnhanced().getApiKey());
                try (var ignored =
                        http.newBuilder()
                                .callTimeout(Duration.ofSeconds(2))
                                .build()
                                .newCall(request.build())
                                .execute()) {}
            } catch (Exception ignored) {
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }

        byte[] request(String method, String url, RequestBody body, boolean auth) throws Exception {
            return request(method, url, body, auth, Map.of());
        }

        byte[] request(
                String method,
                String url,
                RequestBody body,
                boolean auth,
                Map<String, String> headers)
                throws Exception {
            long left = deadline - System.nanoTime();
            if (left <= 0 || Thread.currentThread().isInterrupted())
                throw new InterruptedException("增强解析已超时或取消");
            var builder = new Request.Builder().url(url).method(method, body);
            headers.forEach(
                    (key, value) -> {
                        if (!Set.of("host", "content-length", "transfer-encoding")
                                .contains(key.toLowerCase(Locale.ROOT))) builder.header(key, value);
                    });
            if (auth && sameOrigin(url) && !properties.getEnhanced().getApiKey().isBlank())
                builder.header("Authorization", "Bearer " + properties.getEnhanced().getApiKey());
            var call =
                    http.newBuilder()
                            .callTimeout(Duration.ofNanos(left))
                            .build()
                            .newCall(builder.build());
            var result = new java.util.concurrent.CompletableFuture<byte[]>();
            call.enqueue(
                    new Callback() {
                        public void onFailure(Call call, IOException e) {
                            result.completeExceptionally(e);
                        }

                        public void onResponse(Call call, Response response) {
                            try (response) {
                                if (!response.isSuccessful())
                                    throw new IOException("外部解析 HTTP " + response.code());
                                byte[] bytes =
                                        response.body() == null
                                                ? new byte[0]
                                                : response.body()
                                                        .byteStream()
                                                        .readNBytes(
                                                                properties.getMaxResponseBytes()
                                                                        + 1);
                                if (bytes.length > properties.getMaxResponseBytes())
                                    throw new IOException("增强解析响应超过上限");
                                result.complete(bytes);
                            } catch (Exception e) {
                                result.completeExceptionally(e);
                            }
                        }
                    });
            try {
                return result.get(left, TimeUnit.NANOSECONDS);
            } catch (Exception e) {
                call.cancel();
                throw e;
            }
        }
    }
}
