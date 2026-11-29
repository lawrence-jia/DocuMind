package com.documind.console.audit.service;

import org.springframework.beans.factory.annotation.Value;
import com.documind.repository.audit.dao.mapper.BizChangeLogMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.LoggerFactory;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;

@Component
public class AuditRetentionJob {
    public record Run(long startedAt,long finishedAt,int deleted,String status,String error) { }
    public record Policy(boolean enabled,int days,String cron,int maxBatchRows,Run lastRun) { }
    private final BizChangeLogMapper logs;
    private final TransactionTemplate tx;
    private final boolean enabled;
    private final int days;
    private final String cron;
    private volatile Run lastRun;
    public AuditRetentionJob(BizChangeLogMapper logs,PlatformTransactionManager manager,
            @Value("${documind.audit.retention-enabled:true}") boolean enabled,
            @Value("${documind.audit.retention-days:180}") int days,
            @Value("${documind.audit.cleanup-cron:0 17 2 * * *}") String cron) {
        if(days<1) throw new IllegalArgumentException("审计保留天数须大于 0；停用请设置 retention-enabled=false");
        this.logs=logs;this.tx=new TransactionTemplate(manager);this.tx.setTimeout(10);this.enabled=enabled;this.days=days;this.cron=cron;
    }
    public Policy policy() {return new Policy(enabled,days,cron,20000,lastRun);}
    @Scheduled(cron="${documind.audit.cleanup-cron:0 17 2 * * *}")
    public synchronized void clean() {
        if(!enabled) return;
        long started=System.currentTimeMillis();int deleted=0;Date cutoff=Date.from(Instant.now().minus(days,ChronoUnit.DAYS));
        try {
            for(int i=0;i<20;i++) {
                Integer count=tx.execute(status->logs.deleteExpiredBatch(cutoff));
                deleted+=count==null?0:count;
                if(count==null || count<1000) break;
            }
            lastRun=new Run(started,System.currentTimeMillis(),deleted,deleted==20000?"BATCH_LIMIT":"SUCCESS",null);
        } catch(RuntimeException failure) {
            lastRun=new Run(started,System.currentTimeMillis(),deleted,"FAILED",failure.getClass().getSimpleName());
            LoggerFactory.getLogger(getClass()).warn("审计保留任务失败 ({})",failure.getClass().getSimpleName());
        }
    }
}
