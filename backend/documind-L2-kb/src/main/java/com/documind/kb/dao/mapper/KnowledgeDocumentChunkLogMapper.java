package com.documind.kb.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.kb.dao.entity.KnowledgeDocumentChunkLogDO;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Date;

/**
 * 知识库文档分块日志 Mapper
 */
@Mapper
public interface KnowledgeDocumentChunkLogMapper extends BaseMapper<KnowledgeDocumentChunkLogDO> {
    @Delete("DELETE FROM t_knowledge_document_chunk_log WHERE status IN ('success', 'failed') AND end_time < #{cutoff}")
    int deleteExpired(@Param("cutoff") Date cutoff);
}
