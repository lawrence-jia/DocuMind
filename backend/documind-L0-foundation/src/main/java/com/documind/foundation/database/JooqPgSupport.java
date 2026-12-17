package com.documind.foundation.database;

import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.Param;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Date;

/**
 * PostgreSQL / ParadeDB / pgvector 专用 jOOQ DSL 辅助工具。
 */
public final class JooqPgSupport {
    private JooqPgSupport() {}

    /** INSERT 时缺省字段交给数据库处理，显式 NULL 会跳过列的默认值。 */
    public static <T> Field<T> insertValueOrDefault(Field<T> field, T value) {
        return value == null ? DSL.defaultValue(field) : DSL.val(value, field);
    }

    public static JSONB jsonb(String raw) {
        return raw == null ? null : JSONB.valueOf(raw);
    }

    public static String jsonbString(JSONB value) {
        return value == null ? null : value.data();
    }

    public static Param<OffsetDateTime> timestamptz(OffsetDateTime value) {
        return DSL.val(value, SQLDataType.TIMESTAMPWITHTIMEZONE);
    }

    public static Field<Object> vectorCast(String vectorLiteral) {
        return DSL.field("CAST({0} AS vector)", Object.class, DSL.val(vectorLiteral));
    }

    public static Field<Double> cosineDistance(Field<?> embeddingField, String vectorLiteral) {
        return DSL.field("({0} <=> CAST({1} AS vector))", Double.class, embeddingField, DSL.val(vectorLiteral));
    }

    public static Condition bm25Condition(Field<String> column, String query) {
        return DSL.condition("{0} @@@ {1}", column, DSL.val(query));
    }

    public static Field<Double> bm25Score(Field<?> idField) {
        return DSL.field("paradedb.score({0})", Double.class, idField);
    }

    public static void advisoryXactLock(DSLContext dsl, int key1, String textKey) {
        dsl.query("SELECT pg_advisory_xact_lock({0}, hashtext({1}))", DSL.val(key1), DSL.val(textKey))
                .execute();
    }

    public static Date toDate(LocalDateTime ldt) {
        return ldt == null ? null : Date.from(ldt.atZone(ZoneId.systemDefault()).toInstant());
    }

    public static LocalDateTime toLocalDateTime(Date date) {
        return date == null ? null : LocalDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault());
    }

    public static Date toDate(OffsetDateTime odt) {
        return odt == null ? null : Date.from(odt.toInstant());
    }

    public static OffsetDateTime toOffsetDateTime(Date date) {
        return date == null ? null : OffsetDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault());
    }

    public static LocalDateTime nowLocalDateTime() {
        return LocalDateTime.now();
    }

    public static OffsetDateTime nowOffsetDateTime() {
        return OffsetDateTime.now();
    }
}
