package com.documind.doc.parser;

import java.io.InputStream;
import java.util.Map;
import java.util.Set;

/** Engines only convert files. Shared pre-chunk processing runs once above all engines. */
public interface DocumentParserEngine {
    String name();

    Set<String> formats();

    Map<String, Object> capability();

    DocumentExtraction parse(
            InputStream input, String filename, String format, Map<String, String> options)
            throws Exception;

    default String revision() {
        return "1";
    }
}
