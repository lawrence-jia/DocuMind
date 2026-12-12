package com.documind.kb.ingestion;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeChunkDO;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

import static com.documind.jooq.Tables.T_DOCUMENT_INDEX_ALLOCATION;
import static com.documind.jooq.Tables.T_INDEX_STORAGE_SCOPE;

/** Estimated persisted chunk/index bytes, reserved under a workspace lock before index writes. */
@Service
@RequiredArgsConstructor
public class IndexStorageLedger {
    private final DSLContext dsl;

    public long estimate(
            List<KnowledgeChunkDO> rows, boolean vector, boolean keyword, int dimension) {
        long bytes = 0;
        for (var c : rows) {
            bytes += Utf8Text.clean(c.getContent()).getBytes(StandardCharsets.UTF_8).length + 256;
            if (!"parent_text".equals(c.getChunkType())) {
                if (keyword)
                    bytes += c.embeddingContent().getBytes(StandardCharsets.UTF_8).length * 2L;
                if (vector)
                    bytes += 4L * dimension
                            + c.embeddingContent().getBytes(StandardCharsets.UTF_8).length;
            }
        }
        return bytes;
    }

    public void reserve(KnowledgeBaseDO kb, String doc, long version, String owner, long bytes) {
        String scope = Objects.requireNonNullElse(kb.getStorageScopeId(), "default");
        dsl.insertInto(T_INDEX_STORAGE_SCOPE)
                .set(T_INDEX_STORAGE_SCOPE.ID, scope)
                .onConflictDoNothing()
                .execute();
        dsl.select(T_INDEX_STORAGE_SCOPE.QUOTA_BYTES)
                .from(T_INDEX_STORAGE_SCOPE)
                .where(T_INDEX_STORAGE_SCOPE.ID.eq(scope))
                .forUpdate()
                .fetchOne();
        Long existing = dsl.selectCount()
                .from(T_DOCUMENT_INDEX_ALLOCATION)
                .where(T_DOCUMENT_INDEX_ALLOCATION.DOC_ID.eq(doc))
                .and(T_DOCUMENT_INDEX_ALLOCATION.PARSE_VERSION.eq(version))
                .and(T_DOCUMENT_INDEX_ALLOCATION.OWNER_KEY.eq(owner))
                .fetchOne(0, Long.class);
        if (existing != null && existing > 0) {
            return;
        }
        Long quotaVal = dsl.select(T_INDEX_STORAGE_SCOPE.QUOTA_BYTES)
                .from(T_INDEX_STORAGE_SCOPE)
                .where(T_INDEX_STORAGE_SCOPE.ID.eq(scope))
                .fetchOne(T_INDEX_STORAGE_SCOPE.QUOTA_BYTES);
        long quota = quotaVal == null ? 0L : quotaVal;
        Long usedVal = dsl.resultQuery(
                        "SELECT COALESCE(sum(bytes),0) FROM t_document_index_allocation WHERE scope_id=?",
                        scope)
                .fetchOne(0, Long.class);
        long used = usedVal == null ? 0L : usedVal;
        if (quota > 0 && bytes > quota - used) {
            throw new ClientException("工作区索引存储配额不足");
        }
        dsl.insertInto(T_DOCUMENT_INDEX_ALLOCATION)
                .set(T_DOCUMENT_INDEX_ALLOCATION.DOC_ID, doc)
                .set(T_DOCUMENT_INDEX_ALLOCATION.PARSE_VERSION, version)
                .set(T_DOCUMENT_INDEX_ALLOCATION.OWNER_KEY, owner)
                .set(T_DOCUMENT_INDEX_ALLOCATION.KB_ID, kb.getId())
                .set(T_DOCUMENT_INDEX_ALLOCATION.SCOPE_ID, scope)
                .set(T_DOCUMENT_INDEX_ALLOCATION.BYTES, bytes)
                .set(T_DOCUMENT_INDEX_ALLOCATION.STATUS, "reserved")
                .execute();
    }

    public void commit(String doc, long version, String owner) {
        dsl.update(T_DOCUMENT_INDEX_ALLOCATION)
                .set(T_DOCUMENT_INDEX_ALLOCATION.STATUS, "committed")
                .where(T_DOCUMENT_INDEX_ALLOCATION.DOC_ID.eq(doc))
                .and(T_DOCUMENT_INDEX_ALLOCATION.PARSE_VERSION.eq(version))
                .and(T_DOCUMENT_INDEX_ALLOCATION.OWNER_KEY.eq(owner))
                .execute();
    }

    public void release(String doc, long version, String owner) {
        dsl.deleteFrom(T_DOCUMENT_INDEX_ALLOCATION)
                .where(T_DOCUMENT_INDEX_ALLOCATION.DOC_ID.eq(doc))
                .and(T_DOCUMENT_INDEX_ALLOCATION.PARSE_VERSION.eq(version))
                .and(T_DOCUMENT_INDEX_ALLOCATION.OWNER_KEY.eq(owner))
                .and(T_DOCUMENT_INDEX_ALLOCATION.STATUS.eq("reserved"))
                .execute();
    }

    public void retire(String doc) {
        dsl.deleteFrom(T_DOCUMENT_INDEX_ALLOCATION)
                .where(T_DOCUMENT_INDEX_ALLOCATION.DOC_ID.eq(doc))
                .execute();
    }

    public void retire(String doc, long version) {
        dsl.deleteFrom(T_DOCUMENT_INDEX_ALLOCATION)
                .where(T_DOCUMENT_INDEX_ALLOCATION.DOC_ID.eq(doc))
                .and(T_DOCUMENT_INDEX_ALLOCATION.PARSE_VERSION.eq(version))
                .execute();
    }

    public record Usage(long quotaBytes, long usedBytes, long reservedBytes) {}

    public Usage usage(String scope) {
        return dsl.resultQuery(
                        """
                        SELECT s.quota_bytes,
                               COALESCE(sum(a.bytes) FILTER (WHERE a.status='committed'),0) AS used_bytes,
                               COALESCE(sum(a.bytes) FILTER (WHERE a.status='reserved'),0) AS reserved_bytes
                        FROM t_index_storage_scope s LEFT JOIN t_document_index_allocation a ON a.scope_id=s.id
                        WHERE s.id=? GROUP BY s.id
                        """,
                        scope)
                .fetchOne(r -> new Usage(
                        r.get("quota_bytes", Long.class),
                        r.get("used_bytes", Long.class),
                        r.get("reserved_bytes", Long.class)));
    }
}
