package com.documind.rag.dao.mapper;

import com.documind.jooq.tables.records.TQueryTermMappingRecord;
import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

import static com.documind.jooq.Tables.T_QUERY_TERM_MAPPING;

@Repository
@RequiredArgsConstructor
public class QueryTermMappingMapper {

    private static final short NOT_DELETED = (short) 0;
    private static final short DELETED = (short) 1;
    private static final short ENABLED = (short) 1;
    private static final short EXACT_MATCH = (short) 1;

    private final DSLContext dsl;

    public long countGlobal(String keyword) {
        Long count = dsl.selectCount()
                .from(T_QUERY_TERM_MAPPING)
                .where(globalSearchCondition(keyword))
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    public List<MappingRow> selectGlobalPage(String keyword, int limit, int offset) {
        return dsl.selectFrom(T_QUERY_TERM_MAPPING)
                .where(globalSearchCondition(keyword))
                .orderBy(
                        T_QUERY_TERM_MAPPING.PRIORITY.asc(),
                        DSL.charLength(T_QUERY_TERM_MAPPING.SOURCE_TERM).desc(),
                        T_QUERY_TERM_MAPPING.ID.asc())
                .limit(limit)
                .offset(offset)
                .fetch(this::toMappingRow);
    }

    public MappingRow selectGlobalForUpdate(String id) {
        return dsl.selectFrom(T_QUERY_TERM_MAPPING)
                .where(T_QUERY_TERM_MAPPING.ID.eq(id))
                .and(globalFilter())
                .forUpdate()
                .fetchOne(this::toMappingRow);
    }

    public int insertGlobal(String id, RuleValues value, String user) {
        return dsl.insertInto(T_QUERY_TERM_MAPPING)
                .set(T_QUERY_TERM_MAPPING.ID, id)
                .set(T_QUERY_TERM_MAPPING.DOMAIN, (String) null)
                .set(T_QUERY_TERM_MAPPING.SOURCE_TERM, value.sourceTerm())
                .set(T_QUERY_TERM_MAPPING.TARGET_TERM, value.targetTerm())
                .set(T_QUERY_TERM_MAPPING.MATCH_TYPE, (short) value.matchType())
                .set(T_QUERY_TERM_MAPPING.PRIORITY, value.priority())
                .set(T_QUERY_TERM_MAPPING.ENABLED, (short) value.enabled())
                .set(T_QUERY_TERM_MAPPING.REMARK, value.remark())
                .set(T_QUERY_TERM_MAPPING.CREATE_BY, user)
                .set(T_QUERY_TERM_MAPPING.UPDATE_BY, user)
                .set(T_QUERY_TERM_MAPPING.DELETED, NOT_DELETED)
                .execute();
    }

    public int updateGlobal(String id, RuleValues value, String user) {
        return dsl.update(T_QUERY_TERM_MAPPING)
                .set(T_QUERY_TERM_MAPPING.SOURCE_TERM, value.sourceTerm())
                .set(T_QUERY_TERM_MAPPING.TARGET_TERM, value.targetTerm())
                .set(T_QUERY_TERM_MAPPING.MATCH_TYPE, (short) value.matchType())
                .set(T_QUERY_TERM_MAPPING.PRIORITY, value.priority())
                .set(T_QUERY_TERM_MAPPING.ENABLED, (short) value.enabled())
                .set(T_QUERY_TERM_MAPPING.REMARK, value.remark())
                .set(T_QUERY_TERM_MAPPING.UPDATE_BY, user)
                .set(T_QUERY_TERM_MAPPING.UPDATE_TIME, LocalDateTime.now())
                .where(T_QUERY_TERM_MAPPING.ID.eq(id))
                .and(globalFilter())
                .execute();
    }

    public int softDeleteGlobal(String id, String user) {
        return dsl.update(T_QUERY_TERM_MAPPING)
                .set(T_QUERY_TERM_MAPPING.DELETED, DELETED)
                .set(T_QUERY_TERM_MAPPING.UPDATE_BY, user)
                .set(T_QUERY_TERM_MAPPING.UPDATE_TIME, LocalDateTime.now())
                .where(T_QUERY_TERM_MAPPING.ID.eq(id))
                .and(globalFilter())
                .execute();
    }

    public List<Rule> selectEnabledGlobalRules() {
        return dsl.select(T_QUERY_TERM_MAPPING.SOURCE_TERM, T_QUERY_TERM_MAPPING.TARGET_TERM)
                .from(T_QUERY_TERM_MAPPING)
                .where(globalFilter())
                .and(T_QUERY_TERM_MAPPING.ENABLED.eq(ENABLED))
                .and(T_QUERY_TERM_MAPPING.MATCH_TYPE.eq(EXACT_MATCH))
                .orderBy(
                        T_QUERY_TERM_MAPPING.PRIORITY.asc(),
                        DSL.charLength(T_QUERY_TERM_MAPPING.SOURCE_TERM).desc(),
                        T_QUERY_TERM_MAPPING.ID.asc())
                .limit(1000)
                .fetch(r -> new Rule(
                        r.get(T_QUERY_TERM_MAPPING.SOURCE_TERM),
                        r.get(T_QUERY_TERM_MAPPING.TARGET_TERM)));
    }

    public List<Rule> selectEnabledRulesForKb(String kbId) {
        return selectEnabledGlobalRules();
    }

    private Condition globalFilter() {
        return T_QUERY_TERM_MAPPING.DELETED.eq(NOT_DELETED)
                .and(T_QUERY_TERM_MAPPING.DOMAIN.isNull());
    }

    private Condition globalSearchCondition(String keyword) {
        String lower = keyword == null ? "" : keyword.toLowerCase();
        return globalFilter().and(
                DSL.position(DSL.lower(T_QUERY_TERM_MAPPING.SOURCE_TERM), lower).gt(0)
                        .or(DSL.position(DSL.lower(T_QUERY_TERM_MAPPING.TARGET_TERM), lower).gt(0)));
    }

    private MappingRow toMappingRow(TQueryTermMappingRecord r) {
        return new MappingRow(
                r.getId(),
                r.getDomain(),
                r.getSourceTerm(),
                r.getTargetTerm(),
                r.getMatchType() == null ? 0 : r.getMatchType().intValue(),
                r.getPriority() == null ? 0 : r.getPriority(),
                r.getEnabled() == null ? 0 : r.getEnabled().intValue(),
                r.getRemark(),
                r.getCreateBy(),
                r.getUpdateBy(),
                r.getCreateTime(),
                r.getUpdateTime(),
                r.getDeleted() == null ? 0 : r.getDeleted().intValue());
    }

    public record Rule(String source, String target) { }

    public record RuleValues(String sourceTerm, String targetTerm, int matchType, int priority, int enabled, String remark) { }

    public record MappingRow(String id, String domain, String sourceTerm, String targetTerm, int matchType, int priority,
                             int enabled, String remark, String createBy, String updateBy, LocalDateTime createTime,
                             LocalDateTime updateTime, int deleted) { }
}
