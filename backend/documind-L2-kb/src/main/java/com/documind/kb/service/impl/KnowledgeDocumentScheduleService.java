package com.documind.kb.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleDO;
import com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper;
import com.documind.kb.enums.SourceType;
import com.documind.kb.schedule.CronScheduleHelper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.util.Date;
import java.util.Objects;

/** 上传、编辑和启停共用的来源校验与调度同步；调用方先锁文档，再锁调度记录。 */
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentScheduleService {
    private final KnowledgeDocumentScheduleMapper scheduleMapper;
    private final KnowledgeScheduleProperties properties;

    public SourceSettings normalize(String type, String location, Integer enabled, String expression) {
        // 老版本本地文档可能未保存 source_type，按本地文件兼容。
        SourceType source = StringUtils.hasText(type) ? SourceType.fromValue(type) : SourceType.FILE;
        if (source == null) throw new ClientException("不支持的文档来源类型");
        int flag = enabled == null ? 0 : enabled;
        if (flag != 0 && flag != 1) throw new ClientException("同步开关只能为 0 或 1");
        String url = StringUtils.hasText(location) ? location.trim() : null;
        String cron = StringUtils.hasText(expression) ? expression.trim() : null;
        if (source == SourceType.FILE) {
            if (url != null || flag == 1 || cron != null) throw new ClientException("本地文件不支持 URL 或定时同步配置");
        } else {
            if (url == null || url.length() > 1024) throw new ClientException("来源地址不能为空且不能超过 1024 个字符");
            try {
                URI uri = URI.create(url);
                if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) || uri.getHost() == null) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException e) { throw new ClientException("来源地址必须是有效的 HTTP/HTTPS URL"); }
            if (flag == 1 && cron == null) throw new ClientException("启用同步时必须填写 Cron 表达式");
            if (cron != null) validateCron(cron);
        }
        return new SourceSettings(source.getValue(), url, flag, cron);
    }

    private void validateCron(String cron) {
        if (cron.length() > 64) throw new ClientException("Cron 表达式不能超过 64 个字符");
        try {
            if (CronScheduleHelper.isIntervalLessThan(cron, new Date(), properties.getMinIntervalSeconds())) {
                throw new ClientException("定时周期不能小于 " + properties.getMinIntervalSeconds() + " 秒，且必须存在后续执行时间");
            }
        } catch (IllegalArgumentException e) { throw new ClientException("Cron 表达式不合法"); }
    }

    /** 与文档配置同事务。未启用时不建空记录；已有记录关闭后保留历史，但不再被扫描。 */
    @Transactional(rollbackFor = Exception.class)
    public void sync(KnowledgeDocumentDO before, KnowledgeDocumentDO after) {
        var schedule = scheduleMapper.selectOne(Wrappers.lambdaQuery(KnowledgeDocumentScheduleDO.class)
                .eq(KnowledgeDocumentScheduleDO::getDocId, after.getId()).last("FOR UPDATE"));
        boolean managed = after.getDataSourceId() != null;
        boolean configured = "url".equals(after.getSourceType())
                && (managed || Integer.valueOf(1).equals(after.getScheduleEnabled()));
        boolean active = configured && Integer.valueOf(1).equals(after.getEnabled());
        if (active && !managed) normalize(after.getSourceType(), after.getSourceLocation(), 1, after.getScheduleCron());
        if (schedule == null) {
            if (!configured) return;
            schedule = KnowledgeDocumentScheduleDO.builder().docId(after.getId()).kbId(after.getKbId())
                    .cronExpr(after.getScheduleCron()).enabled(active ? 1 : 0)
                    .nextRunTime(active && !managed ? next(after) : null).build();
            scheduleMapper.insert(schedule);
            return;
        }
        boolean sourceChanged = before != null && !Objects.equals(before.getSourceLocation(), after.getSourceLocation());
        boolean changed = sourceChanged || !Objects.equals(schedule.getCronExpr(), after.getScheduleCron())
                || !Objects.equals(schedule.getEnabled(), active ? 1 : 0)
                || before != null && (!Objects.equals(before.getScheduleEnabled(), after.getScheduleEnabled())
                    || !Objects.equals(before.getEnabled(), after.getEnabled()));
        if (!changed && (!active || managed || schedule.getNextRunTime() != null)) return;

        var update = Wrappers.lambdaUpdate(KnowledgeDocumentScheduleDO.class)
                .eq(KnowledgeDocumentScheduleDO::getId, schedule.getId())
                .set(KnowledgeDocumentScheduleDO::getCronExpr, after.getScheduleCron())
                .set(KnowledgeDocumentScheduleDO::getEnabled, active ? 1 : 0)
                .set(KnowledgeDocumentScheduleDO::getNextRunTime, active && !managed ? next(after) : null)
                // 使旧 URL/旧 Cron 的在途拉取失去写回资格，不能把旧基线写回来。
                .set(KnowledgeDocumentScheduleDO::getLockOwner, null)
                .set(KnowledgeDocumentScheduleDO::getLockUntil, null)
                .set(KnowledgeDocumentScheduleDO::getUpdateTime, new Date());
        if (sourceChanged) {
            update.set(KnowledgeDocumentScheduleDO::getLastEtag, null)
                    .set(KnowledgeDocumentScheduleDO::getLastModified, null)
                    .set(KnowledgeDocumentScheduleDO::getLastContentHash, null)
                    .set(KnowledgeDocumentScheduleDO::getLastRunTime, null)
                    .set(KnowledgeDocumentScheduleDO::getLastSuccessTime, null)
                    .set(KnowledgeDocumentScheduleDO::getLastStatus, null)
                    .set(KnowledgeDocumentScheduleDO::getLastError, null);
        }
        scheduleMapper.update(update);
    }

    private Date next(KnowledgeDocumentDO document) {
        return CronScheduleHelper.nextRunTime(document.getScheduleCron(), new Date());
    }

    public record SourceSettings(String type, String location, int enabled, String cron) { }
}
