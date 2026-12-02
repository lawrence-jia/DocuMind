package com.documind.kb.ingestion;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.*;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Estimated persisted chunk/index bytes, reserved under a workspace lock before index writes. */
@Service
@RequiredArgsConstructor
public class IndexStorageLedger {
    private final JdbcTemplate jdbc;

    public long estimate(
            List<KnowledgeChunkDO> rows, boolean vector, boolean keyword, int dimension) {
        long bytes = 0;
        for (var c : rows) {
            bytes += Utf8Text.clean(c.getContent()).getBytes(StandardCharsets.UTF_8).length + 256;
            if (!"parent_text".equals(c.getChunkType())) {
                if (keyword)
                    bytes += c.embeddingContent().getBytes(StandardCharsets.UTF_8).length * 2L;
                if (vector)
                    bytes +=
                            4L * dimension
                                    + c.embeddingContent().getBytes(StandardCharsets.UTF_8).length;
            }
        }
        return bytes;
    }

    public void reserve(KnowledgeBaseDO kb, String doc, long version, String owner, long bytes) {
        String scope = Objects.requireNonNullElse(kb.getStorageScopeId(), "default");
        jdbc.update(
                "INSERT INTO t_index_storage_scope(id) VALUES(?) ON CONFLICT DO NOTHING", scope);
        jdbc.queryForObject(
                "SELECT quota_bytes FROM t_index_storage_scope WHERE id=? FOR UPDATE",
                Long.class,
                scope);
        Long existing =
                jdbc.queryForObject(
                        "SELECT count(*) FROM t_document_index_allocation WHERE doc_id=? AND parse_version=? AND owner_key=?",
                        Long.class,
                        doc,
                        version,
                        owner);
        if (existing > 0) return;
        long quota =
                jdbc.queryForObject(
                        "SELECT quota_bytes FROM t_index_storage_scope WHERE id=?",
                        Long.class,
                        scope);
        long used =
                jdbc.queryForObject(
                        "SELECT COALESCE(sum(bytes),0) FROM t_document_index_allocation WHERE scope_id=?",
                        Long.class,
                        scope);
        if (quota > 0 && bytes > quota - used) throw new ClientException("工作区索引存储配额不足");
        jdbc.update(
                "INSERT INTO t_document_index_allocation(doc_id,parse_version,owner_key,kb_id,scope_id,bytes,status) VALUES(?,?,?,?,?,?,'reserved')",
                doc,
                version,
                owner,
                kb.getId(),
                scope,
                bytes);
    }

    public void commit(String doc, long version, String owner) {
        jdbc.update(
                "UPDATE t_document_index_allocation SET status='committed' WHERE doc_id=? AND parse_version=? AND owner_key=?",
                doc,
                version,
                owner);
    }

    public void release(String doc, long version, String owner) {
        jdbc.update(
                "DELETE FROM t_document_index_allocation WHERE doc_id=? AND parse_version=? AND owner_key=? AND status='reserved'",
                doc,
                version,
                owner);
    }

    public void retire(String doc) {
        jdbc.update("DELETE FROM t_document_index_allocation WHERE doc_id=?", doc);
    }

    public void retire(String doc, long version) {
        jdbc.update("DELETE FROM t_document_index_allocation WHERE doc_id=? AND parse_version=?", doc, version);
    }

    public record Usage(long quotaBytes, long usedBytes, long reservedBytes) {}

    public Usage usage(String scope) {
        return jdbc.queryForObject(
                """
                SELECT s.quota_bytes,
                       COALESCE(sum(a.bytes) FILTER (WHERE a.status='committed'),0) AS used_bytes,
                       COALESCE(sum(a.bytes) FILTER (WHERE a.status='reserved'),0) AS reserved_bytes
                FROM t_index_storage_scope s LEFT JOIN t_document_index_allocation a ON a.scope_id=s.id
                WHERE s.id=? GROUP BY s.id
                """,
                (row, index) -> new Usage(row.getLong("quota_bytes"), row.getLong("used_bytes"),
                        row.getLong("reserved_bytes")),
                scope);
    }
}
