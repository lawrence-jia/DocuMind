package com.documind.kb.schedule;

import com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentScheduleExecMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;

/** 只回收过期终态诊断，不删除仍在运行的任务和作为资源归属依据的知识库记录。 */
@Component
public class KnowledgeLogRetentionJob {
    private final KnowledgeDocumentChunkLogMapper chunkLogs;
    private final KnowledgeDocumentScheduleExecMapper scheduleExecutions;
    private final int days;
    public KnowledgeLogRetentionJob(KnowledgeDocumentChunkLogMapper chunkLogs,
            KnowledgeDocumentScheduleExecMapper scheduleExecutions, @Value("${rag.kb.logs.retention-days:90}") int days) {
        if (days<1) throw new IllegalArgumentException("日志保留天数必须大于 0");
        this.chunkLogs = chunkLogs;
        this.scheduleExecutions = scheduleExecutions;
        this.days = days;
    }
    @Scheduled(fixedDelay=86_400_000,initialDelay=60_000)
    @Transactional
    public void clean() {
        Date cutoff=Date.from(Instant.now().minus(days,ChronoUnit.DAYS));
        chunkLogs.deleteExpired(cutoff);
        scheduleExecutions.deleteExpired(cutoff);
    }
}
