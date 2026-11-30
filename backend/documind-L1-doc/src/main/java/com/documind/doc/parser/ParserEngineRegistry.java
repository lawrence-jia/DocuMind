package com.documind.doc.parser;

import com.documind.foundation.exceptions.ServiceException;

import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class ParserEngineRegistry {
    private final Map<String, DocumentParserEngine> engines;

    public ParserEngineRegistry(List<DocumentParserEngine> implementations) {
        var entries = new LinkedHashMap<String, DocumentParserEngine>();
        for (var engine : implementations)
            if (entries.putIfAbsent(engine.name(), engine) != null)
                throw new IllegalStateException("重复的解析引擎: " + engine.name());
        engines = Collections.unmodifiableMap(entries);
    }

    public DocumentParserEngine get(String name) {
        var engine = engines.get(name);
        if (engine == null) throw new ServiceException("不支持的文档解析引擎: " + name);
        return engine;
    }

    public Collection<DocumentParserEngine> all() {
        return engines.values();
    }
}
