package com.documind.identity.controller.dto;

import lombok.Data;

/**
 * 用户分页查询参数
 */
@Data
public class UserPageDTO {
    private long current = 1;
    private long size = 10;

    /**
     * 搜索关键字：模糊匹配用户名或角色，可选
     */
    private String keyword;
}
