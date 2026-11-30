package com.documind.doc.parser;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

class OfficeSourceAnchorsTest {
    Path archive(Map<String, String> parts) throws Exception {
        var path = Files.createTempFile("source-anchors-", ".zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
            for (var part : parts.entrySet()) {
                zip.putNextEntry(new ZipEntry(part.getKey()));
                zip.write(part.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return path;
    }

    DocumentExtraction result(String markdown) {
        return new DocumentExtraction(markdown, "builtin", Map.of(), List.of(), List.of());
    }

    @Test
    void docxParagraphAndTableRowsGetOriginalBlockAnchors() throws Exception {
        var source =
                archive(
                        Map.of(
                                "word/document.xml",
                                """
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
<w:p><w:r><w:t>合同😀</w:t></w:r></w:p>
<w:tbl><w:tr><w:tc><w:p><w:r><w:t>ID</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>Status</w:t></w:r></w:p></w:tc></w:tr>
<w:tr><w:tc><w:p><w:r><w:t>00123</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>N/A</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
<w:p><w:r><w:t>价格1.5</w:t></w:r><w:del><w:r><w:delText>removed</w:delText></w:r></w:del></w:p>
</w:body></w:document>
"""));
        try {
            var parsed =
                    OfficeSourceAnchors.attach(
                            source,
                            "docx",
                            result(
                                    "# 合同😀\n\n| ID | Status |\n| --- | --- |\n| 00123 | N/A |\n\n价格1.5"));
            assertEquals(4, parsed.sourceBlocks().size());
            assertEquals(
                    List.of(1, 2, 2, 3),
                    parsed.sourceBlocks().stream().map(b -> b.locator().get("block")).toList());
            assertTrue(
                    parsed.sourceBlocks().stream()
                            .allMatch(b -> b.locator().get("mapping").equals("exact")));
        } finally {
            Files.delete(source);
        }
    }

    @Test
    void presentationOrderComesFromRelationshipIdsRatherThanSlideFileNames() throws Exception {
        var source =
                archive(
                        Map.of(
                                "ppt/presentation.xml",
                                "<p:presentation xmlns:p='p'"
                                        + " xmlns:r='http://schemas.openxmlformats.org/officeDocument/2006/relationships'><p:sldIdLst><p:sldId"
                                        + " r:id='second'/><p:sldId r:id='first'/></p:sldIdLst></p:presentation>",
                                "ppt/_rels/presentation.xml.rels",
                                "<Relationships><Relationship Id='first' Target='slides/slide1.xml'/><Relationship"
                                        + " Id='second' Target='slides/slide2.xml'/></Relationships>",
                                "ppt/slides/slide1.xml",
                                "<slide><p><t>Final costs 12345</t></p></slide>",
                                "ppt/slides/slide2.xml",
                                "<slide><p><t>Opening plan</t></p></slide>"));
        try {
            var parsed =
                    OfficeSourceAnchors.attach(
                            source, "pptx", result("# Opening plan\n\nFinal costs 12345"));
            assertEquals(
                    List.of(1, 2),
                    parsed.sourceBlocks().stream().map(b -> b.locator().get("slide")).toList());
        } finally {
            Files.delete(source);
        }
    }

    @Test
    void epubUsesSpineOrderAndChapterParts() throws Exception {
        var source =
                archive(
                        Map.of(
                                "META-INF/container.xml",
                                "<container><rootfiles><rootfile full-path='book.opf'/></rootfiles></container>",
                                "book.opf",
                                "<package><manifest><item id='a' href='a.xhtml'/><item id='b'"
                                        + " href='b.xhtml'/></manifest><spine><itemref idref='b'/><itemref"
                                        + " idref='a'/></spine></package>",
                                "a.xhtml",
                                "<html><body><p>第二章采购金额12345</p></body></html>",
                                "b.xhtml",
                                "<html><body><h1>第一章采购说明</h1></body></html>"));
        try {
            var parsed =
                    OfficeSourceAnchors.attach(source, "epub", result("# 第一章采购说明\n\n第二章采购金额12345"));
            assertEquals(
                    List.of("b.xhtml", "a.xhtml"),
                    parsed.sourceBlocks().stream().map(b -> b.locator().get("part")).toList());
        } finally {
            Files.delete(source);
        }
    }

    @Test
    void ambiguousDuplicateTextAndDifferentNumbersNeverInventLocations() {
        var units =
                List.of(
                        new SourceAnchorAligner.Unit("Summary", Map.of("page", 1)),
                        new SourceAnchorAligner.Unit("1.5", Map.of("page", 2)));
        assertTrue(SourceAnchorAligner.align("Summary\n\nSummary\n15", units).isEmpty());
        assertTrue(
                SourceAnchorAligner.align(
                                "12345",
                                List.of(new SourceAnchorAligner.Unit("123", Map.of("page", 1))))
                        .isEmpty());
        var exact =
                SourceAnchorAligner.align(
                        "价格：１.５",
                        List.of(new SourceAnchorAligner.Unit("价格：1.5", Map.of("page", 1))));
        assertEquals(1, exact.size());
    }
}
