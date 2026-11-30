package com.documind.identity.controller.dto;

import lombok.Data;

/**
 * 更新用户请求参数
 *
 * <p>用于 {@code PUT /users/{id}} 接收请求体 JSON（管理员操作），支持<b>局部更新</b>：
 * 哪个字段传了非 {@code null} 就更新哪个字段，未传的字段保持不变。例如只改角色：
 * <pre>
 * { "role": "admin" }
 * </pre>
 *
 * <p>注意：由于是局部更新，前端若要「清空头像」需显式传空字符串
 * （{@code avatar: ""}），Service 层会去除空白后落库。
 */
@Data
public class UserUpdateDTO {

    /**
     * 新用户名（可选，传 null 表示不改）
     */
    private String username;

    /**
     * 新密码（可选，传 null 表示不改）
     */
    private String password;

    /**
     * 新角色（admin/user，可选，传 null 表示不改）
     */
    private String role;

    /**
     * 新头像地址（可选，传 null 表示不改）
     */
    private String avatar;
}
