package com.documind.kb.dao.mapper;

import com.documind.kb.service.RetrievalPatchService.EmbeddingInput;
import com.documind.kb.service.RetrievalPatchService.Position;

import org.apache.ibatis.annotations.Param;

import java.time.OffsetDateTime;
import java.util.List;

public interface RetrievalPatchMapper {
    record Original(
            String id,
            String docId,
            long version,
            String content,
            String stamp,
            Integer startOffset,
            Integer endOffset,
            int chunkIndex) {}

    record Patch(
            String id,
            String kbId,
            String kind,
            String identityKey,
            String sampleRef,
            String searchText,
            String topic,
            String sectionTitle,
            String status) {}

    record Row(
            String patchId,
            String kind,
            String chunkId,
            String docId,
            String kbId,
            String docName,
            String fileType,
            String excerpt,
            Integer startOffset,
            int fromCp,
            int toCp,
            long version,
            String locators,
            double score,
            Integer authorityTier,
            String versionLabel,
            OffsetDateTime effectiveFrom,
            OffsetDateTime effectiveTo) {}

    List<Position> positions(@Param("kb") String kb, @Param("ids") List<String> ids);

    Original original(@Param("kb") String kb, @Param("id") String id);

    int insert(Patch patch);

    String findId(@Param("kb") String kb, @Param("key") String key);

    void insertSource(
            @Param("patch") String patch,
            @Param("ordinal") int ordinal,
            @Param("source") Original source,
            @Param("start") int start,
            @Param("end") int end);

    String lockBase(String kb);

    Patch lockPatch(@Param("kb") String kb, @Param("id") String id);

    boolean pageDirty(String id);

    boolean current(String id);

    int countActiveMemoryForSource(String id);

    void setStatus(@Param("id") String id, @Param("status") String status);

    String lockPage(
            @Param("kb") String kb, @Param("topic") String topic, @Param("newId") String newId);

    void retireSection(Patch patch);

    void rebuildPage(
            @Param("kb") String kb, @Param("topic") String topic, @Param("page") String page);

    void linkRevision(String page);

    void clearSources(String page);

    void writeSources(String page);

    void saveRevision(String page);

    EmbeddingInput embeddingInput(@Param("kb") String kb, @Param("id") String id);

    int saveVector(
            @Param("kb") String kb,
            @Param("id") String id,
            @Param("model") String model,
            @Param("vector") String vector);

    List<String> validIds(
            @Param("kb") String kb, @Param("ids") List<String> ids, @Param("draft") String draft,
            @Param("asOf") OffsetDateTime asOf);

    List<Row> searchIntervals(
            @Param("kb") String kb,
            @Param("model") String model,
            @Param("vector") String vector,
            @Param("maxDistance") double maxDistance,
            @Param("draft") String draft,
            @Param("limit") int limit,
            @Param("asOf") OffsetDateTime asOf);

    List<Row> search(
            @Param("kb") String kb,
            @Param("query") String query,
            @Param("kinds") List<String> kinds,
            @Param("draft") String draft,
            @Param("limit") int limit,
            @Param("asOf") OffsetDateTime asOf);
}
