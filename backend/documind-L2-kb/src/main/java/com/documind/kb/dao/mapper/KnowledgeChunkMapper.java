package com.documind.kb.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.kb.dao.entity.KnowledgeChunkDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 知识库切片 Mapper
 */
@Mapper
public interface KnowledgeChunkMapper extends BaseMapper<KnowledgeChunkDO> {
    List<VectorHit> searchVectors(@Param("collectionName") String collectionName,
                                  @Param("vector") String vector, @Param("limit") int limit);

    List<VectorHit> searchVectorsExact(@Param("collectionName") String collectionName,
                                       @Param("vector") String vector, @Param("limit") int limit);

    boolean hasAtLeastCollectionVectors(@Param("collectionName") String collectionName,
                                        @Param("threshold") int threshold);

    boolean hasStagedCollectionVectors(@Param("collectionName") String collectionName);

    boolean supportsHnswIterativeScan();

    String enableHnswIterativeScan();

    boolean hasBm25Index();

    String findKeywordEnabledKbId(@Param("collectionName") String collectionName);

    List<VectorHit> searchKeywordsBm25(
            @Param("kbId") String kbId,
            @Param("collectionName") String collectionName,
            @Param("question") String question,
            @Param("limit") int limit);

    List<VectorHit> searchKeywordByTermBm25(
            @Param("kbId") String kbId,
            @Param("collectionName") String collectionName,
            @Param("term") String term,
            @Param("excludedIds") List<String> excludedIds,
            @Param("limit") int limit);

    List<VectorHit> searchKeywords(@Param("collectionName") String collectionName,@Param("question") String question,@Param("limit") int limit);
    List<VectorHit> searchKeywordByTerm(
            @Param("collectionName") String collectionName,
            @Param("question") String question,
            @Param("term") String term,
            @Param("excludedIds") List<String> excludedIds,
            @Param("limit") int limit);
    long countEligibleKeywordChunks(@Param("collectionName") String collectionName);
    List<TermDocFreq> countKeywordTermDocs(@Param("collectionName") String collectionName, @Param("terms") List<String> terms);
    List<VectorHit> searchEntities(@Param("collectionName") String collectionName,
            @Param("names") List<String> names, @Param("limit") int limit);
    List<KnowledgeChunkDO> eligibleChunks(@Param("collectionName") String collectionName,@Param("ids") List<String> ids);

    record TermDocFreq(String term, long docCount) {}

    record VectorHit(String id, String docId, String kbId, String content, String docName,
                     String fileType, double distance,String sourceLocators) {
        public VectorHit(String id,String docId,String kbId,String content,String docName,String fileType,double distance){this(id,docId,kbId,content,docName,fileType,distance,"[]");}
    }
}
