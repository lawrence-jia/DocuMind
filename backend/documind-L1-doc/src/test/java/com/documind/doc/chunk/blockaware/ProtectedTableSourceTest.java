package com.documind.doc.chunk.blockaware;

import static org.junit.jupiter.api.Assertions.*;

import com.documind.doc.parser.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.util.*;

class ProtectedTableSourceTest {
    private final DocumentChunkingService chunks = new DocumentChunkingService(new ObjectMapper());

    @Test
    void tablesAndLogicalImageReferencesStayWholeAcrossFixedWindowsAndOverlap() {
        String table = "| 名称 | 金额 |\n| --- | --- |\n| 苹果😀 | 12345 |\n| 香蕉 | 6789 |\n";
        String image = "![扫描](resource://AAAAAAAAAAAAAAAAAAAAAA)";
        String text = "前言123456789\n\n" + table + "\n正文123456789\n" + image + "\n结尾";
        var result =
                chunks.splitDocument(
                        new DocumentExtraction(
                                text,
                                "builtin",
                                Map.of(),
                                List.of(
                                        new DocumentExtraction.SourceBlock(
                                                0,
                                                text.codePointCount(0, text.length()),
                                                Map.of(
                                                        "type",
                                                        "pdf",
                                                        "page",
                                                        2,
                                                        "source_hash",
                                                        "a".repeat(64)))),
                                List.of()),
                        new FixedSizeOptions(24, 5));
        for (String row : table.stripTrailing().split("\n"))
            assertTrue(
                    result.slices().stream()
                            .anyMatch(
                                    slice ->
                                            (slice.contextHeader() + slice.content())
                                                    .contains(row)),
                    row);
        assertTrue(result.slices().stream().anyMatch(slice -> !slice.contextHeader().isBlank()));
        assertTrue(result.slices().stream().anyMatch(slice -> slice.content().contains(image)));
        var sourceIndex = new SourceIndex(result.document());
        var points = result.document().markdown().codePoints().toArray();
        for (var slice : result.slices()) {
            assertEquals(
                    slice.content(),
                    new String(points, slice.start(), slice.end() - slice.start()));
            assertTrue(
                    sourceIndex.locators(slice.start(), slice.end()).stream()
                            .allMatch(locator -> Integer.valueOf(2).equals(locator.get("page"))));
        }
    }

    @Test
    void htmlMergedCellsRemainAtomicAndCodeTablesAreNotReformatted() {
        String html =
                "<table><tr><td rowspan='2'>name</td><td>42</td></tr><tr><td>43</td></tr></table>";
        var slices = chunks.split(html, new FixedSizeOptions(15, 3));
        assertEquals(1, slices.size());
        assertTrue(slices.get(0).contains("rowspan=\"2\""));
        String code = "```html\n<table><tr><td>raw</td></tr></table>\n```";
        assertEquals(List.of(code), chunks.split(code, new FixedSizeOptions(12, 1)));
    }

    @Test
    void oversizedTableHasBoundedContinuationsWithRepeatedHeadersAndSourceOnlyRanges() {
        String header = "| Item | Amount |\n| --- | --- |\n";
        String text = header + "| apples | 12345 |\n".repeat(900);
        var result =
                chunks.splitDocument(
                        new DocumentExtraction(text, "simple", Map.of(), List.of(), List.of()),
                        new FixedSizeOptions(256, 30));
        assertTrue(result.slices().size() > 1);
        assertTrue(
                result.slices().stream()
                        .allMatch(
                                slice ->
                                        (slice.contextHeader() + slice.content()).startsWith(header)
                                                && slice.content()
                                                                .codePointCount(
                                                                        0, slice.content().length())
                                                        <= 7500));
        assertEquals(0, result.slices().get(0).start());
        int cursor = 0;
        for (var slice : result.slices()) {
            assertEquals(cursor, slice.start());
            var codepoints = result.document().markdown().codePoints().toArray();
            assertEquals(
                    new String(codepoints, slice.start(), slice.end() - slice.start()),
                    slice.content());
            cursor = slice.end();
        }
        assertEquals(
                result.document()
                        .markdown()
                        .codePointCount(0, result.document().markdown().length()),
                cursor);
    }

    @Test
    void unicodeCleanupAndImageReplacementRetainOriginalLocatorAndPartialGapsAreHonest() {
        String text = " \r\n中文😀\n\n\n![页](images/p.png)\n未知";
        var document =
                new DocumentExtraction(
                        text,
                        "builtin",
                        Map.of(),
                        List.of(
                                new DocumentExtraction.SourceBlock(
                                        3, 8, Map.of("type", "pdf", "page", 1))),
                        List.of());
        var prepared = chunks.splitDocument(document, new FixedSizeOptions(-1, 0));
        var locators =
                new SourceIndex(prepared.document())
                        .locators(
                                0,
                                prepared.document()
                                        .markdown()
                                        .codePointCount(
                                                0, prepared.document().markdown().length()));
        assertEquals(1, locators.size());
        assertEquals(true, locators.get(0).get("partial"));
        assertTrue(locators.get(0).get("quote").toString().contains("中文😀"));
    }
}
