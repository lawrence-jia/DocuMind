package com.documind.doc.parser;

import org.jsoup.Jsoup;
import org.jsoup.nodes.*;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/** WeKnora order: sanitize -> LF -> HTML table normalization, before resolving images. */
@Component
public class ExtractionNormalizer {
    public DocumentExtraction normalize(DocumentExtraction input) {
        var edits = new ArrayList<MarkdownEdits.Edit>();
        var chars = Pattern.compile("\\r\\n|\\r|\\u0000|\\uFEFF").matcher(input.markdown());
        while (chars.find())
            edits.add(
                    new MarkdownEdits.Edit(
                            chars.start(),
                            chars.end(),
                            chars.group().startsWith("\r") ? "\n" : ""));
        for(int i=0;i<input.markdown().length();i++){char ch=input.markdown().charAt(i);if(Character.isHighSurrogate(ch)){if(i+1<input.markdown().length()&&Character.isLowSurrogate(input.markdown().charAt(i+1)))i++;else edits.add(new MarkdownEdits.Edit(i,i+1,""));}else if(Character.isLowSurrogate(ch))edits.add(new MarkdownEdits.Edit(i,i+1,""));}
        edits.sort(Comparator.comparingInt(MarkdownEdits.Edit::start));
        var clean = MarkdownEdits.apply(input, edits);
        edits.clear();
        var fences = MarkdownEdits.codeSpans(clean.markdown());
        // Balanced tables, including nested tables, are extracted before DOM conversion.
        var tags = Pattern.compile("(?is)</?table\\b[^>]*>").matcher(clean.markdown());
        int depth = 0, start = -1;
        while (tags.find()) {
            if (MarkdownEdits.inside(tags.start(), fences)) continue;
            if (!tags.group().startsWith("</")) {
                if (depth++ == 0) start = tags.start();
            } else if (depth > 0 && --depth == 0) {
                String table = clean.markdown().substring(start, tags.end());
                edits.add(
                        new MarkdownEdits.Edit(
                                start,
                                tags.end(),
                                padding(clean.markdown(), start, -1)
                                        + table(table)
                                        + padding(clean.markdown(), tags.end(), 1)));
            }
        }
        var changed = MarkdownEdits.apply(clean, edits);
        if (edits.isEmpty() || clean.sourceBlocks().isEmpty()) return changed;
        // A whole-table replacement must not expand each row locator to the entire table.
        var affected = new HashSet<Integer>();
        int[] offsets = new int[clean.markdown().codePointCount(0, clean.markdown().length()) + 1];
        for (int cp = 0, utf16 = 0; cp < offsets.length - 1; cp++) {
            offsets[cp] = utf16;
            utf16 += Character.charCount(clean.markdown().codePointAt(utf16));
            offsets[cp + 1] = utf16;
        }
        var ranges =
                edits.stream()
                        .map(
                                edit ->
                                        new int[] {
                                            Arrays.binarySearch(offsets, edit.start()),
                                            Arrays.binarySearch(offsets, edit.end())
                                        })
                        .toList();
        for (int i = 0; i < clean.sourceBlocks().size(); i++) {
            var block = clean.sourceBlocks().get(i);
            for (var range : ranges) {
                int rangeStart = range[0], rangeEnd = range[1];
                if (block.start() < rangeEnd
                        && block.end() > rangeStart
                        && (block.start() > rangeStart || block.end() < rangeEnd)) affected.add(i);
            }
        }
        if (affected.isEmpty()) return changed;
        var units = new ArrayList<SourceAnchorAligner.Unit>();
        for (int i = 0; i < clean.sourceBlocks().size(); i++) {
            var block = clean.sourceBlocks().get(i);
            var locator = new LinkedHashMap<>(block.locator());
            locator.put("_source_index", i);
            units.add(
                    new SourceAnchorAligner.Unit(
                            SourceAnchorAligner.visibleKey(
                                    clean.markdown()
                                            .substring(
                                                    offsets[block.start()], offsets[block.end()])),
                            locator));
        }
        var exact = new HashMap<Integer, DocumentExtraction.SourceBlock>();
        for (var block : SourceAnchorAligner.align(changed.markdown(), units)) {
            var locator = new LinkedHashMap<>(block.locator());
            int index = (int) locator.remove("_source_index");
            exact.put(
                    index, new DocumentExtraction.SourceBlock(block.start(), block.end(), locator));
        }
        var blocks = new ArrayList<DocumentExtraction.SourceBlock>();
        for (int i = 0; i < changed.sourceBlocks().size(); i++) {
            if (!affected.contains(i)) blocks.add(changed.sourceBlocks().get(i));
            else if (exact.containsKey(i)) blocks.add(exact.get(i));
        }
        return new DocumentExtraction(
                changed.markdown(), changed.engine(), changed.metadata(), blocks, changed.assets());
    }

    private String padding(String text, int boundary, int direction) {
        int count = 0, index = direction < 0 ? boundary - 1 : boundary;
        while (index >= 0 && index < text.length() && text.charAt(index) == '\n') {
            count++;
            index += direction;
        }
        return "\n".repeat(Math.max(0, 2 - count));
    }

    private String table(String html) {
        var document = Jsoup.parseBodyFragment(html);
        document.outputSettings().prettyPrint(false);
        Element table = document.selectFirst("table");
        boolean merged =
                table.select("table").size() > 1
                        || !table.select("td ul,td ol,th ul,th ol").isEmpty();
        for (var cell : table.select("td,th"))
            for (String attribute : List.of("rowspan", "colspan")) {
                try {
                    merged |= Integer.parseInt(cell.attr(attribute)) > 1;
                } catch (NumberFormatException ignored) {
                }
            }
        if (!merged) {
            var rows = new ArrayList<List<String>>();
            int width = 0;
            for (var row : table.select("tr")) {
                var cells = new ArrayList<String>();
                for (var cell : row.children())
                    if (Set.of("td", "th").contains(cell.tagName())) cells.add(inline(cell).trim());
                if (!cells.isEmpty()) {
                    rows.add(cells);
                    width = Math.max(width, cells.size());
                }
            }
            if (!rows.isEmpty()) {
                var output = new StringBuilder();
                var caption = table.selectFirst("caption");
                if (caption != null) output.append(caption.text()).append("\n\n");
                for (int i = 0; i < rows.size(); i++) {
                    var row = new ArrayList<>(rows.get(i));
                    while (row.size() < width) row.add("");
                    output.append("| ").append(String.join(" | ", row)).append(" |\n");
                    if (i == 0)
                        output.append("| ")
                                .append(String.join(" | ", Collections.nCopies(width, "---")))
                                .append(" |\n");
                }
                return output.toString().stripTrailing();
            }
        }
        for (var element : table.getAllElements())
            for (String attr :
                    List.of("style", "class", "align", "valign", "width", "height", "bgcolor"))
                element.removeAttr(attr);
        return table.outerHtml().replaceAll("(?i)\\s*<tr\\b", "\n<tr");
    }

    private String inline(Node node) {
        if (node instanceof TextNode text)
            return text.getWholeText().replace("|", "\\|").replaceAll("\\s+", " ");
        if (!(node instanceof Element element)) return "";
        if (element.tagName().equals("br")) return "<br>";
        if (element.tagName().equals("img"))
            return "!["
                    + element.attr("alt").replace("]", "\\]")
                    + "](<"
                    + element.attr("src")
                    + ">)";
        var value = new StringBuilder();
        for (var child : element.childNodes()) value.append(inline(child));
        return value.toString();
    }
}
