package com.documind.foundation.constants;

/**
 * 业务变更日志——操作类型常量
 *
 * <p>与 {@link BizChangeBizType} 配合使用，标识对业务对象执行的具体操作。
 * 采用动词式命名，便于日志检索与前端文案映射。
 */
public final class BizChangeOperationType {

    /**
     * 新增
     */
    public static final String CREATE = "CREATE";

    /**
     * 更新
     */
    public static final String UPDATE = "UPDATE";

    /**
     * 删除
     */
    public static final String DELETE = "DELETE";

    /**
     * 启用
     */
    public static final String ENABLE = "ENABLE";

    /**
     * 停用
     */
    public static final String DISABLE = "DISABLE";

    /**
     * 执行（如运行摄取任务）
     */
    public static final String RUN = "RUN";
    public static final String TOGGLE = "TOGGLE";
    public static final String PASSWORD = "PASSWORD";
    public static final String PROCESS = "PROCESS";

    private BizChangeOperationType() {
    }
}
