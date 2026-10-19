package com.documind.foundation.context;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 登录用户上下文对象
 *
 * <p>封装当前请求的登录用户信息，由 {@code UserContextInterceptor} 在请求入口写入
 * {@link UserContext}（线程本地），业务层通过 {@code UserContext.getUserId()} 等方法读取，
 * 无需在业务代码里重复调用 sa-token API。
 *
 * <p>字段与数据库 {@code t_user} 表对应，其中 {@code avatar} 已做默认值兜底
 * （未设置头像时使用默认头像 URL，见 {@link com.documind.foundation.constants.CommonConstants#DEFAULT_AVATAR_URL}）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class LoginUser {

    /**
     * 用户 ID（雪花算法生成，与 sa-token loginId 一致）
     */
    private String userId;

    /**
     * 用户名
     */
    private String username;

    /**
     * 角色（如 admin/user）
     */
    private String role;

    /**
     * 用户头像
     */
    private String avatar;
}
