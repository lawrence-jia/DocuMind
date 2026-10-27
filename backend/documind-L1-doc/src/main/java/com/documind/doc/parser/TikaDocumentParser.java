package com.documind.doc.parser;

import com.documind.foundation.exceptions.ServiceException;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.apache.tika.parser.pdf.PDFParserConfig;
import org.springframework.stereotype.Component;

import java.io.InputStream;

/**
 * Apache Tika 文档解析器（严格对齐 Ragent TikaDocumentParser）
 * 覆盖 PDF、Word、PPT、HTML、纯文本等多种异构格式的正文提取
 */
@Slf4j
@Component
public class TikaDocumentParser {

    private final Tika tika;

    public TikaDocumentParser() {
        PDFParserConfig pdfConfig = new PDFParserConfig();
        pdfConfig.setExtractInlineImages(false);
        pdfConfig.setExtractUniqueInlineImagesOnly(true);
        this.tika = new Tika();
    }

    /**
     * 从输入流中解析纯文本，并做文本规范化清洗
     *
     * @param inputStream 原始文件流
     * @param filename    文件名（辅助 Tika 判断文件类型与解析器）
     * @return 清洗后的规范文本
     */
    public String parse(InputStream inputStream, String filename) {
        if (inputStream == null) {
            return "";
        }
        try {
            String rawText = tika.parseToString(inputStream);
            return TextCleanupUtil.cleanup(rawText);
        } catch (Exception e) {
            log.error("Tika 文档解析失败，filename: {}", filename, e);
            throw new ServiceException("文档内容解析提取失败: " + e.getMessage());
        }
    }
}
