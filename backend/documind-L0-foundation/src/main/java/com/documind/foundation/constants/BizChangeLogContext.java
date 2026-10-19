package com.documind.foundation.constants;

/**
 * 业务变更日志——SpEL 表达式上下文常量
 *
 * <p>bizlog-sdk 通过 SpEL 表达式从方法的运行时上下文取值，本类集中定义这些表达式的模板：
 * <ul>
 *   <li>{@link #BIZ_ID_EXPRESSION}：业务对象 ID 的取值表达式；业务代码把 ID 放入
 *       {@code bizChangeBizId} 变量后即可在注解中引用。</li>
 *   <li>{@link #SNAPSHOT_EXPRESSION}：变更前后快照，用于对比差异。</li>
 *   <li>{@link #RECORD_CONDITION}：是否记录日志的条件；配合 {@code bizChangeSkip} 变量
 *       可实现「跳过某次变更记录」。</li>
 * </ul>
 *
 * <p>用法示例：在 {@code @LogRecord(bizType=..., subType=..., success=...) } 注解中
 * 直接拼接这些常量作为表达式。
 */
public class BizChangeLogContext {

    /**
     * 业务 ID 变量名（业务代码放入 {@code BizChangeLogContext} 供 SpEL 引用）
     */
    private static final String BIZ_ID_VARIABLE = "bizChangeBizId";

    /**
     * 变更快照变量名
     */
    private static final String SNAPSHOT_VARIABLE = "bizChangeSnapshot";

    /**
     * 跳过标记变量名（非空即跳过本次记录）
     */
    private static final String SKIP_VARIABLE = "bizChangeSkip";

    /**
     * 业务对象名称变量名
     */
    private static final String NAME_VARIABLE = "bizChangeName";

    /**
     * 业务 ID 取值表达式：ID 非空取其值，否则兜底为 UNKNOWN
     */
    public static final String BIZ_ID_EXPRESSION = "{{#" + BIZ_ID_VARIABLE + " != null ? #" + BIZ_ID_VARIABLE + " : 'UNKNOWN'}}";

    /**
     * 快照取值表达式
     */
    public static final String SNAPSHOT_EXPRESSION = "{{#" + SNAPSHOT_VARIABLE + "}}";

    /**
     * 记录条件表达式：未设置跳过标记（或标记为假）时记录
     */
    public static final String RECORD_CONDITION = "{{#" + SKIP_VARIABLE + " == null || !" + "#" + SKIP_VARIABLE + "}}";

}
