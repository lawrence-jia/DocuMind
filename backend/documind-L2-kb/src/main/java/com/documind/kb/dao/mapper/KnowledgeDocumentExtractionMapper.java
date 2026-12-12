package com.documind.kb.dao.mapper;

import com.documind.foundation.database.JooqPgSupport;
import com.documind.jooq.tables.records.TKnowledgeDocumentExtractionRecord;
import com.documind.kb.dao.entity.KnowledgeDocumentExtractionDO;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;

import static com.documind.jooq.Tables.T_KNOWLEDGE_BASE;
import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT;
import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT_ASSET;
import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT_EXTRACTION;
import static com.documind.jooq.Tables.T_RESOURCE_BINDING;

@Repository
@RequiredArgsConstructor
public class KnowledgeDocumentExtractionMapper {

    private static final short NOT_DELETED = (short) 0;

    private final DSLContext dsl;

    public KnowledgeDocumentExtractionDO selectById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_EXTRACTION)
                .where(T_KNOWLEDGE_DOCUMENT_EXTRACTION.ID.eq(id))
                .fetchOne(this::toDO);
    }

    public void saveResult(KnowledgeDocumentExtractionDO row) {
        dsl.insertInto(T_KNOWLEDGE_DOCUMENT_EXTRACTION)
                .set(T_KNOWLEDGE_DOCUMENT_EXTRACTION.ID, row.getId())
                .set(T_KNOWLEDGE_DOCUMENT_EXTRACTION.DOC_ID, row.getDocId())
                .set(T_KNOWLEDGE_DOCUMENT_EXTRACTION.SOURCE_KEY, row.getSourceKey())
                .set(T_KNOWLEDGE_DOCUMENT_EXTRACTION.RESULT_JSON, JooqPgSupport.jsonb(row.getResultJson()))
                .set(T_KNOWLEDGE_DOCUMENT_EXTRACTION.CREATE_TIME, LocalDateTime.now())
                .onConflict(T_KNOWLEDGE_DOCUMENT_EXTRACTION.ID)
                .doUpdate()
                .set(T_KNOWLEDGE_DOCUMENT_EXTRACTION.RESULT_JSON, DSL.excluded(T_KNOWLEDGE_DOCUMENT_EXTRACTION.RESULT_JSON))
                .set(T_KNOWLEDGE_DOCUMENT_EXTRACTION.CREATE_TIME, DSL.excluded(T_KNOWLEDGE_DOCUMENT_EXTRACTION.CREATE_TIME))
                .execute();
    }

    public void saveAsset(String extractionId, String id, String mime, byte[] data) {
        dsl.insertInto(T_KNOWLEDGE_DOCUMENT_ASSET)
                .set(T_KNOWLEDGE_DOCUMENT_ASSET.EXTRACTION_ID, extractionId)
                .set(T_KNOWLEDGE_DOCUMENT_ASSET.ID, id)
                .set(T_KNOWLEDGE_DOCUMENT_ASSET.MIME_TYPE, mime)
                .set(T_KNOWLEDGE_DOCUMENT_ASSET.CONTENT, data)
                .onConflict(T_KNOWLEDGE_DOCUMENT_ASSET.EXTRACTION_ID, T_KNOWLEDGE_DOCUMENT_ASSET.ID)
                .doNothing()
                .execute();
    }

    public void saveResourceAsset(String extractionId, String id, String mime, String resourceRef) {
        dsl.insertInto(T_KNOWLEDGE_DOCUMENT_ASSET)
                .set(T_KNOWLEDGE_DOCUMENT_ASSET.EXTRACTION_ID, extractionId)
                .set(T_KNOWLEDGE_DOCUMENT_ASSET.ID, id)
                .set(T_KNOWLEDGE_DOCUMENT_ASSET.MIME_TYPE, mime)
                .set(T_KNOWLEDGE_DOCUMENT_ASSET.RESOURCE_REF, resourceRef)
                .onConflict(T_KNOWLEDGE_DOCUMENT_ASSET.EXTRACTION_ID, T_KNOWLEDGE_DOCUMENT_ASSET.ID)
                .doUpdate()
                .set(T_KNOWLEDGE_DOCUMENT_ASSET.RESOURCE_REF, DSL.excluded(T_KNOWLEDGE_DOCUMENT_ASSET.RESOURCE_REF))
                .set(T_KNOWLEDGE_DOCUMENT_ASSET.CONTENT, (byte[]) null)
                .set(T_KNOWLEDGE_DOCUMENT_ASSET.MIME_TYPE, DSL.excluded(T_KNOWLEDGE_DOCUMENT_ASSET.MIME_TYPE))
                .execute();
    }

    public void releaseKnowledgeBaseAssets(String kbId) {
        dsl.deleteFrom(T_RESOURCE_BINDING)
                .where(T_RESOURCE_BINDING.OWNER_TYPE.eq("knowledge_document"))
                .and(T_RESOURCE_BINDING.OWNER_ID.in(
                        dsl.select(T_KNOWLEDGE_DOCUMENT.ID)
                                .from(T_KNOWLEDGE_DOCUMENT)
                                .where(T_KNOWLEDGE_DOCUMENT.KB_ID.eq(kbId))))
                .execute();
    }

    public AssetRow findAsset(String extractionId, String docId, String id) {
        var a = T_KNOWLEDGE_DOCUMENT_ASSET.as("a");
        var e = T_KNOWLEDGE_DOCUMENT_EXTRACTION.as("e");
        var d = T_KNOWLEDGE_DOCUMENT.as("d");
        var kb = T_KNOWLEDGE_BASE.as("kb");
        return dsl.select(a.MIME_TYPE, a.CONTENT, a.RESOURCE_REF)
                .from(a)
                .join(e).on(e.ID.eq(a.EXTRACTION_ID))
                .join(d).on(d.ID.eq(e.DOC_ID))
                .join(kb).on(kb.ID.eq(d.KB_ID))
                .where(a.EXTRACTION_ID.eq(extractionId))
                .and(e.DOC_ID.eq(docId))
                .and(a.ID.eq(id))
                .and(d.DELETED.eq(NOT_DELETED))
                .and(kb.DELETED.eq(NOT_DELETED))
                .fetchOne(r -> new AssetRow(
                        r.get(a.MIME_TYPE),
                        r.get(a.CONTENT),
                        r.get(a.RESOURCE_REF)));
    }

    public void deleteDocument(String docId) {
        dsl.deleteFrom(T_KNOWLEDGE_DOCUMENT_EXTRACTION)
                .where(T_KNOWLEDGE_DOCUMENT_EXTRACTION.DOC_ID.eq(docId))
                .execute();
    }

    public void deleteKnowledgeBase(String kbId) {
        dsl.deleteFrom(T_KNOWLEDGE_DOCUMENT_EXTRACTION)
                .where(T_KNOWLEDGE_DOCUMENT_EXTRACTION.DOC_ID.in(
                        dsl.select(T_KNOWLEDGE_DOCUMENT.ID)
                                .from(T_KNOWLEDGE_DOCUMENT)
                                .where(T_KNOWLEDGE_DOCUMENT.KB_ID.eq(kbId))))
                .execute();
    }

    private KnowledgeDocumentExtractionDO toDO(TKnowledgeDocumentExtractionRecord r) {
        KnowledgeDocumentExtractionDO d = new KnowledgeDocumentExtractionDO();
        d.setId(r.getId());
        d.setDocId(r.getDocId());
        d.setSourceKey(r.getSourceKey());
        d.setResultJson(JooqPgSupport.jsonbString(r.getResultJson()));
        d.setCreateTime(JooqPgSupport.toDate(r.getCreateTime()));
        return d;
    }

    public record AssetRow(String mimeType, byte[] content, String resourceRef) {
        public AssetRow(String mimeType, byte[] content) {
            this(mimeType, content, null);
        }
    }
}
