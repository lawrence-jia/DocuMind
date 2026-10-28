package com.documind.kb.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.kb.dao.entity.KnowledgeBaseDO;

public interface KnowledgeBaseMapper extends BaseMapper<KnowledgeBaseDO> {
    @org.apache.ibatis.annotations.Select("SELECT * FROM t_knowledge_base WHERE id=#{id}")
    KnowledgeBaseDO selectIncludingDeleted(@org.apache.ibatis.annotations.Param("id") String id);

    /** Collection 永久保留，包含软删除记录，避免旧清理消息误删新空间。 */
    @org.apache.ibatis.annotations.Select("SELECT count(*) FROM t_knowledge_base WHERE collection_name=#{name}")
    long countReservedCollection(@org.apache.ibatis.annotations.Param("name") String name);

    @org.apache.ibatis.annotations.Select("SELECT EXISTS(SELECT 1 FROM t_knowledge_chunk WHERE kb_id=#{kbId} AND deleted=0) " +
            "OR EXISTS(SELECT 1 FROM t_knowledge_vector WHERE collection_name=#{collection})")
    boolean hasIndexedData(@org.apache.ibatis.annotations.Param("kbId") String kbId,
                           @org.apache.ibatis.annotations.Param("collection") String collection);

}
