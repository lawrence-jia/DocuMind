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

    List<SourceRow> findEligibleSources(
            @Param("kbId") String kbId,
            @Param("collectionName") String collectionName,
            @Param("docIds") List<String> docIds);

    record SourceRow(String kbId, String docId, String docName, String fileType) {}
}
