package com.documind.foundation.database;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import org.apache.ibatis.reflection.MetaObject;

import java.util.Date;

/**
 * MyBatis-Plus 公共字段自动填充处理器
 *
 * <p>作用：执行数据库「插入 / 更新」操作时，自动为实体的公共字段（如 {@code createTime}、
 * {@code updateTime}、{@code deleted}）填充值，业务代码就无需在每次新增 / 修改时手动 set 这些字段。
 *
 * <p>它与实体上的 {@code @TableField(fill = FieldFill.xxx)} 注解配合使用：
 * <ul>
 *   <li>{@link #insertFill} 对应 {@code FieldFill.INSERT}（插入时填充）。</li>
 *   <li>{@link #updateFill} 对应 {@code FieldFill.INSERT_UPDATE}（插入或更新时填充）。</li>
 * </ul>
 *
 * <p>配置入口：{@link com.documind.foundation.config.DataBaseConfig} 中把本类注册为 {@link MetaObjectHandler} Bean。
 */
public class MyMetaObjectHandler implements MetaObjectHandler {

    /**
     * 插入记录时的自动填充
     *
     * <p>新增一条数据时自动写入：
     * <ul>
     *   <li>{@code createTime}：当前时间 {@code Date::new}，记录「这条数据是什么时候创建的」。</li>
     *   <li>{@code updateTime}：当前时间，创建时与创建时间一致。</li>
     *   <li>{@code deleted}：逻辑删除标记，默认填 0（未删除）。</li>
     * </ul>
     *
     * @param metaObject MyBatis 提供的实体元数据对象，封装了待操作实体的字段信息
     */
    @Override
    public void insertFill(MetaObject metaObject){
        // strictInsertFill：仅当字段当前值为「空」时才填充，避免覆盖业务手动设置的值
        strictInsertFill(metaObject, "createTime", Date::new, Date.class);
        strictInsertFill(metaObject, "updateTime", Date::new, Date.class);
        strictInsertFill(metaObject, "deleted", () -> 0, Integer.class);
    }

    /**
     * 更新记录时的自动填充
     *
     * <p>更新一条数据时，自动把 {@code updateTime} 刷新为当前时间，方便排查「最近一次改动时间」。
     *
     * @param metaObject MyBatis 提供的实体元数据对象
     */
    @Override
    public void updateFill(MetaObject metaObject){
        // setFieldValByName：按字段名赋值（更新时直接覆盖，无需判断是否为空）
        this.setFieldValByName("updateTime", new Date(), metaObject);
    }
}
