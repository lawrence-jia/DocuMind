package com.documind.doc.chunk.blockaware;

import static org.junit.jupiter.api.Assertions.*;

import com.documind.doc.parser.DocumentExtraction;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.util.*;

class AdaptiveSplitterTest {
    final DocumentChunkingService service = new DocumentChunkingService(new ObjectMapper());

    DocumentChunkingService.Result split(String text, String strategy, Map<String, Object> config) {
        return service.splitDocument(
                new DocumentExtraction(text, "simple", Map.of(), List.of(), List.of()),
                AdaptiveOptions.from(strategy, config));
    }

    void exact(DocumentChunkingService.Result result) {
        int[] source = result.document().markdown().codePoints().toArray();
        for (var row :
                java.util.stream.Stream.concat(result.slices().stream(), result.parents().stream())
                        .toList())
            assertEquals(new String(source, row.start(), row.end() - row.start()), row.content());
        boolean[] covered = new boolean[source.length];
        for (var row : result.slices()) Arrays.fill(covered, row.start(), row.end(), true);
        for (int p = 0; p < source.length; p++)
            if (!Character.isWhitespace(source[p])) assertTrue(covered[p], "uncovered rune " + p);
    }

    @Test
    void strictHeadingSplitsDoNotIndexBlankSeparators() {
        String text = ("## Passage 1\n\n" + "a".repeat(50) + "\n\n## Passage 2\n\n"
                + "b".repeat(50) + "\n\n").repeat(8);
        for (int size : List.of(64, 65, 66, 128)) {
            var result = split(text, "heading", Map.of("chunkSize",size,"overlapSize",0));
            assertTrue(result.slices().stream().noneMatch(slice -> slice.content().isBlank()));
            exact(result);
        }
    }

    @Test
    void profileChoosesHeadingAndKeepsBreadcrumbOutOfSource() {
        String text =
                "# Manual\n\n"
                        + "## Part A\n"
                        + "中文😀abcdef。".repeat(25)
                        + "\n## Part B\n"
                        + "reading text。".repeat(25)
                        + "\n## Part C\n"
                        + "another part。".repeat(25);
        var result = split(text, "auto", Map.of("chunkSize", 200, "overlapSize", 30));
        assertEquals("heading", result.diagnostics().selectedTier());
        assertTrue(result.slices().stream().anyMatch(s -> s.contextHeader().contains("## Part B")));
        exact(result);
    }

    @Test
    void plainChaptersSelectHeuristicButCodeHeadingsDoNot() {
        var result =
                split(
                        "第一章 开始\n" + "章节文字。".repeat(80) + "\n第二章 继续\n" + "更多文字。".repeat(80),
                        "auto",
                        Map.of("chunkSize", 200, "overlapSize", 20));
        assertEquals("heuristic", result.diagnostics().selectedTier());
        exact(result);
        var code = split("```md\n# a\n# b\n# c\n```\n正文", "auto", Map.of());
        assertEquals("legacy", code.diagnostics().selectedTier());
    }

    @Test
    void fallbackRecordsValidationFailures() {
        String text = "# a\na\n# b\nb\n# c\nc\n# d\nd\n# e\ne\n" + "z".repeat(100);
        var result = split(text, "heading", Map.of("chunkSize", 100, "overlapSize", 0));
        assertEquals("legacy", result.diagnostics().selectedTier());
        assertFalse(result.diagnostics().rejected().isEmpty());
        exact(result);
    }

    @Test
    void protectedMathCodeLinksAndImagesStayWhole() {
        for (String atom :
                List.of(
                        "$$x=" + "a+b".repeat(35) + "$$",
                        "`" + "inline ".repeat(18) + "`",
                        "```java\n" + "return value;\n".repeat(12) + "```",
                        "[long label](https://example.com/" + "a".repeat(90) + ")",
                        "![image](resource://AAAAAAAAAAAAAAAAAAAAAA)")) {
            var result =
                    split(
                            "before text\n\n" + atom + "\n\nafter text",
                            "recursive",
                            Map.of("chunkSize", 40, "overlapSize", 5));
            assertTrue(result.slices().stream().anyMatch(s -> s.content().contains(atom)), atom);
            exact(result);
        }
    }

    @Test
    void nestedOffsetsAndRedundantParents() {
        String text =
                "# Book\n\n"
                        + "## Section one\n"
                        + "中文😀带文本。".repeat(400)
                        + "\n## Section two\n"
                        + "外文 reading。".repeat(400);
        var result = split(text, "auto", Map.of("enableParentChild", true));
        assertFalse(result.parents().isEmpty());
        assertTrue(result.slices().stream().anyMatch(s -> s.parentIndex() >= 0));
        for (var row : result.slices())
            if (row.parentIndex() >= 0) {
                var p = result.parents().get(row.parentIndex());
                assertTrue(row.start() >= p.start() && row.end() <= p.end());
            }
        exact(result);
        assertTrue(
                split("a short paragraph", "auto", Map.of("enableParentChild", true))
                        .parents()
                        .isEmpty());
    }

