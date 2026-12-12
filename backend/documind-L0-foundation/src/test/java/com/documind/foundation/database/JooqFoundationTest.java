package com.documind.foundation.database;

import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class JooqFoundationTest {

    @Test
    void pageResultComputesPagesAndMapsRecords() {
        PageResult<Integer> page = PageResult.of(List.of(1, 2, 3), 11L, 2L, 3L);
        assertEquals(11L, page.getTotal());
        assertEquals(3L, page.getSize());
        assertEquals(2L, page.getCurrent());
        assertEquals(4L, page.getPages());

        PageResult<String> mapped = page.map(String::valueOf);
        assertEquals(List.of("1", "2", "3"), mapped.getRecords());
        assertEquals(4L, mapped.getPages());

        PageResult<String> empty = PageResult.empty(0L, 0L);
        assertEquals(1L, empty.getCurrent());
        assertEquals(1L, empty.getSize());
        assertEquals(0L, empty.getPages());
        assertTrue(empty.getRecords().isEmpty());
    }

    @Test
    void idGeneratorProducesUniqueIds() {
        long id1 = IdGenerator.nextId();
        long id2 = IdGenerator.nextId();
        String str = IdGenerator.nextIdStr();
        assertTrue(id1 > 0);
        assertNotEquals(id1, id2);
        assertNotNull(str);
        assertFalse(str.isBlank());
    }

    @Test
    void jooqPgSupportRendersPostgresSql() {
        DSLContext dsl = DSL.using(SQLDialect.POSTGRES);

        assertNull(JooqPgSupport.jsonb(null));
        assertNull(JooqPgSupport.jsonbString(null));
        JSONB jsonb = JooqPgSupport.jsonb("{\"k\":1}");
        assertEquals("{\"k\":1}", JooqPgSupport.jsonbString(jsonb));

        Field<Object> embedding = DSL.field(DSL.name("embedding"), Object.class);
        Field<String> content = DSL.field(DSL.name("content"), String.class);
        Field<String> id = DSL.field(DSL.name("id"), String.class);

        String vectorSql = dsl.renderInlined(JooqPgSupport.vectorCast("[1,0]"));
        assertTrue(vectorSql.contains("CAST('[1,0]' AS vector)"));

        String distSql = dsl.renderInlined(JooqPgSupport.cosineDistance(embedding, "[1,0]"));
        assertTrue(distSql.contains("<=> CAST('[1,0]' AS vector)"));

        String bm25Sql = dsl.renderInlined(JooqPgSupport.bm25Condition(content, "hello"));
        assertTrue(bm25Sql.contains("@@@ 'hello'"));

        String scoreSql = dsl.renderInlined(JooqPgSupport.bm25Score(id));
        assertTrue(scoreSql.contains("paradedb.score("));
    }
}
