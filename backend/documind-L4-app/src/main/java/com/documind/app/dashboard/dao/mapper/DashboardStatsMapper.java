package com.documind.app.dashboard.dao.mapper;

import com.documind.foundation.database.JooqPgSupport;
import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

import static com.documind.jooq.Tables.T_CHAT_TASK;
import static com.documind.jooq.Tables.T_CONVERSATION;
import static com.documind.jooq.Tables.T_KNOWLEDGE_BASE;
import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT;
import static com.documind.jooq.Tables.T_MESSAGE;
import static com.documind.jooq.Tables.T_MESSAGE_FEEDBACK;
import static com.documind.jooq.Tables.T_USER;

@Repository
@RequiredArgsConstructor
public class DashboardStatsMapper {

    private static final short NOT_DELETED = (short) 0;

    private final DSLContext dsl;

    public CountPair countUsers(Window window) {
        var u = T_USER.as("u");
        LocalDateTime start = window.start().toLocalDateTime();
        LocalDateTime end = window.end().toLocalDateTime();
        return dsl.select(
                        DSL.count().as("current_count"),
                        DSL.count().filterWhere(u.CREATE_TIME.lt(start)).as("previous_count"))
                .from(u)
                .where(u.DELETED.eq(NOT_DELETED))
                .and(u.CREATE_TIME.lt(end))
                .fetchOne(r -> new CountPair(
                        r.get("current_count", Long.class),
                        r.get("previous_count", Long.class)));
    }

    public CountPair countActiveUsers(Window window) {
        var m = T_MESSAGE.as("m");
        var c = T_CONVERSATION.as("c");
        var u = T_USER.as("u");
        LocalDateTime prev = window.previous().toLocalDateTime();
        LocalDateTime start = window.start().toLocalDateTime();
        LocalDateTime end = window.end().toLocalDateTime();
        return dsl.select(
                        DSL.countDistinct(m.USER_ID).filterWhere(m.CREATE_TIME.ge(start)).as("current_count"),
                        DSL.countDistinct(m.USER_ID).filterWhere(m.CREATE_TIME.lt(start)).as("previous_count"))
                .from(m)
                .join(c).on(c.CONVERSATION_ID.eq(m.CONVERSATION_ID).and(c.USER_ID.eq(m.USER_ID)).and(c.DELETED.eq(NOT_DELETED)))
                .join(u).on(u.ID.eq(m.USER_ID).and(u.DELETED.eq(NOT_DELETED)))
                .where(m.DELETED.eq(NOT_DELETED))
                .and(m.ROLE.eq("user"))
                .and(m.CREATE_TIME.ge(prev))
                .and(m.CREATE_TIME.lt(end))
                .fetchOne(r -> new CountPair(
                        r.get("current_count", Long.class),
                        r.get("previous_count", Long.class)));
    }

    public CountPair countSessions(Window window) {
        var c = T_CONVERSATION.as("c");
        var u = T_USER.as("u");
        LocalDateTime start = window.start().toLocalDateTime();
        LocalDateTime end = window.end().toLocalDateTime();
        return dsl.select(
                        DSL.count().as("current_count"),
                        DSL.count().filterWhere(c.CREATE_TIME.lt(start)).as("previous_count"))
                .from(c)
                .join(u).on(u.ID.eq(c.USER_ID).and(u.DELETED.eq(NOT_DELETED)))
                .where(c.DELETED.eq(NOT_DELETED))
                .and(c.CREATE_TIME.lt(end))
                .fetchOne(r -> new CountPair(
                        r.get("current_count", Long.class),
                        r.get("previous_count", Long.class)));
    }

    public CountPair countPeriodSessions(Window window) {
        var c = T_CONVERSATION.as("c");
        var u = T_USER.as("u");
        LocalDateTime prev = window.previous().toLocalDateTime();
        LocalDateTime start = window.start().toLocalDateTime();
        LocalDateTime end = window.end().toLocalDateTime();
        return dsl.select(
                        DSL.count().filterWhere(c.CREATE_TIME.ge(start)).as("current_count"),
                        DSL.count().filterWhere(c.CREATE_TIME.lt(start)).as("previous_count"))
                .from(c)
                .join(u).on(u.ID.eq(c.USER_ID).and(u.DELETED.eq(NOT_DELETED)))
                .where(c.DELETED.eq(NOT_DELETED))
                .and(c.CREATE_TIME.ge(prev))
                .and(c.CREATE_TIME.lt(end))
                .fetchOne(r -> new CountPair(
                        r.get("current_count", Long.class),
                        r.get("previous_count", Long.class)));
    }

