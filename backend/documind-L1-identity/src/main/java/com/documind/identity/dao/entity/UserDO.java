package com.documind.identity.dao.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 用户实体（DO = Data Object），对应数据库 {@code t_user} 表。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserDO {

    private String id;

    private String username;

    @lombok.ToString.Exclude
    private String password;

    /**
     * 用户头像 URL
     */
    private String avatar;

    private String avatarKey;

    private String preferences;

    /**
     * 角色：admin / user
     */
    private String role;

    private Date createTime;

    private Date updateTime;

    private Integer deleted;
}
