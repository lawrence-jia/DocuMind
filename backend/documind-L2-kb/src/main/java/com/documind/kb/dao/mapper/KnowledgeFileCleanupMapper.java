package com.documind.kb.dao.mapper;

import org.apache.ibatis.annotations.Param;

import java.util.Date;
import java.util.List;

public interface KnowledgeFileCleanupMapper {
    void insertStaged(@Param("id") String id, @Param("docId") String docId, @Param("url") String url,
                      @Param("execId") String execId, @Param("deadline") Date deadline);

    void upsertPending(@Param("id") String id, @Param("docId") String docId, @Param("url") String url,
                       @Param("clearExecution") boolean clearExecution);

    String lockCandidate(@Param("docId") String docId, @Param("execId") String execId, @Param("url") String url);

    void deleteCandidate(@Param("url") String url);

    List<String> selectDue(@Param("docId") String docId, @Param("limit") int limit);

    Claim selectClaim(@Param("id") String id);

    boolean isReferenced(@Param("url") String url);

    void deferReferenced(@Param("id") String id, @Param("next") Date next);

    void markDeleting(@Param("id") String id, @Param("attempt") int attempt, @Param("next") Date next);

    void finish(@Param("id") String id, @Param("attempt") int attempt, @Param("state") String state,
                @Param("next") Date next, @Param("error") String error);

    record Claim(String id, String url, String execId, int attempt) { }
}