    public CountPair countMessages(Window window) {
        var m = T_MESSAGE.as("m");
        var c = T_CONVERSATION.as("c");
        var u = T_USER.as("u");
        LocalDateTime start = window.start().toLocalDateTime();
        LocalDateTime end = window.end().toLocalDateTime();
        return dsl.select(
                        DSL.count().as("current_count"),
                        DSL.count().filterWhere(m.CREATE_TIME.lt(start)).as("previous_count"))
                .from(m)
                .join(c).on(c.CONVERSATION_ID.eq(m.CONVERSATION_ID).and(c.USER_ID.eq(m.USER_ID)).and(c.DELETED.eq(NOT_DELETED)))
                .join(u).on(u.ID.eq(m.USER_ID).and(u.DELETED.eq(NOT_DELETED)))
                .where(m.DELETED.eq(NOT_DELETED))
                .and(m.CREATE_TIME.lt(end))
                .fetchOne(r -> new CountPair(
                        r.get("current_count", Long.class),
                        r.get("previous_count", Long.class)));
    }

    public CountPair countPeriodMessages(Window window) {
        var m = T_MESSAGE.as("m");
        var c = T_CONVERSATION.as("c");
        var u = T_USER.as("u");
        LocalDateTime prev = window.previous().toLocalDateTime();
        LocalDateTime start = window.start().toLocalDateTime();
        LocalDateTime end = window.end().toLocalDateTime();
        return dsl.select(
                        DSL.count().filterWhere(m.CREATE_TIME.ge(start)).as("current_count"),
                        DSL.count().filterWhere(m.CREATE_TIME.lt(start)).as("previous_count"))
                .from(m)
                .join(c).on(c.CONVERSATION_ID.eq(m.CONVERSATION_ID).and(c.USER_ID.eq(m.USER_ID)).and(c.DELETED.eq(NOT_DELETED)))
                .join(u).on(u.ID.eq(m.USER_ID).and(u.DELETED.eq(NOT_DELETED)))
                .where(m.DELETED.eq(NOT_DELETED))
                .and(m.CREATE_TIME.ge(prev))
                .and(m.CREATE_TIME.lt(end))
                .fetchOne(r -> new CountPair(
                        r.get("current_count", Long.class),
                        r.get("previous_count", Long.class)));
    }

    public CountPair countKnowledgeBases(Window window) {
        var k = T_KNOWLEDGE_BASE.as("k");
        LocalDateTime start = window.start().toLocalDateTime();
        LocalDateTime end = window.end().toLocalDateTime();
        return dsl.select(
                        DSL.count().as("current_count"),
                        DSL.count().filterWhere(k.CREATE_TIME.lt(start)).as("previous_count"))
                .from(k)
                .where(k.DELETED.eq(NOT_DELETED))
                .and(k.CREATE_TIME.lt(end))
                .fetchOne(r -> new CountPair(
                        r.get("current_count", Long.class),
                        r.get("previous_count", Long.class)));
    }

    public CountPair countDocuments(Window window) {
        var d = T_KNOWLEDGE_DOCUMENT.as("d");
        var k = T_KNOWLEDGE_BASE.as("k");
        LocalDateTime start = window.start().toLocalDateTime();
        LocalDateTime end = window.end().toLocalDateTime();
        return dsl.select(
                        DSL.count().as("current_count"),
                        DSL.count().filterWhere(d.CREATE_TIME.lt(start)).as("previous_count"))
                .from(d)
                .join(k).on(k.ID.eq(d.KB_ID).and(k.DELETED.eq(NOT_DELETED)))
                .where(d.DELETED.eq(NOT_DELETED))
                .and(d.CREATE_TIME.lt(end))
                .fetchOne(r -> new CountPair(
                        r.get("current_count", Long.class),
                        r.get("previous_count", Long.class)));
    }

