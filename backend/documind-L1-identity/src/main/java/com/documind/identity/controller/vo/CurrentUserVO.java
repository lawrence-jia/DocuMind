package com.documind.identity.controller.vo;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 当前登录用户视图对象
 *
 * <p>用于 {@code GET /user/me} 的响应数据，只暴露前端展示所需的安全字段
 * （不含密码等敏感信息）。数据来源为请求上下文中的 {@link com.documind.foundation.context.LoginUser}。
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class CurrentUserVO {

    /**
     * 用户 ID
     */
    private String userId;

    /**
     * 用户名
     */
    private String username;

    /**
     * 角色（admin/user），前端据此渲染权限菜单
     */
    private String role;

    /**
     * 用户头像 URL
     */
    private String avatar;

    private com.documind.identity.controller.dto.UserPreferences preferences;

    public CurrentUserVO(String userId,String username,String role,String avatar) {
        this(userId,username,role,avatar,com.documind.identity.controller.dto.UserPreferences.defaults());
    }
}
