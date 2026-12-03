package com.documind.kb.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;

import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface KnowledgeDocumentMapper extends BaseMapper<KnowledgeDocumentDO> {
    @org.apache.ibatis.annotations.Select(
            "SELECT * FROM t_knowledge_document WHERE id=#{id} AND deleted=0 FOR UPDATE")
    @org.apache.ibatis.annotations.Options(
            flushCache = org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE,
            useCache = false)
    @org.apache.ibatis.annotations.Results({
        @org.apache.ibatis.annotations.Result(
                column = "processing_config",
                property = "processingConfig",
                typeHandler = com.documind.foundation.database.JsonbTypeHandler.class),
        @org.apache.ibatis.annotations.Result(
                column = "processing_errors",
                property = "processingErrors",
                typeHandler = com.documind.foundation.database.JsonbTypeHandler.class),
        @org.apache.ibatis.annotations.Result(
                column = "summary_profile",
                property = "summaryProfile",
                typeHandler = com.documind.foundation.database.JsonbTypeHandler.class),
        @org.apache.ibatis.annotations.Result(
                column = "published_config",
                property = "publishedConfig",
                typeHandler = com.documind.foundation.database.JsonbTypeHandler.class)
    })
    KnowledgeDocumentDO lockCurrent(String id);

    // Serialize manual relation edits within a knowledge base before checking the predecessor chain.
    @org.apache.ibatis.annotations.Select("""
            SELECT 1 FROM pg_advisory_xact_lock(4091275, hashtext((
                SELECT kb_id FROM t_knowledge_document WHERE id=#{docId} AND deleted=0
            )))
            """)
    @org.apache.ibatis.annotations.Options(
            flushCache = org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE,
            useCache = false)
    Integer lockGovernance(@Param("docId") String docId);

    @org.apache.ibatis.annotations.Select("""
            WITH RECURSIVE chain(id, supersedes_doc_id) AS (
                SELECT id, supersedes_doc_id FROM t_knowledge_document WHERE id=#{predecessorId} AND deleted=0
                UNION
                SELECT d.id, d.supersedes_doc_id FROM t_knowledge_document d JOIN chain c
                    ON d.id=c.supersedes_doc_id WHERE d.deleted=0
            )
            SELECT EXISTS (SELECT 1 FROM chain WHERE id=#{docId})
            """)
    boolean predecessorChainContains(@Param("predecessorId") String predecessorId, @Param("docId") String docId);

    List<SourceRow> findEligibleSources(
            @Param("kbId") String kbId,
            @Param("collectionName") String collectionName,
            @Param("docIds") List<String> docIds);

    record SourceRow(String kbId, String docId, String docName, String fileType) {}
}