    public TaskStats selectTaskStats(Window window) {
        var t = T_CHAT_TASK.as("t");
        var c = T_CONVERSATION.as("c");
        var u = T_USER.as("u");
        LocalDateTime start = window.start().toLocalDateTime();
        LocalDateTime end = window.end().toLocalDateTime();

        Field<Long> totalField = DSL.count().cast(Long.class).as("total");
        Field<Long> successesField = DSL.count().filterWhere(t.STATUS.eq("SUCCESS")).cast(Long.class).as("successes");
        Field<Long> failuresField = DSL.count().filterWhere(t.STATUS.eq("FAILED")).cast(Long.class).as("failures");
        Field<Double> avgMsField = DSL.field("avg(extract(epoch FROM (t.finished_at - t.create_time)) * 1000)", Double.class).as("avg_ms");
        Field<Double> p95MsField = DSL.field(
                "percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM (t.finished_at - t.create_time)) * 1000)",
                Double.class).as("p95_ms");
        Field<Long> slowField = DSL.count()
                .filterWhere(DSL.condition("t.finished_at - t.create_time > interval '20 seconds'"))
                .cast(Long.class).as("slow");

        return dsl.select(totalField, successesField, failuresField, avgMsField, p95MsField, slowField)
                .from(t)
                .join(c).on(c.CONVERSATION_ID.eq(t.CONVERSATION_ID).and(c.USER_ID.eq(t.USER_ID)).and(c.DELETED.eq(NOT_DELETED)))
                .join(u).on(u.ID.eq(t.USER_ID).and(u.DELETED.eq(NOT_DELETED)))
                .where(t.STATUS.in("SUCCESS", "FAILED"))
                .and(t.FINISHED_AT.ge(start))
                .and(t.FINISHED_AT.lt(end))
                .fetchOne(r -> new TaskStats(
                        r.get(totalField),
                        r.get(successesField),
                        r.get(failuresField),
                        r.get(avgMsField),
                        r.get(p95MsField),
                        r.get(slowField)));
    }

    public List<SessionBucket> selectSessionBuckets(Window window, long bucketSeconds) {
        var c = T_CONVERSATION.as("c");
        var u = T_USER.as("u");
        LocalDateTime start = window.start().toLocalDateTime();
        LocalDateTime end = window.end().toLocalDateTime();
        Field<Integer> bucket = DSL.field(
                "floor(extract(epoch FROM (c.create_time - CAST({0} AS timestamp))) / {1})::integer",
                Integer.class, DSL.val(start), DSL.val(bucketSeconds)).as("bucket");
        Field<Long> sessions = DSL.count().cast(Long.class).as("sessions");

        return dsl.select(bucket, sessions)
                .from(c)
                .join(u).on(u.ID.eq(c.USER_ID).and(u.DELETED.eq(NOT_DELETED)))
                .where(c.DELETED.eq(NOT_DELETED))
                .and(c.CREATE_TIME.ge(start))
                .and(c.CREATE_TIME.lt(end))
                .groupBy(DSL.field("1"))
                .fetch(r -> new SessionBucket(r.get(bucket), r.get(sessions)));
    }

    public List<MessageBucket> selectMessageBuckets(Window window, long bucketSeconds) {
        var m = T_MESSAGE.as("m");
        var c = T_CONVERSATION.as("c");
        var u = T_USER.as("u");
        LocalDateTime start = window.start().toLocalDateTime();
        LocalDateTime end = window.end().toLocalDateTime();
        Field<Integer> bucket = DSL.field(
                "floor(extract(epoch FROM (m.create_time - CAST({0} AS timestamp))) / {1})::integer",
                Integer.class, DSL.val(start), DSL.val(bucketSeconds)).as("bucket");
        Field<Long> messages = DSL.count().cast(Long.class).as("messages");
        Field<Long> activeUsers = DSL.countDistinct(m.USER_ID).filterWhere(m.ROLE.eq("user")).cast(Long.class).as("active_users");

        return dsl.select(bucket, messages, activeUsers)
                .from(m)
                .join(c).on(c.CONVERSATION_ID.eq(m.CONVERSATION_ID).and(c.USER_ID.eq(m.USER_ID)).and(c.DELETED.eq(NOT_DELETED)))
                .join(u).on(u.ID.eq(m.USER_ID).and(u.DELETED.eq(NOT_DELETED)))
                .where(m.DELETED.eq(NOT_DELETED))
                .and(m.CREATE_TIME.ge(start))
                .and(m.CREATE_TIME.lt(end))
                .groupBy(DSL.field("1"))
                .fetch(r -> new MessageBucket(r.get(bucket), r.get(messages), r.get(activeUsers)));
    }

