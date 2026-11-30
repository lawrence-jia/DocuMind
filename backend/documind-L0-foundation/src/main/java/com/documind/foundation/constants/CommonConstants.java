package com.documind.foundation.constants;

/**
 * 通用业务常量
 *
 * <p>集中存放跨模块共享的全局常量，避免各处硬编码魔法值。
 */
public final class CommonConstants {

    /**
     * 成功业务码，与前端约定：响应 {@code code} 等于该值时表示请求成功
     */
    public static final String SUCCESS_CODE = "0";

    /**
     * 默认用户头像 URL：用户未设置头像时兜底使用
     */
    public static final String DEFAULT_AVATAR_URL = "https://avatars.githubusercontent.com/u/583231?v=4";

    /**
     * 内置默认管理员用户名：不可被注册 / 修改 / 删除
     */
    public static final String DEFAULT_ADMIN_USERNAME = "admin";
}
