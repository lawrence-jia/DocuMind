package com.documind.rag.prompt;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 来源快照与实际送入 Prompt 的正文一一对应。
 * sourceType 为 vector / keyword / graph（旧快照可缺省）；graph 的 chunkId、distance 必须为空，
 * evidenceId 是独立证据标识而非可下载文件授权或业务块主键。
 */
public record RagCitation(int index, String kbId, String docId, String chunkId, String snippet, Double distance,
                          String docName, String fileType, String sourceType, String evidenceId,List<Map<String,Object>> sourceLocators,List<String> matchedChunkIds,List<String> contextChunkIds,
                          Long publishedParseVersion, Integer authorityTier, String versionLabel,
                          OffsetDateTime effectiveFrom, OffsetDateTime effectiveTo) {
    public RagCitation(int index, String kbId, String docId, String chunkId, String snippet, Double distance,
                       String docName, String fileType, String sourceType, String evidenceId,
                       List<Map<String, Object>> sourceLocators, List<String> matchedChunkIds,
                       List<String> contextChunkIds) {
        this(index, kbId, docId, chunkId, snippet, distance, docName, fileType, sourceType, evidenceId,
                sourceLocators, matchedChunkIds, contextChunkIds, null, null, null, null, null);
    }

    public RagCitation(int index,String kbId,String docId,String chunkId,String snippet,Double distance,String docName,String fileType,String sourceType,String evidenceId,List<Map<String,Object>> sourceLocators) {this(index,kbId,docId,chunkId,snippet,distance,docName,fileType,sourceType,evidenceId,sourceLocators,chunkId==null?List.of():List.of(chunkId),chunkId==null?List.of():List.of(chunkId));}
    public RagCitation(int index,String kbId,String docId,String chunkId,String snippet,Double distance,String docName,String fileType,String sourceType,String evidenceId) {
        this(index,kbId,docId,chunkId,snippet,distance,docName,fileType,sourceType,evidenceId,List.of());
    }
    /** 兼容旧向量来源构造；旧 JSON 缺少新增可选字段仍可反序列化。 */
    public RagCitation(int index, String kbId, String docId, String chunkId, String snippet, double distance,
                       String docName, String fileType) {
        this(index, kbId, docId, chunkId, snippet, distance, docName, fileType, "vector", chunkId);
    }
}
