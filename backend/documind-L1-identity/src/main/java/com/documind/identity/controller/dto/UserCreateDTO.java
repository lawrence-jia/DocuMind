package com.documind.identity.controller.dto;

import lombok.Data;

/**
 * 创建用户请求参数
 *
 * <p>用于 {@code POST /users} 接收请求体 JSON（管理员操作）：
 * <pre>
 * { "username": "zhangsan", "password": "xxx", "role": "user", "avatar": "https://..." }
 * </pre>
 *
 * <p>字段校验与默认值处理：
 * <ul>
 *   <li>{@code username} / {@code password}：必填，由 Service 层校验非空。</li>
 *   <li>{@code role}：可选，为空时默认 {@code user}；只接受 {@code admin} / {@code user}。</li>
 *   <li>{@code avatar}：可选，为空时回退默认头像。</li>
 * </ul>
 */
@Data
public class UserCreateDTO {

    /**
     * 用户名（必填，全局唯一）
     */
    private String username;

    /**
     * 登录密码（必填）
     */
    private String password;

    /**
     * 角色（admin/user，可选，默认 user）
     */
    private String role;

    /**
     * 头像地址（可选）
     */
    private String avatar;
}
