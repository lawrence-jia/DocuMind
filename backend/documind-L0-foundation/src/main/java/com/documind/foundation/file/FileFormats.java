package com.documind.foundation.file;

import com.documind.foundation.exceptions.ServiceException;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipInputStream;

/** Small shared format catalog; storage does not depend on a document parser. */
public final class FileFormats {
    private FileFormats() {}

    private static final Map<String, String> TYPES =
            Map.ofEntries(
                    Map.entry("txt", "text/plain"),
                    Map.entry("md", "text/markdown"),
                    Map.entry("csv", "text/csv"),
                    Map.entry("tsv", "text/tab-separated-values"),
                    Map.entry("json", "application/json"),
                    Map.entry("jsonl", "application/x-ndjson"),
                    Map.entry("pdf", "application/pdf"),
                    Map.entry("doc", "application/msword"),
                    Map.entry(
                            "docx",
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
                    Map.entry("xls", "application/vnd.ms-excel"),
                    Map.entry(
                            "xlsx",
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
                    Map.entry("ppt", "application/vnd.ms-powerpoint"),
                    Map.entry(
                            "pptx",
                            "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
                    Map.entry("html", "text/html"),
                    Map.entry("mhtml", "message/rfc822"),
                    Map.entry("epub", "application/epub+zip"),
                    Map.entry("xmind", "application/x-xmind"),
                    Map.entry("png", "image/png"),
                    Map.entry("jpg", "image/jpeg"),
                    Map.entry("gif", "image/gif"),
                    Map.entry("bmp", "image/bmp"),
                    Map.entry("tiff", "image/tiff"),
                    Map.entry("webp", "image/webp"));
    public static final Set<String> TEXT = Set.of("txt", "md", "csv", "tsv", "json", "jsonl");

    public record Format(String extension, String mimeType) {}

    public static String extension(String name) {
        String value =
                name == null
                        ? ""
                        : name.substring(name.lastIndexOf('.') + 1).trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "markdown" -> "md";
            case "jpeg" -> "jpg";
            case "tif" -> "tiff";
            case "htm", "xhtml" -> "html";
            case "mht" -> "mhtml";
            case "ndjson" -> "jsonl";
            default -> value;
        };
    }

    public static String mime(String extension) {
        return TYPES.getOrDefault(extension(extension), "application/octet-stream");
    }

    public static String fromMime(String mime) {
        return TYPES.entrySet().stream()
                .filter(e -> e.getValue().equals(mime))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElseThrow(() -> new ServiceException("不支持的文件类型: " + mime));
    }

    public static Set<String> extensions() {
        return TYPES.keySet();
    }

    /** Caller owns a rewindable stream. The file name is only a hint for text and OLE subtypes. */
    public static Format detect(InputStream input, String filename) throws IOException {
        if (!input.markSupported()) throw new IllegalArgumentException("格式检查需要可复位输入流");
        input.mark(2 * 1024 * 1024 + 1);
        String type;
        try {
            byte[] head = input.readNBytes(8192);
            String ascii = new String(head, StandardCharsets.ISO_8859_1);
            String hint = extension(filename);
            if (ascii.startsWith("%PDF-")) type = "pdf";
            else if (starts(head, 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) type = "png";
            else if (starts(head, 0xff, 0xd8, 0xff)) type = "jpg";
            else if (ascii.startsWith("GIF87a") || ascii.startsWith("GIF89a")) type = "gif";
            else if (ascii.startsWith("BM")) type = "bmp";
            else if (starts(head, 0x49, 0x49, 42, 0) || starts(head, 0x4d, 0x4d, 0, 42))
                type = "tiff";
            else if (ascii.startsWith("RIFF")
                    && ascii.length() >= 12
                    && ascii.substring(8, 12).equals("WEBP")) type = "webp";
            else if (starts(head, 0xd0, 0xcf, 0x11, 0xe0, 0xa1, 0xb1, 0x1a, 0xe1)) {
                if (!Set.of("doc", "xls", "ppt").contains(hint))
                    throw new ServiceException("OLE 文档需要 doc、xls 或 ppt 后缀");
                type = hint;
            } else if (ascii.startsWith("PK\003\004")) {
                input.reset();
                input.mark(2 * 1024 * 1024 + 1);
                type = zipType(input);
            } else {
                boolean utf16 = starts(head, 0xff, 0xfe) || starts(head, 0xfe, 0xff);
                if (!utf16)
                    for (byte b : head) if (b == 0) throw new ServiceException("不支持的二进制文件格式");
                String text =
                        (starts(head, 0xef, 0xbb, 0xbf) ? ascii.substring(3) : ascii)
                                .stripLeading()
                                .toLowerCase(Locale.ROOT);
                if (text.contains("mime-version:") && text.contains("multipart/related"))
                    type = "mhtml";
                else if (text.startsWith("<!doctype html") || text.startsWith("<html"))
                    type = "html";
                else if (Set.of("html", "mhtml").contains(hint) || TEXT.contains(hint)) type = hint;
                else type = "txt";
            }
        } finally {
            input.reset();
        }
        return new Format(type, mime(type));
    }

    private static String zipType(InputStream input) throws IOException {
        // Do not close the caller's stream; bound compressed reads and expanded entries
        // independently.
        var zip =
                new ZipInputStream(
                        new FilterInputStream(input) {
                            int count;

                            public int read() throws IOException {
                                if (++count > 2 * 1024 * 1024)
                                    throw new IOException("ZIP 格式目录超过探测预算");
                                return super.read();
                            }

                            public int read(byte[] b, int o, int l) throws IOException {
                                int n = super.read(b, o, Math.min(l, 2 * 1024 * 1024 - count + 1));
                                if (n > 0 && (count += n) > 2 * 1024 * 1024)
                                    throw new IOException("ZIP 格式目录超过探测预算");
                                return n;
                            }
                        });
        long expanded = 0;
        for (int i = 0; i < 128; i++) {
            var entry = zip.getNextEntry();
            if (entry == null) break;
            String name = entry.getName();
            if (name.equals("[Content_Types].xml")) {
                String manifest = new String(zip.readNBytes(128 * 1024), StandardCharsets.UTF_8);
                if (manifest.contains("wordprocessingml.document.main+xml")) return "docx";
                if (manifest.contains("spreadsheetml.sheet.main+xml")) return "xlsx";
                if (manifest.contains("presentationml.presentation.main+xml")) return "pptx";
            }
            if (name.equals("mimetype")
                    && new String(zip.readNBytes(128), StandardCharsets.UTF_8)
                            .equals("application/epub+zip")) return "epub";
            if (name.equals("content.json") || name.equals("content.xml")) {
                String content = new String(zip.readNBytes(128 * 1024), StandardCharsets.UTF_8);
                if (content.contains("rootTopic") || content.contains("urn:xmind:xmap"))
                    return "xmind";
                break;
            }
            int consumed = zip.readNBytes(512 * 1024 + 1).length;
            expanded += consumed;
            if (consumed > 512 * 1024 || expanded > 1024 * 1024 || entry.getSize() > 512 * 1024)
                break;
        }
        throw new ServiceException("ZIP 容器不是可识别的 Office、EPUB 或 XMind 文件");
    }

    private static boolean starts(byte[] bytes, int... signature) {
        if (bytes.length < signature.length) return false;
        for (int i = 0; i < signature.length; i++)
            if ((bytes[i] & 255) != signature[i]) return false;
        return true;
    }
}
