package com.documind.kb.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleExecDO;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Date;

/**
 * 知识库文档定时刷新执行记录 Mapper
 */
@Mapper
public interface KnowledgeDocumentScheduleExecMapper extends BaseMapper<KnowledgeDocumentScheduleExecDO> {
    @Delete("DELETE FROM t_knowledge_document_schedule_exec WHERE status IN ('success', 'failed', 'skipped') AND end_time < #{cutoff}")
    int deleteExpired(@Param("cutoff") Date cutoff);
}
