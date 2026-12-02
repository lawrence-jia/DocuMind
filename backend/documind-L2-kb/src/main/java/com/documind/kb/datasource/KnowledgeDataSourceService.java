package com.documind.kb.datasource;

import cn.hutool.core.util.IdUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeDataSourceDO;
import com.documind.kb.dao.entity.KnowledgeDataSourceRunDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeDataSourceMapper;
import com.documind.kb.dao.mapper.KnowledgeDataSourceRunMapper;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class KnowledgeDataSourceService {
    private final KnowledgeBaseMapper knowledgeBases;
    private final KnowledgeDataSourceMapper sources;
    private final KnowledgeDataSourceRunMapper runs;
    private final KnowledgeDataSourceReconciliation reconciliation;

    public List<Source> list(String kbId) {
        requireKnowledgeBase(kbId);
        return sources.selectList(Wrappers.lambdaQuery(KnowledgeDataSourceDO.class)
                .eq(KnowledgeDataSourceDO::getKbId, kbId)
                .orderByAsc(KnowledgeDataSourceDO::getCreateTime)).stream()
                .map(source -> view(source, recentRuns(source.getId(), 1).stream().findFirst().orElse(null))).toList();
    }

    @Transactional
    public Source create(String kbId, Settings settings) {
        requireKnowledgeBase(kbId);
        var source = new KnowledgeDataSourceDO();
        source.setId(IdUtil.getSnowflakeNextIdStr());
        source.setKbId(kbId);
        apply(source, settings);
        sources.insert(source);
        var run = enqueue(source.getId(), "manual");
        return view(source, run);
    }

    @Transactional
    public void update(String kbId, String id, Settings settings) {
        var source = find(kbId, id, true);
        requireIdle(id);
        apply(source, settings);
        sources.update(Wrappers.lambdaUpdate(KnowledgeDataSourceDO.class)
                .eq(KnowledgeDataSourceDO::getId, id)
                .set(KnowledgeDataSourceDO::getName, source.getName())
                .set(KnowledgeDataSourceDO::getKind, source.getKind())
                .set(KnowledgeDataSourceDO::getAddresses, source.getAddresses())
                .set(KnowledgeDataSourceDO::getIntervalMinutes, source.getIntervalMinutes())
                .set(KnowledgeDataSourceDO::getPaused, source.getPaused())
                .set(KnowledgeDataSourceDO::getNextSyncAt, source.getNextSyncAt()));
    }

    @Transactional
    public void delete(String kbId, String id) {
        var source = find(kbId, id, true);
        requireIdle(id);
        reconciliation.withdraw(source, OffsetDateTime.now(ZoneOffset.UTC));
        sources.deleteById(id);
    }

    public List<KnowledgeDataSourceRunDO> history(String kbId, String id) {
        find(kbId, id, false);
        return recentRuns(id, 20);
    }

    @Transactional
    public KnowledgeDataSourceRunDO sync(String kbId, String id) {
        find(kbId, id, true);
        requireIdle(id);
        return enqueue(id, "manual");
    }

    @Transactional
    public boolean queueScheduled(String id) {
        var source = sources.selectOne(Wrappers.lambdaQuery(KnowledgeDataSourceDO.class)
                .eq(KnowledgeDataSourceDO::getId, id).last("FOR UPDATE"));
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        if (source == null || source.getPaused() || source.getNextSyncAt() == null
                || source.getNextSyncAt().isAfter(now) || active(id)) return false;
        enqueue(id, "schedule");
        return true;
    }

    @Transactional
    public void finish(String id, String status, int imported, int updated, int skipped, int failed, String message) {
        finish(id, status, imported, updated, skipped, failed, message, null);
    }

    @Transactional
    public void finish(String id, String status, int imported, int updated, int skipped, int failed, String message,
                       Set<String> discovered) {
        var run = runs.selectById(id);
        if (run == null) return;
        var source = sources.selectOne(Wrappers.lambdaQuery(KnowledgeDataSourceDO.class)
                .eq(KnowledgeDataSourceDO::getId, run.getSourceId()).last("FOR UPDATE"));
        if (source == null) return;
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        int finished = runs.update(Wrappers.lambdaUpdate(KnowledgeDataSourceRunDO.class)
                .eq(KnowledgeDataSourceRunDO::getId, id).eq(KnowledgeDataSourceRunDO::getStatus, "running")
                .set(KnowledgeDataSourceRunDO::getStatus, status)
                .set(KnowledgeDataSourceRunDO::getFinishedAt, now)
                .set(KnowledgeDataSourceRunDO::getImported, imported)
                .set(KnowledgeDataSourceRunDO::getUpdated, updated)
                .set(KnowledgeDataSourceRunDO::getSkipped, skipped)
                .set(KnowledgeDataSourceRunDO::getFailed, failed)
                .set(KnowledgeDataSourceRunDO::getMessage, message));
        if (finished == 1) {
            if ("success".equals(status) && discovered != null) reconciliation.reconcile(source, discovered, now);
            sources.update(Wrappers.lambdaUpdate(KnowledgeDataSourceDO.class)
                    .eq(KnowledgeDataSourceDO::getId, source.getId())
                    .set(KnowledgeDataSourceDO::getNextSyncAt, nextSync(source, now)));
        }
    }

    private KnowledgeDataSourceDO find(String kbId, String id, boolean lock) {
        requireKnowledgeBase(kbId);
        var query = Wrappers.lambdaQuery(KnowledgeDataSourceDO.class)
                .eq(KnowledgeDataSourceDO::getKbId, kbId).eq(KnowledgeDataSourceDO::getId, id);
        if (lock) query.last("FOR UPDATE");
        var source = sources.selectOne(query);
        if (source == null) throw new ClientException("数据源不存在");
        return source;
    }

    private void requireKnowledgeBase(String id) {
        var kb = knowledgeBases.selectById(id);
        if (kb == null) throw new ClientException("知识库不存在");
        if (!"ready".equals(kb.getInitStatus())) throw new ClientException("知识库尚未就绪");
    }

    private boolean active(String id) {
        return runs.exists(Wrappers.lambdaQuery(KnowledgeDataSourceRunDO.class)
                .eq(KnowledgeDataSourceRunDO::getSourceId, id)
                .in(KnowledgeDataSourceRunDO::getStatus, "queued", "running"));
    }

    private void requireIdle(String id) {
        if (active(id)) throw new ClientException("同步正在进行，请等待本轮结束");
    }

    private List<KnowledgeDataSourceRunDO> recentRuns(String id, int size) {
        return runs.selectPage(new Page<>(1, size, false), Wrappers.lambdaQuery(KnowledgeDataSourceRunDO.class)
                .eq(KnowledgeDataSourceRunDO::getSourceId, id)
                .orderByDesc(KnowledgeDataSourceRunDO::getCreateTime, KnowledgeDataSourceRunDO::getId)).getRecords();
    }

    private KnowledgeDataSourceRunDO enqueue(String id, String trigger) {
        var run = new KnowledgeDataSourceRunDO();
        run.setId(IdUtil.getSnowflakeNextIdStr());
        run.setSourceId(id);
        run.setTrigger(trigger);
        run.setStatus("queued");
        run.setCreateTime(OffsetDateTime.now(ZoneOffset.UTC));
        run.setImported(0);
        run.setUpdated(0);
        run.setSkipped(0);
        run.setFailed(0);
        runs.insert(run);
        return run;
    }

    private static void apply(KnowledgeDataSourceDO source, Settings settings) {
        if (!List.of("urls", "feed").contains(settings.kind())) throw new ClientException("请选择有效的数据源类型");
        if (!List.of(0, 15, 60, 360, 1440).contains(settings.intervalMinutes())) throw new ClientException("请选择有效的同步频率");
        var links = settings.addresses().lines().filter(line -> !line.isBlank())
                .map(KnowledgeDataSourceLinks::normalizeUrl).distinct().toList();
        int limit = "feed".equals(settings.kind()) ? 1 : KnowledgeDataSourceLinks.MAX_LINKS;
        if (links.isEmpty() || links.size() > limit) throw new ClientException("请填写 1 至 " + limit + " 个地址");
        source.setName(settings.name().strip());
        source.setKind(settings.kind());
        source.setAddresses(String.join("\n", links));
        source.setIntervalMinutes(settings.intervalMinutes());
        source.setPaused(settings.intervalMinutes() > 0 && settings.paused());
        source.setNextSyncAt(nextSync(source, OffsetDateTime.now(ZoneOffset.UTC)));
    }

    private static OffsetDateTime nextSync(KnowledgeDataSourceDO source, OffsetDateTime now) {
        return source.getPaused() || source.getIntervalMinutes() == 0 ? null : now.plusMinutes(source.getIntervalMinutes());
    }

    private static Source view(KnowledgeDataSourceDO source, KnowledgeDataSourceRunDO latestRun) {
        return new Source(source.getId(), source.getName(), source.getKind(), source.getAddresses(),
                source.getIntervalMinutes(), source.getPaused(), source.getNextSyncAt(), latestRun);
    }

    public record Settings(@NotBlank @Size(max = 100) String name, @NotBlank String kind,
                           @NotBlank @Size(max = 52000) String addresses, int intervalMinutes, boolean paused) { }

    public record Source(String id, String name, String kind, String addresses, int intervalMinutes,
                         boolean paused, OffsetDateTime nextSyncAt, KnowledgeDataSourceRunDO latestRun) { }
}
