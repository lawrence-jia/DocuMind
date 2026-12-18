package com.documind.rag.prompt;

import cn.hutool.crypto.digest.DigestUtil;
import com.documind.rag.retrieval.RagEvidence;

import java.util.List;

/** Request-local snapshot. Only READ can expose the source beyond the rendered context. */
public record EvidenceSnapshot(List<Passage> passages, boolean truncated) {
    public static final EvidenceSnapshot EMPTY = new EvidenceSnapshot(List.of(), false);

    public EvidenceSnapshot {
        passages = List.copyOf(passages);
    }

    public record Passage(RagEvidence source, RagCitation citation, String context) {}

    public List<RagCitation> citations() {
        return passages.stream().map(Passage::citation).toList();
    }

    public List<String> contexts() {
        return passages.stream().map(Passage::context).toList();
    }

    /** Distinguish changes in source, version, order and rendered text without logging a second body. */
    public String id() {
        var key = new StringBuilder();
        for (var p : passages) {
            var c = p.citation();
            key.append(c.kbId()).append('/').append(c.docId()).append('/').append(c.chunkId())
                    .append('@').append(c.publishedParseVersion()).append(c.contextChunkIds())
                    .append(':').append(p.context().length()).append(':').append(p.context());
        }
        return DigestUtil.sha256Hex(key.toString());
    }
}
