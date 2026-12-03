package com.documind.kb.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.kb.dao.entity.KnowledgeChunkDO;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 知识库切片 Mapper
 */
@Mapper
public interface KnowledgeChunkMapper extends BaseMapper<KnowledgeChunkDO> {
    default List<VectorHit> searchVectors(String collectionName, String vector, int limit) {
        return searchVectors(collectionName, vector, limit, OffsetDateTime.now(ZoneOffset.UTC));
    }

    List<VectorHit> searchVectors(@Param("collectionName") String collectionName,
                                  @Param("vector") String vector, @Param("limit") int limit,
            @Param("asOf") OffsetDateTime asOf);

    List<VectorHit> searchVectorsExactInWindow(
            @Param("collectionName") String collectionName, @Param("vector") String vector,
            @Param("limit") int limit, @Param("asOf") OffsetDateTime asOf);

    default List<VectorHit> searchVectorsExact(String collectionName, String vector, int limit) {
        return searchVectorsExact(collectionName, vector, limit, OffsetDateTime.now(ZoneOffset.UTC));
    }

    List<VectorHit> searchVectorsExact(@Param("collectionName") String collectionName,
                                       @Param("vector") String vector, @Param("limit") int limit,
            @Param("asOf") OffsetDateTime asOf);

    default boolean hasAtLeastCollectionVectors(String collectionName, int threshold) {
        return hasAtLeastCollectionVectors(collectionName, threshold, OffsetDateTime.now(ZoneOffset.UTC));
    }

    boolean hasAtLeastCollectionVectors(@Param("collectionName") String collectionName,
                                        @Param("threshold") int threshold,
                                        @Param("asOf") OffsetDateTime asOf);

    boolean hasStagedCollectionVectors(@Param("collectionName") String collectionName);

    boolean supportsHnswIterativeScan();

    Integer hnswSearchBudget();

    String enableHnswIterativeScan();

    boolean hasBm25Index();

    String findKeywordEnabledKbId(@Param("collectionName") String collectionName);

    default List<VectorHit> searchKeywordsBm25(String kbId, String collectionName, String question, int limit) {
        return searchKeywordsBm25(kbId, collectionName, question, limit, Math.min(1000, Math.max(limit * 2, 60)),
                OffsetDateTime.now(ZoneOffset.UTC)).stream().filter(row -> row.getHit() != null).map(Bm25Row::getHit).toList();
    }

    List<Bm25Row> searchKeywordsBm25(
            @Param("kbId") String kbId,
            @Param("collectionName") String collectionName,
            @Param("question") String question,
            @Param("limit") int limit,
            @Param("candidateLimit") int candidateLimit, @Param("asOf") OffsetDateTime asOf);

    default List<VectorHit> searchKeywordByTermBm25(String kbId, String collectionName, String term, List<String> excludedIds, int limit) {
        return searchKeywordByTermBm25(kbId, collectionName, term, excludedIds, limit, Math.min(400, Math.max(limit * 4, 40)),
                OffsetDateTime.now(ZoneOffset.UTC)).stream().filter(row -> row.getHit() != null).map(Bm25Row::getHit).toList();
    }

    List<Bm25Row> searchKeywordByTermBm25(
            @Param("kbId") String kbId,
            @Param("collectionName") String collectionName,
            @Param("term") String term,
            @Param("excludedIds") List<String> excludedIds,
            @Param("limit") int limit,
            @Param("candidateLimit") int candidateLimit, @Param("asOf") OffsetDateTime asOf);

    default List<VectorHit> searchKeywords(String collectionName, String question, int limit) {
        return searchKeywords(collectionName, question, limit, OffsetDateTime.now(ZoneOffset.UTC));
    }

    List<VectorHit> searchKeywords(@Param("collectionName") String collectionName,@Param("question") String question,@Param("limit") int limit,
            @Param("asOf") OffsetDateTime asOf);
    default List<VectorHit> searchKeywordByTerm(String collectionName, String question, String term, List<String> excludedIds, int limit) {
        return searchKeywordByTerm(collectionName, question, term, excludedIds, limit, OffsetDateTime.now(ZoneOffset.UTC));
    }

    List<VectorHit> searchKeywordByTerm(
            @Param("collectionName") String collectionName,
            @Param("question") String question,
            @Param("term") String term,
            @Param("excludedIds") List<String> excludedIds,
            @Param("limit") int limit,
            @Param("asOf") OffsetDateTime asOf);
    long countEligibleKeywordChunks(@Param("collectionName") String collectionName);
    List<TermDocFreq> countKeywordTermDocs(@Param("collectionName") String collectionName, @Param("terms") List<String> terms);
    default List<VectorHit> searchEntities(String collectionName, List<String> names, int limit) {
        return searchEntities(collectionName, names, limit, OffsetDateTime.now(ZoneOffset.UTC));
    }

    List<VectorHit> searchEntities(@Param("collectionName") String collectionName,
            @Param("names") List<String> names, @Param("limit") int limit,
            @Param("asOf") OffsetDateTime asOf);
    default List<KnowledgeChunkDO> eligibleChunks(String collectionName, List<String> ids) {
        return eligibleChunks(collectionName, ids, OffsetDateTime.now(ZoneOffset.UTC));
    }

    List<KnowledgeChunkDO> eligibleChunks(@Param("collectionName") String collectionName,@Param("ids") List<String> ids,
            @Param("asOf") OffsetDateTime asOf);

    List<PublishedVersion> publishedVersions(@Param("collectionName") String collectionName,
            @Param("ids") List<String> ids, @Param("asOf") OffsetDateTime asOf);

    record PublishedVersion(String docId, Long version) {}

    record TermDocFreq(String term, long docCount) {}

    @Getter
    @Setter
    class Bm25Row {
        private String id;
        private VectorHit hit;
        private boolean windowFull;
    }

    record VectorHit(String id, String docId, String kbId, String content, String docName,
                     String fileType, double distance, String sourceLocators,
                     Integer authorityTier, String versionLabel, OffsetDateTime effectiveFrom,
                     OffsetDateTime effectiveTo, Long publishedParseVersion) {
        public VectorHit(String id, String docId, String kbId, String content, String docName,
                         String fileType, double distance, String sourceLocators) {
            this(id, docId, kbId, content, docName, fileType, distance, sourceLocators,
                    null, null, null, null, null);
        }
        public VectorHit(String id,String docId,String kbId,String content,String docName,String fileType,double distance){this(id,docId,kbId,content,docName,fileType,distance,"[]");}
    }
}
