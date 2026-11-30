package com.documind.doc.parser;

import static org.junit.jupiter.api.Assertions.*;

import com.documind.foundation.file.FileFormats;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.util.*;
import java.util.zip.*;

class DocumentParsingContractTest {
    @Test
    void invalidUnicodeIsRemovedBeforeChunkingAndSourceOffsetsRemainAligned() {
        String raw = new String(new char[] {'\uD800', 'a', '\uD83D', '\uDE00', '\uDC00', 'b', 0});
        var input = new DocumentExtraction(raw, "simple", Map.of(), List.of(
                new DocumentExtraction.SourceBlock(1, 3, Map.of("page", 1)),
                new DocumentExtraction.SourceBlock(4, 5, Map.of("page", 2))), List.of());
        var result = new ExtractionNormalizer().normalize(input);
        assertEquals("a😀b", result.markdown());
        assertEquals(0, result.sourceBlocks().get(0).start());
        assertEquals(2, result.sourceBlocks().get(0).end());
        assertEquals(2, result.sourceBlocks().get(1).start());
        assertEquals(3, result.sourceBlocks().get(1).end());
    }

    @Test
    void officeIsRecognizedByContainerContentsAndStreamIsRewound() throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zip.write(
                    "<Override ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
                            .getBytes());
            zip.closeEntry();
        }
        try (var input = new BufferedInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            assertEquals("xlsx", FileFormats.detect(input, "fake.txt").extension());
            assertArrayEquals(bytes.toByteArray(), input.readAllBytes());
        }
    }

    @Test
    void csvAndJsonPreserveIdentifiersLiteralNullsAndQuotedNewlines() throws Exception {
        var parser = new SimpleParserEngine(new ObjectMapper(), new DocumentParsingProperties());
        var csv =
                parser.parse(
                        new ByteArrayInputStream(
                                "ID,Status\n00123,N/A\n00045,\"NULL\nsecond line\"".getBytes()),
                        "a.csv",
                        "csv",
                        Map.of());
        assertTrue(csv.markdown().contains("00123"));
        assertTrue(csv.markdown().contains("N/A"));
        assertTrue(csv.markdown().contains("NULL<br>second line"));
        assertTrue(csv.markdown().contains("ID"));
        assertEquals(3, csv.sourceBlocks().get(csv.sourceBlocks().size() - 1).locator().get("row"));
        var json =
                parser.parse(
                        new ByteArrayInputStream(
                                "{\"id\":\"00123\",\"empty\":null,\"literal\":\"NULL\"}"
                                        .getBytes()),
                        "a.json",
                        "json",
                        Map.of());
        assertTrue(json.markdown().contains("00123"));
        assertTrue(json.markdown().contains("null"));
        assertThrows(
                Exception.class,
                () ->
                        parser.parse(
                                new ByteArrayInputStream("{} trailing".getBytes()),
                                "a.json",
                                "json",
                                Map.of()));
    }

    @Test
    void htmlTablesBecomeMarkdownBeforeAssetsAndUnicodeSourceRangesRemainValid() {
        String table =
                "<table style='width:90%'><tr><td>列😀</td><td>图</td></tr><tr><td>00123</td><td><img src='data:image/png;base64,AQID' alt='扫描'></td></tr></table>";
        String original = "中文😀\r\n" + table + "\r\n尾部😀";
        int start = original.codePointCount(0, original.indexOf(table)),
                end = start + table.codePointCount(0, table.length());
        var source =
                new DocumentExtraction(
                        original,
                        "enhanced",
                        Map.of(),
                        List.of(new DocumentExtraction.SourceBlock(start, end, Map.of("page", 2))),
                        List.of());
        var result = new ExtractionNormalizer().normalize(source);
        assertFalse(result.markdown().contains("<table"));
        assertTrue(result.markdown().contains("| --- | --- |"));
        assertTrue(result.markdown().contains("![扫描](<data:image/png;base64,AQID>)"));
        var block = result.sourceBlocks().get(0);
        String selected =
                new String(
                        result.markdown()
                                .codePoints()
                                .skip(block.start())
                                .limit(block.end() - block.start())
                                .toArray(),
                        0,
                        block.end() - block.start());
        assertTrue(selected.contains("00123"));
        assertFalse(selected.contains("尾部"));
        assertEquals(1, ImageReferences.scan(result.markdown()).size());
    }

    @Test
    void mergedTablesKeepStructureAndCodeExamplesAreUntouched() {
        String table =
                "<table class='x'><tr><td colspan='2'>合并</td></tr><tr><td>A</td><td>B</td></tr></table>";
        String code = "```html\n" + table + "\n```\n`![example](data:image/png;base64,AQID)`";
        var result =
                new ExtractionNormalizer()
                        .normalize(
                                new DocumentExtraction(
                                        table + "\n" + code,
                                        "builtin",
                                        Map.of(),
                                        List.of(),
                                        List.of()));
        assertTrue(result.markdown().contains("colspan=\"2\""));
        assertTrue(result.markdown().contains("\n<tr"));
        assertTrue(result.markdown().contains(code));
        assertTrue(ImageReferences.scan(result.markdown()).isEmpty());
    }

    @Test
    void replacingDestinationsDoesNotRewriteFencedOrInlineCode() {
        String markdown =
                "😀 ![real](images/a.png \"title\")\n```md\n![example](images/a.png)\n```\n`![inline](images/a.png)`";
        var refs = ImageReferences.scan(markdown);
        assertEquals(1, refs.size());
        assertEquals("images/a.png", refs.get(0).value());
        var source =
                new DocumentExtraction(
                        markdown,
                        "simple",
                        Map.of(),
                        List.of(
                                new DocumentExtraction.SourceBlock(
                                        0,
                                        markdown.codePointCount(0, markdown.length()),
                                        Map.of("row", 1))),
                        List.of());
        var changed =
                MarkdownEdits.apply(
                        source,
                        List.of(
                                new MarkdownEdits.Edit(
                                        refs.get(0).start(), refs.get(0).end(), "/assets/hash")));
        assertTrue(changed.markdown().contains("![real](/assets/hash \"title\")"));
        assertTrue(changed.markdown().contains("![example](images/a.png)"));
        assertEquals(
                changed.markdown().codePointCount(0, changed.markdown().length()),
                changed.sourceBlocks().get(0).end());
    }

    @Test
    void tableRewriteRemapsIndividualRowAnchorsWithoutClaimingOtherRows() {
        String raw =
                "<table><tr><td>表头</td></tr><tr><td>第一行金额123</td></tr><tr><td>第二行金额456</td></tr></table>";
        var blocks = new ArrayList<DocumentExtraction.SourceBlock>();
        for (String value : List.of("第一行金额123", "第二行金额456")) {
            int start = raw.codePointCount(0, raw.indexOf(value));
            blocks.add(
                    new DocumentExtraction.SourceBlock(
                            start,
                            start + value.codePointCount(0, value.length()),
                            Map.of("page", blocks.size() + 1)));
        }
        var normalizer = new ExtractionNormalizer();
        var changed =
                normalizer.normalize(
                        new DocumentExtraction(raw, "enhanced", Map.of(), blocks, List.of()));
        assertEquals(2, changed.sourceBlocks().size());
        var first = changed.sourceBlocks().get(0);
        int[] cp = changed.markdown().codePoints().toArray();
        String selected = new String(cp, first.start(), first.end() - first.start());
        assertTrue(selected.contains("123"));
        assertFalse(selected.contains("456"));
        String merged = "<table><tr><td colspan='2'>合并</td></tr></table>";
        var once =
                normalizer.normalize(
                        new DocumentExtraction(merged, "builtin", Map.of(), List.of(), List.of()));
        assertEquals(once.markdown(), normalizer.normalize(once).markdown());
    }
}
