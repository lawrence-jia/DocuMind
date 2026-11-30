package com.documind.doc.parser;

import com.documind.foundation.exceptions.ServiceException;
import com.documind.foundation.file.FileFormats;
import com.fasterxml.jackson.databind.*;

import jakarta.annotation.PreDestroy;

import org.springframework.stereotype.Component;

import java.io.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;

/** One routing boundary shared by uploads, refresh, preview and indexing. */
@Component
public class DocumentExtractor {
    private final ParserEngineRegistry registry;
    private final DocumentParsingProperties properties;
    private final ObjectMapper json;
    private final ExtractionNormalizer normalizer;
    private final ThreadPoolExecutor executor;

    public DocumentExtractor(
            ParserEngineRegistry registry,
            DocumentParsingProperties properties,
            ObjectMapper json,
            ExtractionNormalizer normalizer) {
        this.registry = registry;
        this.properties = properties;
        this.json = json;
        this.normalizer = normalizer;
        executor =
                new ThreadPoolExecutor(
                        properties.getWorkers(),
                        properties.getWorkers(),
                        0,
                        TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(properties.getQueueCapacity()),
                        work -> {
                            var thread = new Thread(work, "document-extraction");
                            thread.setDaemon(true);
                            return thread;
                        });
    }

    public String normalizeEngine(String engine) {
        String value =
                engine == null || engine.isBlank()
                        ? "auto"
                        : engine.trim().toLowerCase(Locale.ROOT);
        if (!value.equals("auto")) registry.get(value);
        return value;
    }

    public String normalizeConfig(String config) {
        try {
            JsonNode node =
                    config == null || config.isBlank()
                            ? json.createObjectNode()
                            : json.readTree(config);
            if (!node.isObject()) throw new ServiceException("解析配置必须为 JSON 对象");
            var allowed = Set.of("ocr_mode", "ocr_language", "xlsx_first_row_as_header");
            var fields = node.fieldNames();
            while (fields.hasNext())
                if (!allowed.contains(fields.next())) throw new ServiceException("解析配置含不支持的参数");
            String mode = node.path("ocr_mode").asText("auto"),
                    language = node.path("ocr_language").asText("chi_sim+eng");
            if (!Set.of("auto", "always", "off").contains(mode))
                throw new ServiceException("OCR 模式不合法");
            if (!language.matches("[A-Za-z0-9_+/\\-]{1,100}"))
                throw new ServiceException("OCR 语言不合法");
            String header = node.path("xlsx_first_row_as_header").asText("false");
            if (!Set.of("true", "false").contains(header)) throw new ServiceException("表头选项必须为布尔值");
            return json.writeValueAsString(
                    new TreeMap<>(
                            Map.of(
                                    "ocr_mode",
                                    mode,
                                    "ocr_language",
                                    language,
                                    "xlsx_first_row_as_header",
                                    header)));
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            throw new ServiceException("解析配置不是有效 JSON");
        }
    }

    public String detectSupportedType(InputStream input, String engine) throws IOException {
        return detectSupportedType(input, null, engine);
    }

    public String detectSupportedType(InputStream input, String filename, String engine)
            throws IOException {
        var format = FileFormats.detect(input, filename);
        route(format.extension(), engine);
        return format.mimeType();
    }

    public String resolveEngine(String format, String engine) {
        return route(FileFormats.extension(format), engine).name();
    }

    private DocumentParserEngine route(String format, String requested) {
        String selected = normalizeEngine(requested);
        if (selected.equals("auto"))
            selected =
                    properties
                            .getRules()
                            .getOrDefault(
                                    format,
                                    FileFormats.TEXT.contains(format) ? "simple" : "builtin");
        var engine = registry.get(selected);
        if (!engine.formats().contains(format))
            throw new ServiceException("所选引擎不支持文件格式: " + format);
        if (selected.equals("builtin") && properties.getAddress().isBlank())
            throw new ServiceException("请配置 DOCREADER_ADDR 后解析复杂文档");
        if (selected.equals("enhanced") && properties.getEnhanced().getEndpoint().isBlank())
            throw new ServiceException("请先配置外部增强解析服务");
        return engine;
    }

    public DocumentExtraction extract(
            InputStream input, String filename, String engine, String config) {
        return extract(input,filename,engine,config,false);
    }

