package com.documind.doc.parser;

import org.jsoup.Jsoup;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipFile;

import javax.xml.stream.*;

/** Builds source anchors from office document structure when parser offsets are missing. */
public final class OfficeSourceAnchors {
    private OfficeSourceAnchors() {}

    public static boolean supports(String format) {
        return Set.of("docx", "pptx", "epub").contains(format);
    }

    public static DocumentExtraction attach(Path source, String format, DocumentExtraction result) {
        if (!result.sourceBlocks().isEmpty()) return result;
        try (var zip = new ZipFile(source.toFile())) {
            var units =
                    switch (format) {
                        case "docx" -> docx(zip);
                        case "pptx" -> pptx(zip);
                        case "epub" -> epub(zip);
                        default -> List.<SourceAnchorAligner.Unit>of();
                    };
            return new DocumentExtraction(
                    result.markdown(),
                    result.engine(),
                    result.metadata(),
                    SourceAnchorAligner.align(result.markdown(), units),
                    result.assets());
        } catch (Exception e) {
            var metadata = new LinkedHashMap<>(result.metadata());
            metadata.put("source_warning", "无法可靠读取原件结构，未生成推测的定位");
            return new DocumentExtraction(
                    result.markdown(),
                    result.engine(),
                    metadata,
                    result.sourceBlocks(),
                    result.assets());
        }
    }

    private static XMLStreamReader xml(ZipFile zip, String part) throws Exception {
        var entry = zip.getEntry(part);
        if (entry == null) throw new IOException("缺少文档部件");
        try (var stream = zip.getInputStream(entry)) {
            byte[] bytes = stream.readNBytes(64 * 1024 * 1024 + 1);
            if (bytes.length > 64 * 1024 * 1024) throw new IOException("原件结构超过预算");
            var factory = XMLInputFactory.newFactory();
            factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
            factory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
            return factory.createXMLStreamReader(new ByteArrayInputStream(bytes));
        }
    }

    private static List<SourceAnchorAligner.Unit> docx(ZipFile zip) throws Exception {
        var reader = xml(zip, "word/document.xml");
        var units = new ArrayList<SourceAnchorAligner.Unit>();
        int depth = 0, tables = 0, block = 0, skip = 0;
        boolean body = false, inText = false;
        var text = new StringBuilder();
        try {
            while (reader.hasNext()) {
                int event = reader.next();
                String name =
                        event == XMLStreamConstants.START_ELEMENT
                                        || event == XMLStreamConstants.END_ELEMENT
                                ? reader.getLocalName()
                                : "";
                if (event == XMLStreamConstants.START_ELEMENT) {
                    if (!body) {
                        if (name.equals("body")) body = true;
                        continue;
                    }
                    if (Set.of("sdt", "sdtContent", "sdtPr", "sdtEndPr").contains(name)) {
                        if (name.equals("sdtPr") || name.equals("sdtEndPr")) skip++;
                        continue;
                    }
                    depth++;
                    if (depth == 1 && (name.equals("p") || name.equals("tbl"))) {
                        block++;
                        text.setLength(0);
                    }
                    if (name.equals("tbl")) tables++;
                    if (name.equals("t")) inText = true;
                    if (Set.of("del", "moveFrom", "delText", "instrText").contains(name)) skip++;
                    if (Set.of("tab", "br", "cr").contains(name)) text.append(' ');
                } else if (event == XMLStreamConstants.END_ELEMENT && body) {
                    if (name.equals("body")) {
                        body = false;
                        continue;
                    }
                    if (Set.of("sdt", "sdtContent", "sdtPr", "sdtEndPr").contains(name)) {
                        if (name.equals("sdtPr") || name.equals("sdtEndPr")) skip--;
                        continue;
                    }
                    if (name.equals("t")) inText = false;
                    if (Set.of("del", "moveFrom", "delText", "instrText").contains(name)) skip--;
                    if (name.equals("tr") && tables == 1)
                        flush(units, text, Map.of("type", "docx", "block", block));
                    if (name.equals("tc")) text.append(' ');
                    if (name.equals("tbl")) tables--;
                    if (depth == 1 && name.equals("p") && tables == 0)
                        flush(units, text, Map.of("type", "docx", "block", block));
                    depth--;
                } else if (event == XMLStreamConstants.CHARACTERS && body && inText && skip == 0)
                    text.append(reader.getText());
                budget(units, text);
            }
        } finally {
            reader.close();
        }
        return units;
    }

    private static List<SourceAnchorAligner.Unit> pptx(ZipFile zip) throws Exception {
        var relationships = relationships(zip, "ppt/_rels/presentation.xml.rels");
        var slides = new ArrayList<String>();
        var presentation = xml(zip, "ppt/presentation.xml");
        try {
            while (presentation.hasNext())
                if (presentation.next() == XMLStreamConstants.START_ELEMENT
                        && presentation.getLocalName().equals("sldId")) {
                    String id =
                            presentation.getAttributeValue(
                                    "http://schemas.openxmlformats.org/officeDocument/2006/relationships",
                                    "id");
                    if (relationships.containsKey(id))
                        slides.add(resolve("ppt", relationships.get(id)));
                }
        } finally {
            presentation.close();
        }
        var units = new ArrayList<SourceAnchorAligner.Unit>();
        for (int i = 0; i < slides.size(); i++) {
            String part = slides.get(i);
            drawingParagraphs(zip, part, i + 1, units);
            String directory = part.substring(0, part.lastIndexOf('/')),
                    name = part.substring(part.lastIndexOf('/') + 1);
            String rels = directory + "/_rels/" + name + ".rels";
            if (zip.getEntry(rels) != null)
                for (String target : relationships(zip, rels).values())
                    if (target.contains("notesSlide"))
                        drawingParagraphs(zip, resolve(directory, target), i + 1, units);
        }
        return units;
    }

