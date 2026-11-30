package com.documind.identity.dao.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 用户实体（DO = Data Object）
 *
 * <p>对应数据库 {@code t_user} 表的 MyBatis-Plus 实体。Service 层通过它读取用户记录进行登录校验。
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
 * <p>新写入密码为带格式前缀的哈希；历史明文在成功登录后升级。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@TableName(value = "t_user", autoResultMap = true)
public class UserDO {

    /**
     * 使用雪花算法：全局唯一 + 趋势递增 + 查询索引性能高
     * 雪花算法生成的 ID 是一个 64 位 long 型整数，由 4 部分组成：
     *
     *  0 |  41位时间戳   |  10位机器ID  |  12位序列号
     * ──────────────────────────────────────────────
     *  1bit  41bit         10bit          12bit
     * 符号位  毫秒时间戳    机器标识        同一毫秒内的序列
     * 拆开看每一段：
     *
     * 1. 第 1 位：符号位（1 bit）
     * 固定为 0，保证 ID 是正数（long 类型第一位是符号位）。
     *
     * 2. 时间戳（41 bit）
     * 记录从某个起始时间到现在的毫秒数。41 位能表示约 69 年（2^41 毫秒 ≈ 69 年），配合一个自定义起始时间，够用很久。这保证了 ID 是「趋势递增」的——时间越晚，ID 越大。
     *
     * 3. 机器 ID（10 bit）
     * 标识是哪台机器/哪个服务实例生成的，防止不同机器生成相同的 ID。10 位最多支持 1024 台机器（2^10）。每台机器有唯一编号。
     *
     * 4. 序列号（12 bit）
     * 同一毫秒内，如果生成了多个 ID，用 12 位序列号区分。12 位最多 4096 个（2^12），即同一毫秒内一台机器最多生成 4096 个 ID。超过就等待下一毫秒。
     */
    @TableId(type = IdType.ASSIGN_ID)
    private String id;

    private String username;

    @lombok.ToString.Exclude
    private String password;

    /**
     * 用户头像 URL
     */
    private String avatar;

    private String avatarKey;

    @TableField(typeHandler = com.documind.foundation.database.JsonbTypeHandler.class)
    private String preferences;

    /**
     * 角色：admin / user
     */
    private String role;

    @TableField(fill = FieldFill.INSERT)
    private Date createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private Date updateTime;

    // 逻辑删除
    @TableLogic
    private Integer deleted;

}

