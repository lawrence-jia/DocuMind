package com.documind.identity.controller.dto;

import lombok.Data;

/**
 * 修改密码请求参数
 *
 * <p>用于 {@code PUT /user/password} 接收请求体 JSON：
 * <pre>
 * { "currentPassword": "旧密码", "newPassword": "新密码" }
 * </pre>
 *
 * <p>旧密码用于身份复核（必须与数据库存储一致），新密码为要写入的目标密码。
 * 由 {@code @Data}（Lombok）自动生成 getter/setter/toString/equals/hashCode。
 * 字段级非空与长度校验由 Service 层 {@code UserServiceImpl#changePassword} 负责。
 */
@Data
public class ChangePasswordDTO {

    /**
     * 当前密码（用于校验是否为本人操作）
     */
    private String currentPassword;

    /**
     * 新密码
     */
    private String newPassword;
}
