package com.documind.rag.prompt;

/**
 * 来源快照与实际送入 Prompt 的正文一一对应。
 * sourceType 为 vector / keyword / graph（旧快照可缺省）；graph 的 chunkId、distance 必须为空，
 * evidenceId 是独立证据标识而非可下载文件授权或业务块主键。
 */
public record RagCitation(int index, String kbId, String docId, String chunkId, String snippet, Double distance,
                          String docName, String fileType, String sourceType, String evidenceId,java.util.List<java.util.Map<String,Object>> sourceLocators,java.util.List<String> matchedChunkIds,java.util.List<String> contextChunkIds) {
    public RagCitation(int index,String kbId,String docId,String chunkId,String snippet,Double distance,String docName,String fileType,String sourceType,String evidenceId,java.util.List<java.util.Map<String,Object>> sourceLocators) {this(index,kbId,docId,chunkId,snippet,distance,docName,fileType,sourceType,evidenceId,sourceLocators,chunkId==null?java.util.List.of():java.util.List.of(chunkId),chunkId==null?java.util.List.of():java.util.List.of(chunkId));}
    public RagCitation(int index,String kbId,String docId,String chunkId,String snippet,Double distance,String docName,String fileType,String sourceType,String evidenceId) {
        this(index,kbId,docId,chunkId,snippet,distance,docName,fileType,sourceType,evidenceId,java.util.List.of());
    }
    /** 兼容旧向量来源构造；旧 JSON 缺少新增可选字段仍可反序列化。 */
    public RagCitation(int index, String kbId, String docId, String chunkId, String snippet, double distance,
                       String docName, String fileType) {
        this(index, kbId, docId, chunkId, snippet, distance, docName, fileType, "vector", chunkId);
    }
}
