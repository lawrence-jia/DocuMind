package com.documind.foundation.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.documind.foundation.database.MyMetaObjectHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis-Plus 配置类
 *
 * <p>集中配置 MyBatis-Plus 的扩展能力，目前包含两类：
 * <ol>
 *   <li><b>分页插件</b>：为数据库分页查询提供支持。</li>
 *   <li><b>公共字段自动填充</b>：插入 / 更新时自动维护 createTime、updateTime、deleted 等字段。</li>
 * </ol>
 *
 * <p>关键注解 {@link Configuration @Configuration}：标注本类为 Spring 配置类，
 * 其中声明的 {@code @Bean} 方法会被 Spring 容器加载并管理。
 * 这两个拦截器不是SpringMVC 拦截器，而是 Mybatis 拦截器
 */
@Configuration
public class DataBaseConfig{

    /**
     * 注册 MyBatis-Plus 分页插件拦截器
     *
     * <p>分页插件通过 MyBatis 拦截器机制，在执行 SQL 前自动拼接分页语句。
     * 这里显式指定数据库类型为 PostgreSQL，MyBatis-Plus 会据此生成对应的分页 SQL。
     *
     * @return 配置好分页能力的 MyBatis-Plus 拦截器
     */
    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor(){
        MybatisPlusInterceptor mybatisPlusInterceptor = new MybatisPlusInterceptor();
        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.POSTGRE_SQL);
        pagination.setMaxLimit(200L);
        mybatisPlusInterceptor.addInnerInterceptor(pagination);
        return mybatisPlusInterceptor;
    }

    /**
     * 注册公共字段自动填充处理器
     *
     * <p>把 {@link MyMetaObjectHandler} 注册为 Bean，使插入 / 更新时能自动填充
     * createTime、updateTime、deleted 等公共字段（具体逻辑见该类实现）。
     *
     * @return 公共字段自动填充处理器
     */
    @Bean
    public MetaObjectHandler myMetaObjectHandler(){
        return new MyMetaObjectHandler();
    }


}
