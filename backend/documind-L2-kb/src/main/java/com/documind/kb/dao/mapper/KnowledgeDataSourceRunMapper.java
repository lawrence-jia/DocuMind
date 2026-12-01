package com.documind.kb.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.kb.dao.entity.KnowledgeDataSourceRunDO;
import org.apache.ibatis.annotations.Update;

public interface KnowledgeDataSourceRunMapper extends BaseMapper<KnowledgeDataSourceRunDO> {
    @Update("""
            UPDATE t_knowledge_data_source_run
            SET status = 'failed', finished_at = CURRENT_TIMESTAMP,
                message = '同步执行超时，已结束本次运行'
            WHERE status = 'running' AND started_at < CURRENT_TIMESTAMP - INTERVAL '2 hours'
            """)
    int expireInterrupted();
}
