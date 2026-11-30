package com.documind.identity.controller.dto;

import lombok.Data;

/**
 * 登录请求参数
 *
 * <p>用于 {@code POST /auth/login} 接收 HTTP 请求体 JSON：
 * <pre>
 * { "username": "admin", "password": "123456" }
 * </pre>
 *
 * <p>由 {@code @Data}（Lombok）自动生成 getter/setter/toString/equals/hashCode。
 * 当前未声明字段级校验注解（如 {@code @NotBlank}），调用方负责非空校验。
 */
@Data
public class LoginDTO {

    /**
     * 用户名
     */
    private String username;

    /**
     * 密码
     */
    private String password;
}

