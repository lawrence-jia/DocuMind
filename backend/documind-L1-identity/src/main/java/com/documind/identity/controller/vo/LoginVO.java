package com.documind.identity.controller.vo;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 登录响应数据
 *
 * <p>登录成功时返回给前端的用户信息与令牌。
 *
 * <p>关键注解：
 * <ul>
 *   <li>{@code @Data}（Lombok）：自动生成 getter/setter/toString/equals/hashCode。</li>
 *   <li>{@code @NoArgsConstructor}：生成无参构造，便于反序列化。</li>
 *   <li>{@code @AllArgsConstructor}：生成全字段构造，便于在 Service 层用 {@code new LoginVO(...)} 一次性赋值。</li>
 * </ul>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class LoginVO {

    /**
     * 用户 ID（与 sa-token 登录态 loginId 保持一致）
     */
    private String userId;

    /**
     * 用户角色标识，用于前端权限判断与菜单渲染
     */
    private String role;

    /**
     * sa-token 颁发的访问令牌，前端后续请求放在 {@code Authorization} 头中
     */
    private String token;

    /**
     * 用户头像 URL
     */
    private String avatar;
    private com.documind.identity.controller.dto.UserPreferences preferences;
    public LoginVO(String userId,String role,String token,String avatar) {
        this(userId,role,token,avatar,com.documind.identity.controller.dto.UserPreferences.defaults());
    }
}

