package com.documind.doc.parser;

import com.documind.foundation.exceptions.ServiceException;
import jakarta.annotation.PreDestroy;
import org.apache.tika.Tika;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.pdf.PDFParserConfig;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.stereotype.Component;
import java.io.InputStream;
import java.util.*;
import java.util.concurrent.*;

/** 用内容检测 MIME，再由 Tika 的解析器注册表路由；返回完整正文或明确失败。 */
@Component
public class TikaDocumentParser {
    private static final Set<String> SUPPORTED = Set.of(
            "text/plain", "text/csv", "text/markdown", "text/html", "application/xhtml+xml",
            "application/pdf", "application/rtf", "text/rtf", "application/msword",
            "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.oasis.opendocument.text", "application/vnd.oasis.opendocument.spreadsheet",
            "application/vnd.oasis.opendocument.presentation");
    private final DocumentParsingProperties properties;
    private final ThreadPoolExecutor executor;

    public TikaDocumentParser(DocumentParsingProperties properties) {
        this.properties = properties;
        executor = new ThreadPoolExecutor(properties.getWorkers(), properties.getWorkers(), 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(properties.getQueueCapacity()), runnable -> {
                    var thread = new Thread(runnable, "kb-document-parser"); thread.setDaemon(true); return thread;
                });
    }

    public Map<String, Object> capabilities() {
        return Map.of("mimeTypes", SUPPORTED.stream().sorted().toList(), "ocr", false,
                "maxChars", properties.getMaxChars(), "timeoutSeconds", properties.getTimeoutSeconds());
    }

    public String parse(InputStream input, String filename) {
        if (input == null) throw new ServiceException("文档输入流不能为空");
        Future<String> future;
        try { future = executor.submit(() -> extract(input, filename)); }
        catch (RejectedExecutionException e) { throw new ServiceException("文档解析队列已满，请稍后重试"); }
        try {
            return future.get(properties.getTimeoutSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new ServiceException("文档解析超时，未保存部分结果");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); throw new ServiceException("文档解析已取消");
        } catch (ExecutionException e) {
            throw new ServiceException("文档解析失败: " + e.getCause().getMessage());
        } finally {
            // 中断是协作式的；有界线程池防止不响应中断的解析器无限占用线程。
            future.cancel(true); executor.purge();
        }
    }

    /** 上传前也使用同一支持范围；检测器读取后复位流，上传仍从文件开头开始。 */
    public String detectSupportedType(TikaInputStream stream) throws java.io.IOException {
        String mime = new Tika().getDetector().detect(stream, new Metadata()).toString();
        if (!SUPPORTED.contains(mime)) throw new ServiceException("不支持的文档类型: " + mime + "；图片需要 OCR，当前未启用");
        return mime;
    }

    String extract(InputStream input, String filename) throws Exception {
        try (var stream = TikaInputStream.get(input)) {
            var metadata = new Metadata();
            // 检测时不使用扩展名，防止把伪装文件名当成实际类型。
            String mime = detectSupportedType(stream);
            metadata.set(Metadata.CONTENT_TYPE, mime);
            if (filename != null) metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, filename);
            var pdf = new PDFParserConfig();
            pdf.setExtractInlineImages(false);
            pdf.setExtractUniqueInlineImagesOnly(true);
            pdf.setOcrStrategy(PDFParserConfig.OCR_STRATEGY.NO_OCR);
            var context = new ParseContext(); context.set(PDFParserConfig.class, pdf);
            var handler = new BodyContentHandler(properties.getMaxChars());
            // 输出达到上限会抛异常，不能截取前半段后报告成功。
            new AutoDetectParser().parse(stream, handler, metadata, context);
            String text = TextCleanupUtil.cleanup(handler.toString());
            if (text.isBlank()) throw new ServiceException("未提取到正文；扫描 PDF 需要 OCR，或文件为空/没有文本");
            return text;
        }
    }

    @PreDestroy public void shutdown() { executor.shutdownNow(); }
}
