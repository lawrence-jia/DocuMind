package com.documind.kb.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.kb.dao.entity.KnowledgeDataSourceDO;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface KnowledgeDataSourceMapper extends BaseMapper<KnowledgeDataSourceDO> {
    @Select("""
            SELECT source.id
            FROM t_knowledge_data_source source
            JOIN t_knowledge_base kb ON kb.id = source.kb_id
            WHERE kb.deleted = 0 AND kb.init_status = 'ready'
              AND source.paused = FALSE AND source.next_sync_at <= CURRENT_TIMESTAMP
              AND NOT EXISTS (
                  SELECT 1 FROM t_knowledge_data_source_run run
                  WHERE run.source_id = source.id AND run.status IN ('queued', 'running')
              )
            ORDER BY source.next_sync_at, source.id
            LIMIT 20
            """)
    List<String> due();
}
