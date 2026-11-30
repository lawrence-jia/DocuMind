package com.documind.identity.controller.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 用户视图对象
 *
 * <p>用于 {@code GET /users} 分页列表的响应数据。由 {@code UserServiceImpl#toVO}
 * 从 {@link com.documind.identity.dao.entity.UserDO} 转换而来，过滤掉 {@code password}、
 * {@code deleted} 等内部字段，避免敏感信息外泄。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserVO {

    /**
     * 用户 ID
     */
    private String id;

    /**
     * 用户名
     */
    private String username;

    /**
     * 角色（admin/user）
     */
    private String role;

    /**
     * 用户头像 URL
     */
    private String avatar;

    /**
     * 创建时间
     */
    private Date createTime;

    /**
     * 更新时间
     */
    private Date updateTime;
}
