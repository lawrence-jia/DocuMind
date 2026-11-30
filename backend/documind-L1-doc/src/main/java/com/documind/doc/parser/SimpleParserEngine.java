package com.documind.doc.parser;

import com.documind.foundation.file.FileFormats;
import com.fasterxml.jackson.databind.*;

import org.apache.commons.csv.*;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;

/** Java equivalent of WeKnora's SimpleFormatReader, without retrieval chunking. */
@Component
public class SimpleParserEngine implements DocumentParserEngine {
    private final ObjectMapper json;
    private final DocumentParsingProperties properties;

    public SimpleParserEngine(ObjectMapper json, DocumentParsingProperties properties) {
        this.json = json;
        this.properties = properties;
    }

    public String name() {
        return "simple";
    }

    public Set<String> formats() {
        return FileFormats.TEXT;
    }

    public Map<String, Object> capability() {
        return Map.of(
                "name",
                name(),
                "description",
                "轻量文本解析",
                "available",
                true,
                "ocr",
                false,
                "file_types",
                formats());
    }

    public DocumentExtraction parse(
            InputStream input, String filename, String format, Map<String, String> options)
            throws Exception {
        byte[] bytes = input.readNBytes(Math.toIntExact(properties.getMaxFileBytes() + 1));
        if (bytes.length > properties.getMaxFileBytes()) throw new IOException("文件超过大小上限");
        String text = decode(bytes);
        var output = new TextOutput();
        var blocks = new ArrayList<DocumentExtraction.SourceBlock>();
        if (Set.of("csv", "tsv").contains(format)) {
            var csv =
                    CSVFormat.DEFAULT
                            .builder()
                            .setDelimiter(format.equals("tsv") ? '\t' : ',')
                            .setIgnoreEmptyLines(false)
                            .get();
            try (var records = csv.parse(new StringReader(text))) {
                int width = 0, row = 0;
                for (var record : records) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    row++;
                    var cells = new ArrayList<String>();
                    record.forEach(cells::add);
                    if (row == 1) {
                        width = cells.size();
                        if (!Boolean.parseBoolean(options.get("xlsx_first_row_as_header"))) {
                            output.append(
                                    "| "
                                            + String.join(
                                                    " | ",
                                                    java.util.stream.IntStream.range(0, width)
                                                            .mapToObj(i -> "列 " + (i + 1))
                                                            .toList())
                                            + " |\n");
                            output.append(
                                    "| "
                                            + String.join(" | ", Collections.nCopies(width, "---"))
                                            + " |\n");
                        }
                    }
                    if (cells.size() != width)
                        throw new IOException("CSV/TSV 第 " + row + " 行列数不一致");
                    append(
                            output,
                            blocks,
                            "| "
                                    + String.join(
                                            " | ",
                                            cells.stream().map(SimpleParserEngine::cell).toList())
                                    + " |\n",
                            Map.of("type", format, "row", row));
                    if (row == 1 && Boolean.parseBoolean(options.get("xlsx_first_row_as_header")))
                        output.append(
                                "| "
                                        + String.join(" | ", Collections.nCopies(width, "---"))
                                        + " |\n");
                    limit(output);
                }
            }
        } else if (format.equals("json")) {
            JsonNode root =
                    json.reader()
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readTree(text);
            if (root == null) throw new IOException("JSON 正文为空");
            append(
                    output,
                    blocks,
                    "```json\n"
                            + json.writerWithDefaultPrettyPrinter().writeValueAsString(root)
                            + "\n```\n",
                    Map.of("type", "json", "pointer", ""));
        } else if (format.equals("jsonl")) {
            int row = 0;
            for (String line : text.split("\\R", -1)) {
                row++;
                if (line.isBlank()) continue;
                JsonNode node =
                        json.reader()
                                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                                .readTree(line);
                append(
                        output,
                        blocks,
                        "```json\n"
                                + json.writerWithDefaultPrettyPrinter().writeValueAsString(node)
                                + "\n```\n",
                        Map.of("type", "jsonl", "row", row));
                limit(output);
            }
        } else {
            // Preserve the original Markdown, including hard breaks, code, tables and math.
            int row = 0;
            for (String line : text.split("(?<=\\n)", -1)) {
                row++;
                append(output, blocks, line, Map.of("type", format, "row", row));
            }
        }
        limit(output);
        return new DocumentExtraction(
                output.toString(),
                name(),
                Map.of("format", format, "offset_unit", "unicode_codepoint"),
                blocks,
                List.of());
    }

    private void limit(TextOutput output) throws IOException {
        if (output.points > properties.getMaxChars()) throw new IOException("提取正文超过字符上限");
    }

    private static void append(
            TextOutput text,
            List<DocumentExtraction.SourceBlock> blocks,
            String addition,
            Map<String, Object> locator) {
        int start = text.points;
        text.append(addition);
        if (!addition.isEmpty())
            blocks.add(
                    new DocumentExtraction.SourceBlock(
                            start, start + addition.codePointCount(0, addition.length()), locator));
    }

    private static final class TextOutput {
        final StringBuilder value = new StringBuilder();
        int points;

        void append(String addition) {
            value.append(addition);
            points += addition.codePointCount(0, addition.length());
        }

        public String toString() {
            return value.toString();
        }
    }

    private static String cell(String value) {
        return value.replace("\\", "\\\\")
                .replace("|", "\\|")
                .replace("\r\n", "<br>")
                .replace("\n", "<br>")
                .replace("\r", "<br>");
    }

    static String decode(byte[] bytes) throws CharacterCodingException {
        if (bytes.length >= 2
                && ((bytes[0] & 255) == 255 && (bytes[1] & 255) == 254
                        || (bytes[0] & 255) == 254 && (bytes[1] & 255) == 255))
            return StandardCharsets.UTF_16
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        for (Charset charset : List.of(StandardCharsets.UTF_8, Charset.forName("GB18030"))) {
            try {
                String result =
                        charset.newDecoder()
                                .onMalformedInput(CodingErrorAction.REPORT)
                                .onUnmappableCharacter(CodingErrorAction.REPORT)
                                .decode(ByteBuffer.wrap(bytes))
                                .toString();
                return result.startsWith("\ufeff") ? result.substring(1) : result;
            } catch (CharacterCodingException ignored) {
            }
        }
        throw new CharacterCodingException();
    }
}