    /** Internal stage policy; does not change PDF force-scan mode or public parser configuration. */
    public DocumentExtraction extract(InputStream input,String filename,String engine,String config,boolean deferImageOcr) {
        String normalized = normalizeConfig(config);
        if(deferImageOcr)try {
            var node=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(normalized);node.put("defer_ocr","true");normalized=json.writeValueAsString(node);
        }catch(Exception failed){throw new IllegalStateException(failed);}
        final String effective=normalized;
        String selected = normalizeEngine(engine);
        Future<DocumentExtraction> pending;
        try {
            pending = executor.submit(() -> parse(input, filename, selected, effective));
        } catch (RejectedExecutionException e) {
            throw new ServiceException("文档解析队列已满，请稍后重试");
        }
        try {
            return pending.get(properties.getServiceTimeoutSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new ServiceException("文档提取超时，未保存部分结果");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ServiceException("文档提取已取消");
        } catch (ExecutionException e) {
            throw new ServiceException("文档提取失败: " + e.getCause().getMessage());
        } finally {
            pending.cancel(true);
            executor.purge();
        }
    }

    private DocumentExtraction parse(
            InputStream input, String filename, String requested, String config) throws Exception {
        java.nio.file.Path originalCopy = null;
        try (var stream = new BufferedInputStream(input)) {
            var format = FileFormats.detect(stream, filename);
            var engine = route(format.extension(), requested);
            Map<String, String> options = json.readValue(config, Map.class);
            if (engine.name().equals("simple") && options.get("ocr_mode").equals("always"))
                throw new ServiceException("轻量文本引擎不支持全页 OCR");
            var digest = MessageDigest.getInstance("SHA-256");
            originalCopy =
                    OfficeSourceAnchors.supports(format.extension())
                            ? java.nio.file.Files.createTempFile("documind-source-", ".zip")
                            : null;
            try (var original =
                    originalCopy == null
                            ? OutputStream.nullOutputStream()
                            : java.nio.file.Files.newOutputStream(originalCopy)) {
                var bounded =
                        new FilterInputStream(new DigestInputStream(stream, digest)) {
                            long size;

                            private void count(int n) throws IOException {
                                if (n > 0 && (size += n) > properties.getMaxFileBytes())
                                    throw new IOException("文件超过提取大小上限");
                            }

                            public int read() throws IOException {
                                int value = in.read();
                                if (value != -1) {
                                    count(1);
                                    original.write(value);
                                }
                                return value;
                            }

                            public int read(byte[] b, int offset, int length) throws IOException {
                                int n = in.read(b, offset, length);
                                count(n);
                                if (n > 0) original.write(b, offset, n);
                                return n;
                            }
                        };
                var raw = engine.parse(bounded, filename, format.extension(), options);
                byte[] remainder = new byte[8192];
                while (bounded.read(remainder) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                }
                original.flush();
                if (originalCopy != null)
                    raw = OfficeSourceAnchors.attach(originalCopy, format.extension(), raw);
                validate(raw);
                var metadata = new LinkedHashMap<>(raw.metadata());
                metadata.put("source_sha256", HexFormat.of().formatHex(digest.digest()));
                metadata.put("format", format.extension());
                metadata.put("engine", engine.name());
                metadata.put("parser_revision", engine.revision());
                metadata.put("offset_unit", "unicode_codepoint");
                var result =
                        normalizer.normalize(
                                new DocumentExtraction(
                                        raw.markdown(),
                                        engine.name(),
                                        metadata,
                                        raw.sourceBlocks(),
                                        raw.assets()));
                validate(result);
                return result;
            }
        } finally {
            if (originalCopy != null) java.nio.file.Files.deleteIfExists(originalCopy);
        }
    }

    private void validate(DocumentExtraction result) {
        String text = result.markdown();
        int length = text.codePointCount(0, text.length());
        if (text.isBlank() || length > properties.getMaxChars())
            throw new ServiceException("正文为空或超过字符上限");
        long bytes = 0;
        for (var asset : result.assets()) {
            if (asset.originalRef().isBlank()
                    || asset.data() == null
                    || asset.data().length == 0
                    || !asset.mimeType().startsWith("image/"))
                throw new ServiceException("无效的图片资产");
            bytes += asset.data().length;
        }
        if (bytes > properties.getMaxResponseBytes() || result.assets().size() > 500)
            throw new ServiceException("图片资产超过提取上限");
        for (var block : result.sourceBlocks())
            if (block.start() < 0
                    || block.end() <= block.start()
                    || block.end() > length
                    || block.locator() == null) throw new ServiceException("解析器返回了无效的溯源范围");
    }

    public Map<String, Object> capabilities() {
        var engines = registry.all().stream().map(DocumentParserEngine::capability).toList();
        var types = new TreeSet<String>();
        boolean ocr = false;
        for (var engine : engines)
            if (Boolean.TRUE.equals(engine.get("available"))) {
                ocr |= Boolean.TRUE.equals(engine.get("ocr"));
                for (var type : (Collection<?>) engine.get("file_types"))
                    types.add(FileFormats.mime(type.toString()));
            }
        return Map.of(
                "engines",
                engines,
                "mimeTypes",
                types,
                "ocr",
                ocr,
                "maxChars",
                properties.getMaxChars(),
                "timeoutSeconds",
                properties.getServiceTimeoutSeconds(),
                "rules",
                properties.getRules());
    }

    public String cacheIdentity() {
        return "documind-extraction-v2:"
                + registry.all().stream().map(e -> e.name() + ":" + e.revision()).sorted().toList()
                + ":"
                + new TreeMap<>(properties.getRules());
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
