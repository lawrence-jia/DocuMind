package com.documind.kb.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Date;
import java.util.List;

public interface KnowledgeBaseMapper extends BaseMapper<KnowledgeBaseDO> {
    KnowledgeBaseDO selectIncludingDeleted(@Param("id") String id);

    /** Collection 永久保留，包含软删除记录，避免旧清理消息误删新空间。 */
    @Select("SELECT count(*) FROM t_knowledge_base WHERE collection_name=#{name}")
    long countReservedCollection(@Param("name") String name);

    @Select("SELECT EXISTS(SELECT 1 FROM t_knowledge_chunk WHERE kb_id=#{kbId} AND deleted=0) " +
            "OR EXISTS(SELECT 1 FROM t_knowledge_vector WHERE collection_name=#{collection})")
    boolean hasIndexedData(@Param("kbId") String kbId,
                           @Param("collection") String collection);

    List<String> selectDueInitialization();

    int claimInitialization(@Param("id") String id, @Param("lease") Date lease);

    void finishInitialization(@Param("id") String id, @Param("lease") Date lease,
                              @Param("status") String status, @Param("error") String error, @Param("next") Date next);
}
