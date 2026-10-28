package com.documind.doc.parser;

import org.junit.jupiter.api.Test;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.encryption.*;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class DocumentParsingContractTest {
    byte[] pdf(boolean text, boolean encrypted) throws Exception {
        try(var doc=new PDDocument(); var out=new ByteArrayOutputStream()) {
            var page=new PDPage(); doc.addPage(page);
            if(text) try(var stream=new PDPageContentStream(doc,page)) { stream.beginText(); stream.setFont(PDType1Font.HELVETICA,12); stream.newLineAtOffset(20,700); stream.showText("hello PDF"); stream.endText(); }
            if(encrypted) doc.protect(new StandardProtectionPolicy("owner","secret",new AccessPermission()));
            doc.save(out); return out.toByteArray();
        }
    }
    @Test void actualContentRoutesDespiteWrongFilename() throws Exception {
        var parser=new TikaDocumentParser(new DocumentParsingProperties());
        try { assertTrue(parser.parse(new ByteArrayInputStream(pdf(true,false)),"fake.txt").contains("hello PDF"));
            assertEquals("hello text",parser.parse(new ByteArrayInputStream("hello text".getBytes(StandardCharsets.UTF_8)),"fake.pdf"));
        } finally { parser.shutdown(); }
    }
    @Test void imageScanEncryptedAndCorruptFilesFailExplicitly() throws Exception {
        var parser=new TikaDocumentParser(new DocumentParsingProperties());
        try {
            for(byte[] bytes:new byte[][]{pdf(false,false),pdf(true,true),"%PDF-1.7\nbroken".getBytes()})
                assertThrows(RuntimeException.class,() -> parser.parse(new ByteArrayInputStream(bytes),"test.pdf"));
            var png=new ByteArrayOutputStream(); javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(1,1,java.awt.image.BufferedImage.TYPE_INT_RGB),"png",png);
            assertThrows(RuntimeException.class,() -> parser.parse(new ByteArrayInputStream(png.toByteArray()),"fake.pdf"));
        } finally { parser.shutdown(); }
    }
    @Test void outputLimitFailsInsteadOfPublishingTruncatedText() {
        var props=new DocumentParsingProperties(); props.setMaxChars(8); var parser=new TikaDocumentParser(props);
        try { assertThrows(RuntimeException.class,() -> parser.parse(new ByteArrayInputStream("long text exceeds limit".getBytes()),"a.txt")); }
        finally { parser.shutdown(); }
    }
    @Test void timeoutInterruptsWorkerAndDoesNotReturnPartialContent() throws Exception {
        var props=new DocumentParsingProperties(); props.setTimeoutSeconds(1); var interrupted=new CountDownLatch(1);
        var parser=new TikaDocumentParser(props) {
            @Override String extract(InputStream input,String name) throws Exception {
                try { new CountDownLatch(1).await(); return "partial"; }
                catch(InterruptedException e) { interrupted.countDown(); throw e; }
            }
        };
        try { assertThrows(RuntimeException.class,() -> parser.parse(new ByteArrayInputStream(new byte[0]),"slow")); assertTrue(interrupted.await(3,TimeUnit.SECONDS)); }
        finally { parser.shutdown(); }
    }
    @Test void capabilityDescriptionMatchesEnforcedLimits() {
        var props=new DocumentParsingProperties(); var parser=new TikaDocumentParser(props);
        try { assertEquals(false,parser.capabilities().get("ocr")); assertEquals(props.getMaxChars(),parser.capabilities().get("maxChars")); }
        finally { parser.shutdown(); }
    }
    @Test void officeContainerIsRecognizedByContentAndDetectionRewindsStream() throws Exception {
        var parser=new TikaDocumentParser(new DocumentParsingProperties());
        try(var workbook=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var output=new ByteArrayOutputStream()) {
            workbook.createSheet("Sheet1").createRow(0).createCell(0).setCellValue("hello XLSX"); workbook.write(output);
            byte[] bytes=output.toByteArray();
            try(var stream=org.apache.tika.io.TikaInputStream.get(new ByteArrayInputStream(bytes))) {
                assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",parser.detectSupportedType(stream));
                assertArrayEquals(bytes,stream.readAllBytes());
            }
            assertTrue(parser.parse(new ByteArrayInputStream(bytes),"fake.txt").contains("hello XLSX"));
        } finally { parser.shutdown(); }
    }

}
