package com.documind.auth.dao.entity;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 用户实体（DO = Data Object）
 *
 * <p>对应数据库 {@code user} 表的 JPA 实体。Service 层通过它读取用户记录进行登录校验。
 *
 * <p>命名约定：{@code XxxDO} 表示「与表一一对应的数据对象」，区别于
 * Controller 入参（{@code DTO}）和出参（{@code VO}）。
 *
 * <p>关键注解：
 * <ul>
 *   <li>{@code @Data}（Lombok）：生成 getter/setter/toString/equals/hashCode。</li>
 *   <li>{@code @NoArgsConstructor}：JPA 实体要求无参构造。</li>
 *   <li>{@code @AllArgsConstructor}：便于测试或手工构造对象。</li>
 * </ul>
 *
 * <p>注意：当前类为空骨架，待补齐与业务相关的字段（如 id、username、password、role、avatar 等）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class UserDO {

}

