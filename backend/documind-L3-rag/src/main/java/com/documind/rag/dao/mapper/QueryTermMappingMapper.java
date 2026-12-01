package com.documind.rag.dao.mapper;

import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface QueryTermMappingMapper {
    long countGlobal(@Param("keyword") String keyword);

    List<MappingRow> selectGlobalPage(@Param("keyword") String keyword,
                                      @Param("limit") int limit,
                                      @Param("offset") int offset);

    MappingRow selectGlobalForUpdate(@Param("id") String id);

    int insertGlobal(@Param("id") String id, @Param("value") RuleValues value, @Param("user") String user);

    int updateGlobal(@Param("id") String id, @Param("value") RuleValues value, @Param("user") String user);

    int softDeleteGlobal(@Param("id") String id, @Param("user") String user);

    List<Rule> selectEnabledGlobalRules();

    List<Rule> selectEnabledRulesForKb(@Param("kbId") String kbId);

    record Rule(String source, String target) { }

    record RuleValues(String sourceTerm, String targetTerm, int matchType, int priority, int enabled, String remark) { }

    record MappingRow(String id, String domain, String sourceTerm, String targetTerm, int matchType, int priority,
                      int enabled, String remark, String createBy, String updateBy, LocalDateTime createTime,
                      LocalDateTime updateTime, int deleted) { }
}
