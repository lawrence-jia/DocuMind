package com.documind.console.controller;
import com.mzt.logapi.starter.annotation.LogRecord;
import com.documind.foundation.constants.BizChangeLogContext;


import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.util.IdUtil;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.documind.foundation.exceptions.ClientException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

@RestController
@RequestMapping("/mappings")
@RequiredArgsConstructor
public class QueryTermMappingController {
    @org.springframework.beans.factory.annotation.Autowired
    private BizChangeLogContext audit = new BizChangeLogContext(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
    private final JdbcTemplate jdbc;

    @GetMapping
    public Result<Page> page(@RequestParam(defaultValue = "1") int current,
                             @RequestParam(defaultValue = "10") int size,
                             @RequestParam(required = false) String keyword) {
        StpUtil.checkRole("admin");
        if (current < 1 || size < 1 || size > 100 || (long) (current - 1) * size > Integer.MAX_VALUE)
            throw new ClientException("分页参数无效");
        String search = keyword == null ? "" : keyword.strip();
        if (search.codePointCount(0, search.length()) > 128) throw new ClientException("搜索词过长");
        String filter = " WHERE deleted=0 AND domain IS NULL AND (position(lower(?) in lower(source_term)) > 0 OR position(lower(?) in lower(target_term)) > 0)";
        long total = jdbc.queryForObject("SELECT count(*) FROM t_query_term_mapping" + filter, Long.class, search, search);
        List<Mapping> rows = jdbc.query("SELECT id, source_term, target_term, match_type, priority, enabled, remark, create_time, update_time FROM t_query_term_mapping" + filter + " ORDER BY priority, char_length(source_term) DESC, id LIMIT ? OFFSET ?",
                this::map, search, search, size, (current - 1) * size);
        return Results.success(new Page(rows, total, size, current, (total + size - 1) / size));
    }

    @PostMapping
    @LogRecord(type="QUERY_TERM_MAPPING", subType="CREATE", bizNo="{{#bizChangeBizId}}", success="CREATE QUERY_TERM_MAPPING", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public Result<String> create(@RequestBody Payload payload) {
        StpUtil.checkRole("admin");
        Payload value = validate(payload);
        String id = IdUtil.getSnowflakeNextIdStr();
        String user = UserContext.requireUser().getUsername();
        jdbc.update("INSERT INTO t_query_term_mapping(id,domain,source_term,target_term,match_type,priority,enabled,remark,create_by,update_by,deleted) VALUES (?,NULL,?,?,?,?,?,?,?,?,0)",
                id, value.sourceTerm(), value.targetTerm(), value.matchType(), value.priority(), value.enabled() ? 1 : 0, value.remark(), user, user);
        audit.put(id, null, value);
        return Results.success(id);
    }

    @PutMapping("/{id}")
    @LogRecord(type="QUERY_TERM_MAPPING", subType="UPDATE", bizNo="{{#id}}", success="UPDATE QUERY_TERM_MAPPING", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public Result<Void> update(@PathVariable String id, @RequestBody Payload payload) {
        StpUtil.checkRole("admin");
        var before = jdbc.queryForList("SELECT * FROM t_query_term_mapping WHERE id=? AND deleted=0", id);
        Payload value = validate(payload);
        String user = UserContext.requireUser().getUsername();
        int updated = jdbc.update("UPDATE t_query_term_mapping SET source_term=?,target_term=?,match_type=?,priority=?,enabled=?,remark=?,update_by=?,update_time=CURRENT_TIMESTAMP WHERE id=? AND deleted=0 AND domain IS NULL",
                value.sourceTerm(), value.targetTerm(), value.matchType(), value.priority(), value.enabled() ? 1 : 0, value.remark(), user, id);
        if (updated != 1) throw new ClientException("映射规则不存在");
        audit.put(id, before, value);
        return Results.success();
    }

    @DeleteMapping("/{id}")
    @LogRecord(type="QUERY_TERM_MAPPING", subType="DELETE", bizNo="{{#id}}", success="DELETE QUERY_TERM_MAPPING", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public Result<Void> delete(@PathVariable String id) {
        StpUtil.checkRole("admin");
        var before = jdbc.queryForList("SELECT * FROM t_query_term_mapping WHERE id=? AND deleted=0", id);
        int updated = jdbc.update("UPDATE t_query_term_mapping SET deleted=1,update_by=?,update_time=CURRENT_TIMESTAMP WHERE id=? AND deleted=0 AND domain IS NULL",
                UserContext.requireUser().getUsername(), id);
        if (updated != 1) throw new ClientException("映射规则不存在");
        audit.put(id, before, null);
        return Results.success();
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

    private Mapping map(ResultSet rs, int row) throws SQLException {
        return new Mapping(rs.getString("id"), rs.getString("source_term"), rs.getString("target_term"),
                rs.getInt("match_type"), rs.getInt("priority"), rs.getInt("enabled") == 1, rs.getString("remark"),
                rs.getObject("create_time", LocalDateTime.class), rs.getObject("update_time", LocalDateTime.class));
    }

    public record Payload(String sourceTerm, String targetTerm, Integer matchType, Integer priority, Boolean enabled, String remark) { }
    public record Mapping(String id, String sourceTerm, String targetTerm, int matchType, int priority,
                          boolean enabled, String remark, LocalDateTime createTime, LocalDateTime updateTime) { }
    public record Page(List<Mapping> records, long total, int size, int current, long pages) { }
}
