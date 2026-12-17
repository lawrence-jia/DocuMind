package com.documind.rag.service;

import com.documind.rag.dao.RagIds;
import com.documind.foundation.constants.BizChangeLogContext;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.rag.dao.mapper.QueryTermMappingMapper;
import com.documind.rag.dao.mapper.QueryTermMappingMapper.MappingRow;
import com.documind.rag.dao.mapper.QueryTermMappingMapper.RuleValues;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;

@Service
@RequiredArgsConstructor
public class QueryTermMappingService {
    private final RagIds ragIds;
    private final QueryTermMappingMapper mappings;
    private final BizChangeLogContext audit;

    public Page page(int current, int size, String keyword) {
        if (current < 1 || size < 1 || size > 100 || (long) (current - 1) * size > Integer.MAX_VALUE) {
            throw new ClientException("分页参数无效");
        }
        String search = keyword == null ? "" : keyword.strip();
        if (search.codePointCount(0, search.length()) > 128) {
            throw new ClientException("搜索词过长");
        }
        long total = mappings.countGlobal(search);
        List<Mapping> rows = mappings.selectGlobalPage(search, size, (current - 1) * size).stream()
                .map(row -> new Mapping(row.id(), row.sourceTerm(), row.targetTerm(), row.matchType(),
                        row.priority(), row.enabled() == 1, row.remark(), row.createTime(), row.updateTime()))
                .toList();
        return new Page(rows, total, size, current, (total + size - 1) / size);
    }

    @Transactional
    public String create(Payload payload) {
        Payload value = validate(payload);
        String id = ragIds.nextId();
        String user = UserContext.requireUser().getUsername();
        mappings.insertGlobal(id, toRuleValues(value), user);
        audit.put(id, null, value);
        return id;
    }

    @Transactional
    public void update(String id, Payload payload) {
        Payload value = validate(payload);
        String user = UserContext.requireUser().getUsername();
        MappingRow before = lockGlobal(id);
        requireAffectedRow(mappings.updateGlobal(id, toRuleValues(value), user));
        putChange(id, before, value);
    }

    @Transactional
    public void delete(String id) {
        String user = UserContext.requireUser().getUsername();
        MappingRow before = lockGlobal(id);
        requireAffectedRow(mappings.softDeleteGlobal(id, user));
        putChange(id, before, null);
    }

    private MappingRow lockGlobal(String id) {
        MappingRow before = mappings.selectGlobalForUpdate(id);
        if (before == null) {
            throw new ClientException("映射规则不存在");
        }
        return before;
    }

    private void requireAffectedRow(int affectedRows) {
        if (affectedRows != 1) {
            throw new ClientException("映射规则不存在");
        }
    }

    private RuleValues toRuleValues(Payload value) {
        return new RuleValues(value.sourceTerm(), value.targetTerm(), value.matchType(), value.priority(),
                value.enabled() ? 1 : 0, value.remark());
    }

    private void putChange(String id, MappingRow before, Payload after) {
        // Keep the previous audit JSON shape for comparisons with historical entries.
        var row = new LinkedHashMap<String, Object>();
        row.put("id", before.id());
        row.put("domain", before.domain());
        row.put("source_term", before.sourceTerm());
        row.put("target_term", before.targetTerm());
        row.put("match_type", before.matchType());
        row.put("priority", before.priority());
        row.put("enabled", before.enabled());
        row.put("remark", before.remark());
        row.put("create_by", before.createBy());
        row.put("update_by", before.updateBy());
        row.put("create_time", Timestamp.valueOf(before.createTime()));
        row.put("update_time", Timestamp.valueOf(before.updateTime()));
        row.put("deleted", before.deleted());
        audit.put(id, List.of(row), after);
    }

    private Payload validate(Payload payload) {
        if (payload == null) throw new ClientException("映射规则不能为空");
        String source = text(payload.sourceTerm(), 128, true);
        String target = text(payload.targetTerm(), 128, true);
        String remark = text(payload.remark(), 255, false);
        if (payload.matchType() == null || payload.matchType() != 1) throw new ClientException("仅支持字面子串匹配");
        if (payload.priority() == null || payload.priority() < 0 || payload.priority() > 100000) throw new ClientException("优先级须在 0 到 100000 之间");
        if (payload.enabled() == null) throw new ClientException("请选择启用状态");
        return new Payload(source, target, 1, payload.priority(), payload.enabled(), remark);
    }

    private String text(String value, int limit, boolean required) {
        String result = value == null ? "" : value.strip();
        if ((required && result.isEmpty()) || result.codePointCount(0, result.length()) > limit)
            throw new ClientException("映射词或备注长度无效");
        return result.isEmpty() ? null : result;
    }

    public record Payload(String sourceTerm, String targetTerm, Integer matchType, Integer priority, Boolean enabled, String remark) { }
    public record Mapping(String id, String sourceTerm, String targetTerm, int matchType, int priority,
                          boolean enabled, String remark, LocalDateTime createTime, LocalDateTime updateTime) { }
    public record Page(List<Mapping> records, long total, int size, int current, long pages) { }
}
