package com.documind.identity.controller.dto;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.Data;

/**
 * 用户分页查询参数
 *
 * <p>用于 {@code GET /users} 接收 query string，例如：
 * <pre>
 * GET /users?current=1&size=10&keyword=zhang
 * </pre>
 *
 * <p>继承 MyBatis-Plus {@link Page}，因此 {@code current}（页码，从 1 起）与
 * {@code size}（每页条数）由 Spring 自动绑定到父类字段，无需重复声明；
 * 本类只补充业务查询条件 {@code keyword}。
 */
@Data
public class UserPageDTO extends Page {

    /**
     * 搜索关键字：模糊匹配用户名或角色，可选
     */
    private String keyword;
}