    private static void drawingParagraphs(
            ZipFile zip, String part, int slide, List<SourceAnchorAligner.Unit> units)
            throws Exception {
        var reader = xml(zip, part);
        var text = new StringBuilder();
        boolean inText = false;
        try {
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    if (reader.getLocalName().equals("p")) text.setLength(0);
                    if (reader.getLocalName().equals("t")) inText = true;
                } else if (event == XMLStreamConstants.CHARACTERS && inText)
                    text.append(reader.getText());
                else if (event == XMLStreamConstants.END_ELEMENT) {
                    if (reader.getLocalName().equals("t")) inText = false;
                    if (reader.getLocalName().equals("p"))
                        flush(units, text, Map.of("type", "slide", "slide", slide));
                }
                budget(units, text);
            }
        } finally {
            reader.close();
        }
    }

    private static Map<String, String> relationships(ZipFile zip, String part) throws Exception {
        var reader = xml(zip, part);
        var result = new LinkedHashMap<String, String>();
        try {
            while (reader.hasNext())
                if (reader.next() == XMLStreamConstants.START_ELEMENT
                        && reader.getLocalName().equals("Relationship")) {
                    if (!"External".equals(reader.getAttributeValue(null, "TargetMode")))
                        result.put(
                                reader.getAttributeValue(null, "Id"),
                                reader.getAttributeValue(null, "Target"));
                }
        } finally {
            reader.close();
        }
        return result;
    }

    private static List<SourceAnchorAligner.Unit> epub(ZipFile zip) throws Exception {
        String opf = "";
        var container = xml(zip, "META-INF/container.xml");
        try {
            while (container.hasNext())
                if (container.next() == XMLStreamConstants.START_ELEMENT
                        && container.getLocalName().equals("rootfile")) {
                    opf = container.getAttributeValue(null, "full-path");
                    break;
                }
        } finally {
            container.close();
        }
        var manifest = xml(zip, opf);
        var hrefs = new LinkedHashMap<String, String>();
        var spine = new ArrayList<String>();
        try {
            while (manifest.hasNext())
                if (manifest.next() == XMLStreamConstants.START_ELEMENT) {
                    if (manifest.getLocalName().equals("item"))
                        hrefs.put(
                                manifest.getAttributeValue(null, "id"),
                                manifest.getAttributeValue(null, "href"));
                    if (manifest.getLocalName().equals("itemref"))
                        spine.add(manifest.getAttributeValue(null, "idref"));
                }
        } finally {
            manifest.close();
        }
        var units = new ArrayList<SourceAnchorAligner.Unit>();
        String directory = opf.contains("/") ? opf.substring(0, opf.lastIndexOf('/')) : "";
        for (String id : spine) {
            String part = resolve(directory, hrefs.getOrDefault(id, ""));
            var entry = zip.getEntry(part);
            if (entry == null) continue;
            byte[] bytes;
            try (var stream = zip.getInputStream(entry)) {
                bytes = stream.readNBytes(8 * 1024 * 1024 + 1);
            }
            if (bytes.length > 8 * 1024 * 1024) throw new IOException("EPUB 章节超过定位预算");
            int block = 0;
            for (var element :
                    Jsoup.parse(new String(bytes, StandardCharsets.UTF_8))
                            .select("h1,h2,h3,h4,h5,h6,p,li,tr")) {
                if (element.parents().stream()
                        .anyMatch(parent -> Set.of("p", "li", "tr").contains(parent.tagName())))
                    continue;
                block++;
                units.add(
                        new SourceAnchorAligner.Unit(
                                element.text(),
                                Map.of("type", "epub", "part", part, "block", block)));
                budget(units, new StringBuilder());
            }
        }
        return units;
    }

    private static String resolve(String directory, String target) {
        String path =
                target.startsWith("/")
                        ? target.substring(1)
                        : directory.isEmpty() ? target : directory + "/" + target;
        return Path.of(path).normalize().toString().replace('\\', '/');
    }

    private static void flush(
            List<SourceAnchorAligner.Unit> units, StringBuilder text, Map<String, Object> locator) {
        if (!text.toString().isBlank())
            units.add(new SourceAnchorAligner.Unit(text.toString().trim(), locator));
        text.setLength(0);
    }

    private static void budget(List<SourceAnchorAligner.Unit> units, StringBuilder text)
            throws IOException {
        if (Thread.currentThread().isInterrupted()
                || units.size() > 200_000
                || text.length() > 2_000_000) throw new IOException("结构定位超过预算或已取消");
    }
}
