package com.documind.identity.enums;

import lombok.Getter;

/**
 * 用户角色枚举
 *
 * <p>定义系统仅有的两种角色，业务代码统一通过枚举取值，避免魔法字符串散落各处。
 * 数据库 {@code t_user.role} 字段存储 {@link #code} 值。
 */
@Getter
public enum UserRole {

    /**
     * 管理员角色：可访问用户管理、知识库配置等管理端接口
     */
    ADMIN("admin"),

    /**
     * 普通用户角色：仅可访问个人中心与日常问答功能
     */
    USER("user");

    /**
     * 角色标识（与数据库存储值、sa-token {@code checkRole} 校验值一致）
     */
    private final String code;

    UserRole(String code) {
        this.code = code;
    }
}
