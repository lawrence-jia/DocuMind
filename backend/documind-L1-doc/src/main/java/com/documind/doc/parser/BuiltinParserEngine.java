package com.documind.doc.parser;

import com.documind.doc.parser.grpc.*;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.foundation.file.FileFormats;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;

import io.grpc.*;
import io.grpc.stub.*;

import jakarta.annotation.PreDestroy;

import org.springframework.stereotype.Component;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Python performs conversion; Java streams file bytes and owns the final document result. */
@Component
public class BuiltinParserEngine implements DocumentParserEngine {
    private final DocumentParsingProperties properties;
    private final ObjectMapper json;
    private ManagedChannel channel;

    public BuiltinParserEngine(DocumentParsingProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
    }

    public String name() {
        return "builtin";
    }

    public Set<String> formats() {
        var all = new HashSet<>(FileFormats.extensions());
        all.removeAll(Set.of("tsv", "jsonl"));
        return Set.copyOf(all);
    }

    private synchronized Channel channel() {
        if (channel == null) {
            if (properties.getAddress().isBlank()) throw new ServiceException("请配置 DOCREADER_ADDR");
            var builder =
                    ManagedChannelBuilder.forTarget(properties.getAddress())
                            .maxInboundMessageSize(properties.getMaxResponseBytes());
            if (properties.isTls()) builder.useTransportSecurity();
            else builder.usePlaintext();
            channel = builder.build();
        }
        var headers = new Metadata();
        if (!properties.getApiKey().isBlank())
            headers.put(
                    Metadata.Key.of("x-api-key", Metadata.ASCII_STRING_MARSHALLER),
                    properties.getApiKey());
        return ClientInterceptors.intercept(
                channel, MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    public Map<String, Object> capability() {
        var info = new LinkedHashMap<String, Object>();
        info.put("name", name());
        info.put("description", "通用文档解析");
        info.put("file_types", formats());
        info.put("available", false);
        info.put("ocr", false);
        if (properties.getAddress().isBlank()) {
            info.put("unavailable_reason", "未配置 DocReader gRPC 服务");
            return info;
        }
        try {
            var list =
                    DocReaderGrpc.newBlockingStub(channel())
                            .withDeadlineAfter(3, TimeUnit.SECONDS)
                            .listEngines(ListEnginesRequest.getDefaultInstance());
            var engine =
                    list.getEnginesList().stream()
                            .filter(e -> e.getName().equals(name()))
                            .findFirst()
                            .orElseThrow();
            info.put("available", engine.getAvailable());
            info.put("file_types", engine.getFileTypesList());
            info.put("ocr", engine.getOcr());
            info.put("ocr_languages", engine.getOcrLanguagesList());
            info.put("unavailable_reason", engine.getUnavailableReason());
        } catch (Exception e) {
            info.put("unavailable_reason", "DocReader 服务不可达或认证失败");
        }
        return info;
    }

    public DocumentExtraction parse(
            InputStream input, String filename, String format, Map<String, String> options)
            throws Exception {
        var collector = new Collector();
        var requests =
                DocReaderGrpc.newStub(channel())
                        .withDeadlineAfter(properties.getServiceTimeoutSeconds(), TimeUnit.SECONDS)
                        .readUpload(collector);
        try {
            var header =
                    ReadRequest.newBuilder()
                            .setFileName(Objects.requireNonNullElse(filename, "document"))
                            .setFileType(format)
                            .setConfig(
                                    ReadConfig.newBuilder()
                                            .setParserEngine(name())
                                            .putAllParserEngineOverrides(options))
                            .build();
            requests.onNext(UploadFrame.newBuilder().setHeader(header).build());
            byte[] buffer = new byte[64 * 1024];
            long sent = 0;
            int count;
            while ((count = input.read(buffer)) != -1) {
                sent += count;
                if (sent > properties.getMaxFileBytes()) throw new IOException("文件超过解析大小上限");
                while (!collector.call.isReady()) {
                    if (collector.done.getCount() == 0)
                        throw new IOException("DocReader 提前结束上传", collector.error.get());
                    Thread.sleep(5);
                }
                requests.onNext(
                        UploadFrame.newBuilder()
                                .setData(ByteString.copyFrom(buffer, 0, count))
                                .build());
            }
            requests.onCompleted();
            if (!collector.done.await(properties.getServiceTimeoutSeconds(), TimeUnit.SECONDS))
                throw new IOException("DocReader 解析超时");
            if (collector.error.get() != null)
                throw new IOException(
                        "DocReader 解析失败: " + collector.error.get().getMessage(),
                        collector.error.get());
            if (collector.meta == null || !collector.meta.getError().isBlank())
                throw new IOException(
                        collector.meta == null ? "DocReader 未返回结果" : collector.meta.getError());
            if (collector.assets.size() != collector.meta.getImageCount())
                throw new IOException("DocReader 图片流不完整");
            var blocks = new ArrayList<DocumentExtraction.SourceBlock>();
            for (var block : collector.meta.getSourceBlocksList()) {
                Map<String, Object> locator = json.readValue(block.getLocatorJson(), Map.class);
                blocks.add(
                        new DocumentExtraction.SourceBlock(
                                block.getStart(), block.getEnd(), locator));
            }
            var metadata = new LinkedHashMap<String, Object>();
            collector
                    .meta
                    .getMetadataMap()
                    .forEach(
                            (key, value) -> {
                                try {
                                    metadata.put(key, json.readValue(value, Object.class));
                                } catch (Exception ignored) {
                                    metadata.put(key, value);
                                }
                            });
            return new DocumentExtraction(
                    collector.meta.getMarkdownContent(),
                    name(),
                    metadata,
                    blocks,
                    List.copyOf(collector.assets));
        } catch (Exception e) {
            if (collector.call != null) collector.call.cancel("解析取消", e);
            throw e;
        }
    }

    public byte[] renderPage(InputStream source,String filename,int page) throws Exception {
        if(page<1)throw new IllegalArgumentException("页码必须大于 0");
        var result=parse(source,filename,"pdf",Map.of("render_page",String.valueOf(page),"ocr_mode","off"));
        if(result.assets().size()!=1)throw new IOException("未返回指定 PDF 页面");
        return result.assets().get(0).data();
    }

    private final class Collector
            implements ClientResponseObserver<UploadFrame, ReadStreamResponse> {
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicReference<Throwable> error = new AtomicReference<>();
        private final List<DocumentExtraction.Asset> assets = new ArrayList<>();
        private volatile ClientCallStreamObserver<UploadFrame> call;
        private ReadStreamMeta meta;
        private long bytes;

        public void beforeStart(ClientCallStreamObserver<UploadFrame> stream) {
            call = stream;
        }

        public void onNext(ReadStreamResponse frame) {
            try {
                bytes += frame.getSerializedSize();
                if (bytes > properties.getMaxResponseBytes()) throw new IOException("提取结果超过大小上限");
                if (frame.hasMeta()) {
                    if (meta != null || !assets.isEmpty())
                        throw new IOException("DocReader 结果头重复或顺序不正确");
                    meta = frame.getMeta();
                    if (meta.getImageCount() > 500) throw new IOException("图片数量超过提取上限");
                } else if (frame.hasImage() && meta != null) {
                    if (assets.size() >= 500) throw new IOException("图片数量超过提取上限");
                    var image = frame.getImage();
                    byte[] data = image.getImageData().toByteArray();
                    assets.add(
                            new DocumentExtraction.Asset(
                                    ExtractionResults.sha256(data),
                                    image.getOriginalRef(),
                                    image.getMimeType(),
                                    image.getOcrText(),
                                    image.getSourceType(),
                                    data));
                } else throw new IOException("无效的 DocReader 数据帧");
            } catch (Exception e) {
                error.compareAndSet(null, e);
                call.cancel("无效提取结果", e);
                done.countDown();
            }
        }

        public void onError(Throwable e) {
            error.compareAndSet(null, e);
            done.countDown();
        }

        public void onCompleted() {
            done.countDown();
        }
    }

    public String revision() {
        return "grpc-upload-v1:" + properties.getBuiltinRevision() + ":" + properties.getAddress();
    }

    @PreDestroy
    public synchronized void close() {
        if (channel != null) channel.shutdownNow();
    }
}
