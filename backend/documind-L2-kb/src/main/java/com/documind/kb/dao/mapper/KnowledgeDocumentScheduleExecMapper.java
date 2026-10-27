package com.documind.kb.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleExecDO;
import org.apache.ibatis.annotations.Mapper;

/**
 * 知识库文档定时刷新执行记录 Mapper
 */
@Mapper
public interface KnowledgeDocumentScheduleExecMapper extends BaseMapper<KnowledgeDocumentScheduleExecDO> {
}
