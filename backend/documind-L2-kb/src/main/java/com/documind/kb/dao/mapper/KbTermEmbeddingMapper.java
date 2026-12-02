package com.documind.kb.dao.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface KbTermEmbeddingMapper {

    List<String> findExistingTerms(@Param("kbId") String kbId, @Param("terms") List<String> terms);

    int incrementDocFreq(@Param("kbId") String kbId, @Param("terms") List<String> terms);

    int upsertTerm(
            @Param("kbId") String kbId,
            @Param("collectionName") String collectionName,
            @Param("term") String term,
            @Param("docFreq") int docFreq,
            @Param("vector") String vector);

    int deleteByKbId(@Param("kbId") String kbId);

    List<SimilarTerm> searchSimilarTerms(
            @Param("collectionName") String collectionName,
            @Param("vector") String vector,
            @Param("maxDistance") double maxDistance,
            @Param("excludeTerm") String excludeTerm,
            @Param("limit") int limit);

    record SimilarTerm(String term, double similarity, int docFreq) {}
}
