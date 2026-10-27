package com.documind.kb.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleDO;
import org.apache.ibatis.annotations.Mapper;

/**
 * 知识库文档定时刷新任务 Mapper
 */
@Mapper
public interface KnowledgeDocumentScheduleMapper extends BaseMapper<KnowledgeDocumentScheduleDO> {
}
