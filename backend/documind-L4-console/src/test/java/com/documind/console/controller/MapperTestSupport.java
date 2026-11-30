package com.documind.console.controller;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusProperties;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;

import javax.sql.DataSource;

final class MapperTestSupport {
    private MapperTestSupport() { }

    static <T> T mapper(DataSource dataSource, Class<T> type) throws Exception {
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setMapperLocations(new MybatisPlusProperties().resolveMapperLocations());
        return new SqlSessionTemplate(factory.getObject()).getMapper(type);
    }
}