    public List<TaskBucket> selectTaskBuckets(Window window, long bucketSeconds) {
        var t = T_CHAT_TASK.as("t");
        var c = T_CONVERSATION.as("c");
        var u = T_USER.as("u");
        LocalDateTime start = window.start().toLocalDateTime();
        LocalDateTime end = window.end().toLocalDateTime();
        Field<Integer> bucket = DSL.field(
                "floor(extract(epoch FROM (t.finished_at - CAST({0} AS timestamp))) / {1})::integer",
                Integer.class, DSL.val(start), DSL.val(bucketSeconds)).as("bucket");
        Field<Long> totalField = DSL.count().cast(Long.class).as("total");
        Field<Long> failuresField = DSL.count().filterWhere(t.STATUS.eq("FAILED")).cast(Long.class).as("failures");
        Field<Double> avgMsField = DSL.field("avg(extract(epoch FROM (t.finished_at - t.create_time)) * 1000)", Double.class).as("avg_ms");
        Field<Long> slowField = DSL.count()
                .filterWhere(DSL.condition("t.finished_at - t.create_time > interval '20 seconds'"))
                .cast(Long.class).as("slow");

        return dsl.select(bucket, totalField, failuresField, avgMsField, slowField)
                .from(t)
                .join(c).on(c.CONVERSATION_ID.eq(t.CONVERSATION_ID).and(c.USER_ID.eq(t.USER_ID)).and(c.DELETED.eq(NOT_DELETED)))
                .join(u).on(u.ID.eq(t.USER_ID).and(u.DELETED.eq(NOT_DELETED)))
                .where(t.STATUS.in("SUCCESS", "FAILED"))
                .and(t.FINISHED_AT.ge(start))
                .and(t.FINISHED_AT.lt(end))
                .groupBy(DSL.field("1"))
                .fetch(r -> new TaskBucket(
                        r.get(bucket),
                        r.get(totalField),
                        r.get(failuresField),
                        r.get(avgMsField),
                        r.get(slowField)));
    }

    public FeedbackCounts countFeedback() {
        var f = T_MESSAGE_FEEDBACK.as("f");
        var m = T_MESSAGE.as("m");
        var c = T_CONVERSATION.as("c");
        var u = T_USER.as("u");
        return dsl.select(
                        DSL.count().filterWhere(f.VOTE.eq((short) 1)).as("likes"),
                        DSL.count().filterWhere(f.VOTE.eq((short) -1)).as("dislikes"))
                .from(f)
                .join(m).on(m.ID.eq(f.MESSAGE_ID)
                        .and(m.USER_ID.eq(f.USER_ID))
                        .and(m.CONVERSATION_ID.eq(f.CONVERSATION_ID))
                        .and(m.DELETED.eq(NOT_DELETED)))
                .join(c).on(c.CONVERSATION_ID.eq(m.CONVERSATION_ID)
                        .and(c.USER_ID.eq(m.USER_ID))
                        .and(c.DELETED.eq(NOT_DELETED)))
                .join(u).on(u.ID.eq(f.USER_ID).and(u.DELETED.eq(NOT_DELETED)))
                .where(f.DELETED.eq(NOT_DELETED))
                .and(f.VOTE.in((short) 1, (short) -1))
                .fetchOne(r -> new FeedbackCounts(
                        r.get("likes", Long.class),
                        r.get("dislikes", Long.class)));
    }

    public List<FeedbackRow> selectFeedback(long offset, long size) {
        var f = T_MESSAGE_FEEDBACK.as("f");
        var m = T_MESSAGE.as("m");
        var c = T_CONVERSATION.as("c");
        var u = T_USER.as("u");
        return dsl.select(f.ID, f.MESSAGE_ID, f.VOTE, f.UPDATE_TIME)
                .from(f)
                .join(m).on(m.ID.eq(f.MESSAGE_ID)
                        .and(m.USER_ID.eq(f.USER_ID))
                        .and(m.CONVERSATION_ID.eq(f.CONVERSATION_ID))
                        .and(m.DELETED.eq(NOT_DELETED)))
                .join(c).on(c.CONVERSATION_ID.eq(m.CONVERSATION_ID)
                        .and(c.USER_ID.eq(m.USER_ID))
                        .and(c.DELETED.eq(NOT_DELETED)))
                .join(u).on(u.ID.eq(f.USER_ID).and(u.DELETED.eq(NOT_DELETED)))
                .where(f.DELETED.eq(NOT_DELETED))
                .and(f.VOTE.in((short) 1, (short) -1))
                .orderBy(f.UPDATE_TIME.desc(), f.ID.desc())
                .limit(size)
                .offset(offset)
                .fetch(r -> new FeedbackRow(
                        r.get(f.ID),
                        r.get(f.MESSAGE_ID),
                        r.get(f.VOTE) == null ? 0 : r.get(f.VOTE).intValue(),
                        Timestamp.valueOf(r.get(f.UPDATE_TIME))));
    }

    public record FeedbackCounts(long likes, long dislikes) { }

    public record FeedbackRow(String id, String messageId, int vote, Timestamp votedAt) { }

    public record Window(Timestamp previous, Timestamp start, Timestamp end) { }

    public record CountPair(long currentCount, long previousCount) { }

    public record TaskStats(long total, long successes, long failures, Double avgMs, Double p95Ms, long slow) { }

    public record SessionBucket(int bucket, long sessions) { }

    public record MessageBucket(int bucket, long messages, long activeUsers) { }

    public record TaskBucket(int bucket, long total, long failures, Double avgMs, long slow) { }
}
