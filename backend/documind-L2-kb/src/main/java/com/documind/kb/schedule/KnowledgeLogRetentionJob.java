package com.documind.kb.schedule;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;

/** 只回收过期终态诊断，不删除仍在运行的任务和作为资源归属依据的知识库记录。 */
@Component
public class KnowledgeLogRetentionJob {
    private final JdbcTemplate jdbc;
    private final int days;
    public KnowledgeLogRetentionJob(JdbcTemplate jdbc,@Value("${rag.kb.logs.retention-days:90}") int days) {
        if (days<1) throw new IllegalArgumentException("日志保留天数必须大于 0");
        this.jdbc=jdbc; this.days=days;
    }
    @Scheduled(fixedDelay=86_400_000,initialDelay=60_000)
    @Transactional
    public void clean() {
        Date cutoff=Date.from(Instant.now().minus(days,ChronoUnit.DAYS));
        jdbc.update("DELETE FROM t_knowledge_document_chunk_log WHERE status IN ('success','failed') AND end_time<?",cutoff);
        jdbc.update("DELETE FROM t_knowledge_document_schedule_exec WHERE status IN ('success','failed','skipped') AND end_time<?",cutoff);
    }
}
