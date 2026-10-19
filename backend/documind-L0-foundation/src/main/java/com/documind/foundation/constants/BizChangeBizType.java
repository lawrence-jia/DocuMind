package com.documind.foundation.constants;

/**
 * 业务变更日志——业务类型常量
 *
 * <p>配合 bizlog-sdk 记录操作日志时使用，标识「哪类业务对象」发生了变更，
 * 与 {@link BizChangeOperationType}（做了什么）一起构成一条完整的变更记录。
 * 取值建议与前端业务对象一一对应，便于按类型检索日志。
 */
public final class BizChangeBizType {

    /**
     * 知识库（knowledge base）
     */
    public static final String KNOWLEDGE_BASE = "KNOWLEDGE_BASE";

    /**
     * 知识文档
     */
    public static final String KNOWLEDGE_DOCUMENT = "KNOWLEDGE_DOCUMENT";

    /**
     * 知识切片（文档切分后的最小单元）
     */
    public static final String KNOWLEDGE_CHUNK = "KNOWLEDGE_CHUNK";

    /**
     * 摄取流水线（文档入库的加工流程）
     */
    public static final String INGESTION_PIPELINE = "INGESTION_PIPELINE";

    /**
     * 摄取任务（流水线中的一次执行任务）
     */
    public static final String INGESTION_TASK = "INGESTION_TASK";

    /**
     * 意图树（多轮对话意图识别）
     */
    public static final String INTENT_TREE = "INTENT_TREE";

    /**
     * 查询词映射
     */
    public static final String QUERY_TERM_MAPPING = "QUERY_TERM_MAPPING";

    /**
     * 示例问题（引导用户提问的推荐问题）
     */
    public static final String SAMPLE_QUESTION = "SAMPLE_QUESTION";

    /**
     * 系统用户
     */
    public static final String USER = "USER";

    private BizChangeBizType() {
    }
}