    @Test
    void unicodeBudgetsAndTableContinuations() {
        String table = "| Item | Amount |\n| --- | --- |\n" + "| 苹果😀 | 12345 |\n".repeat(100);
        var result = split(table, "recursive", Map.of("chunkSize", 100, "overlapSize", 10));
        assertTrue(
                result.slices().stream()
                        .skip(1)
                        .allMatch(s -> s.contextBody().contains("| Item |")));
        exact(result);
        var budget =
                split(
                        "# Heading\n" + "内容😀".repeat(300),
                        "heading",
                        Map.of(
                                "tokenLimit",
                                20,
                                "languages",
                                List.of("zh"),
                                "chunkSize",
                                100,
                                "overlapSize",
                                10));
        assertTrue(
                budget.slices().stream()
                        .allMatch(
                                s ->
                                        s.content().codePointCount(0, s.content().length())
                                                        + (s.contextHeader().isBlank()
                                                                ? 0
                                                                : s.contextHeader()
                                                                                .codePointCount(
                                                                                        0,
                                                                                        s.contextHeader()
                                                                                                .length())
                                                                        + 2)
                                                <= 30));
        exact(budget);
    }

    @Test
    void deterministicMixedMarkdownPreservesEverySourceRuneAndMergedChildBudget() {
        var random = new Random(3342);
        String[] pieces = {
            "中文😀 text。",
            "\n\n",
            "\u2028",
            "\f",
            "## Heading\n",
            "`inline code`",
            "$$x^2+y^2=z^2$$",
            "![plot](resource://AAAAAAAAAAAAAAAAAAAAAA)",
            "a long line of English words.\n",
            "| A | B |\n| --- | --- |\n| one | two |\n"
        };
        for (int run = 0; run < 100; run++) {
            var text = new StringBuilder();
            for (int n = 0; n < 100; n++) text.append(pieces[random.nextInt(pieces.length)]);
            var config = new HashMap<String, Object>();
            config.put("chunkSize", 64 + random.nextInt(200));
            config.put("overlapSize", 20);
            config.put("enableParentChild", run % 2 == 0);
            config.put("parentChunkSize", 500);
            config.put("childChunkSize", 100);
            config.put("tokenLimit", run % 3 == 0 ? 30 : 0);
            var result = split(text.toString(), "auto", config);
            exact(result);
            if (run % 3 == 0)
                for (var row : result.slices())
                    assertTrue(
                            row.content().codePointCount(0, row.content().length())
                                            + (row.contextHeader().isBlank()
                                                    ? 0
                                                    : row.contextHeader()
                                                                    .codePointCount(
                                                                            0,
                                                                            row.contextHeader()
                                                                                    .length())
                                                            + 2)
                                    <= 81);
        }
    }

    @Test
    void siblingHeadingsNeverMergeAcrossSectionBoundary() {
        String text =
                "# Enterprise Corpus\n\n"
                        + "## Passage 649\n"
                        + "First paragraph of passage 649 with enough content to exceed one chunk. "
                        + "Alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi omicron pi. "
                        + "More details about RFC review and first telemetry dashboard.\n\n"
                        + "We'll meet next week to review the RFC.\n\n"
                        + "## Passage 650\n"
                        + "Dedicated now supports NVIDIA H200 80GB reservations in EU Central.\n\n"
                        + "## Passage 651\n"
                        + "Another completely separate topic about billing rollups.\n";
        var config = new HashMap<String, Object>();
        config.put("chunkSize", 220);
        config.put("overlapSize", 20);
        var result =
                new DocumentChunkingService(new com.fasterxml.jackson.databind.ObjectMapper())
                        .splitDocument(
                                new com.documind.doc.parser.DocumentExtraction(
                                        text, "simple", Map.of(), List.of(), List.of()),
                                AdaptiveOptions.from("heading", config));
        exact(result);
        for (var slice : result.slices()) {
            boolean has649 = slice.content().contains("review the RFC");
            boolean has650 = slice.content().contains("NVIDIA H200 80GB");
            boolean has651 = slice.content().contains("billing rollups");
            assertFalse(
                    (has649 && has650) || (has650 && has651),
                    "Chunk merged across sibling heading boundary: " + slice.content());
        }
    }

    @Test
    void oversizedProtectedBlockKeepsHeadingTierAndDropsTrailingHeadingOverlapStub() {
        String longCode = "```json\n" + "\"key\": \"value\",\n".repeat(90) + "```\n";
        String text =
                "## Passage 1\n\n"
                        + "Intro text before oversized code block.\n\n"
                        + longCode
                        + "\n## Passage 2\n\n"
                        + "Second passage content about VPN routing and SSO timeouts.\n\n"
                        + "## Passage 3\n\n"
                        + "Third passage content about billing rollups.\n";
        var config = new HashMap<String, Object>();
        config.put("chunkSize", 512);
        config.put("overlapSize", 80);
        var result = split(text, "heading", config);
        assertEquals("heading", result.diagnostics().selectedTier());
        exact(result);
        for (var slice : result.slices()) {
            assertFalse(slice.contextHeader().isBlank(), "Missing contextHeader: " + slice.content());
            assertFalse(
                    slice.content().strip().matches("^#{1,6}\\s+Passage\\s+\\d+$"),
                    "Orphan heading-only chunk emitted: " + slice.content());
            long headingCount =
                    slice.content().lines().filter(l -> l.matches("^## Passage \\d+$")).count();
            assertTrue(headingCount <= 1, "Cross-passage chunk: " + slice.content());
        }
    }
}
