package com.documind.rag.trace;

import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Query;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static com.documind.jooq.Tables.T_RAG_TRACE_NODE;
import static com.documind.jooq.Tables.T_RAG_TRACE_RUN;
import static com.documind.jooq.Tables.T_USER;

/**
 * RAG 链路追踪的持久化入口（jOOQ 实现）。
 */
@Repository
@RequiredArgsConstructor
public class RagTraceMapper {

    private static final short NOT_DELETED = (short) 0;

    private final DSLContext dsl;

    public int insertRun(RunInsert run) {
        return dsl.insertInto(T_RAG_TRACE_RUN)
                .set(T_RAG_TRACE_RUN.ID, run.id())
                .set(T_RAG_TRACE_RUN.TRACE_ID, run.traceId())
                .set(T_RAG_TRACE_RUN.TRACE_NAME, run.traceName())
                .set(T_RAG_TRACE_RUN.ENTRY_METHOD, run.entryMethod())
                .set(T_RAG_TRACE_RUN.CONVERSATION_ID, run.conversationId())
                .set(T_RAG_TRACE_RUN.TASK_ID, run.taskId())
                .set(T_RAG_TRACE_RUN.USER_ID, run.userId())
                .set(T_RAG_TRACE_RUN.STATUS, run.status())
                .set(T_RAG_TRACE_RUN.START_TIME, run.startTime())
                .set(T_RAG_TRACE_RUN.EXTRA_DATA, run.extraData())
                .set(T_RAG_TRACE_RUN.DELETED, NOT_DELETED)
                .execute();
    }

    /** The owner died before its asynchronous trace writer could close the active stages. */
    @org.springframework.transaction.annotation.Transactional
    public void finishAbandoned(String taskId) {
        var now = LocalDateTime.now();
        var traces = dsl.select(T_RAG_TRACE_RUN.TRACE_ID).from(T_RAG_TRACE_RUN)
                .where(T_RAG_TRACE_RUN.TASK_ID.eq(taskId)).and(T_RAG_TRACE_RUN.STATUS.eq("RUNNING"));
        dsl.update(T_RAG_TRACE_NODE)
                .set(T_RAG_TRACE_NODE.STATUS, "FAILED")
                .set(T_RAG_TRACE_NODE.ERROR_MESSAGE, "执行节点已离线")
                .set(T_RAG_TRACE_NODE.END_TIME, now)
                .set(T_RAG_TRACE_NODE.UPDATE_TIME, now)
                .where(T_RAG_TRACE_NODE.TRACE_ID.in(traces)).and(T_RAG_TRACE_NODE.STATUS.eq("RUNNING"))
                .execute();
        dsl.update(T_RAG_TRACE_RUN)
                .set(T_RAG_TRACE_RUN.STATUS, "FAILED")
                .set(T_RAG_TRACE_RUN.ERROR_MESSAGE, "执行节点已离线")
                .set(T_RAG_TRACE_RUN.END_TIME, now)
                .set(T_RAG_TRACE_RUN.UPDATE_TIME, now)
                .where(T_RAG_TRACE_RUN.TASK_ID.eq(taskId)).and(T_RAG_TRACE_RUN.STATUS.eq("RUNNING"))
                .execute();
    }

    public int finishRun(String id, String status, String errorMessage,
                         LocalDateTime endTime, Long durationMs, String extraData) {
        return dsl.update(T_RAG_TRACE_RUN)
                .set(T_RAG_TRACE_RUN.STATUS, status)
                .set(T_RAG_TRACE_RUN.ERROR_MESSAGE, errorMessage)
                .set(T_RAG_TRACE_RUN.END_TIME, endTime)
                .set(T_RAG_TRACE_RUN.DURATION_MS, durationMs)
                .set(T_RAG_TRACE_RUN.EXTRA_DATA, extraData)
                .set(T_RAG_TRACE_RUN.UPDATE_TIME, LocalDateTime.now())
                .where(T_RAG_TRACE_RUN.ID.eq(id))
                .and(T_RAG_TRACE_RUN.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int insertNode(NodeInsert node) {
        return dsl.insertInto(T_RAG_TRACE_NODE)
                .set(T_RAG_TRACE_NODE.ID, node.id())
                .set(T_RAG_TRACE_NODE.TRACE_ID, node.traceId())
                .set(T_RAG_TRACE_NODE.NODE_ID, node.nodeId())
                .set(T_RAG_TRACE_NODE.PARENT_NODE_ID, node.parentNodeId())
                .set(T_RAG_TRACE_NODE.DEPTH, node.depth())
                .set(T_RAG_TRACE_NODE.NODE_TYPE, node.nodeType())
                .set(T_RAG_TRACE_NODE.NODE_NAME, node.nodeName())
                .set(T_RAG_TRACE_NODE.CLASS_NAME, node.className())
                .set(T_RAG_TRACE_NODE.METHOD_NAME, node.methodName())
                .set(T_RAG_TRACE_NODE.STATUS, node.status())
                .set(T_RAG_TRACE_NODE.START_TIME, node.startTime())
                .set(T_RAG_TRACE_NODE.END_TIME, node.endTime())
                .set(T_RAG_TRACE_NODE.DURATION_MS, node.durationMs())
                .set(T_RAG_TRACE_NODE.EXTRA_DATA, node.extraData())
                .set(T_RAG_TRACE_NODE.DELETED, NOT_DELETED)
                .execute();
    }

    public int finishNode(String id, String status, String errorMessage,
                          LocalDateTime endTime, Long durationMs, String extraData) {
        return dsl.update(T_RAG_TRACE_NODE)
                .set(T_RAG_TRACE_NODE.STATUS, status)
                .set(T_RAG_TRACE_NODE.ERROR_MESSAGE, errorMessage)
                .set(T_RAG_TRACE_NODE.END_TIME, endTime)
                .set(T_RAG_TRACE_NODE.DURATION_MS, durationMs)
                .set(T_RAG_TRACE_NODE.EXTRA_DATA, extraData)
                .set(T_RAG_TRACE_NODE.UPDATE_TIME, LocalDateTime.now())
                .where(T_RAG_TRACE_NODE.ID.eq(id))
                .and(T_RAG_TRACE_NODE.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public long countRuns(String traceId, String conversationId, String taskId, String status) {
        var r = T_RAG_TRACE_RUN.as("r");
        Long count = dsl.selectCount()
                .from(r)
                .where(runFilters(r, traceId, conversationId, taskId, status))
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    public List<RunRow> selectRunPage(String traceId, String conversationId, String taskId,
                                      String status, int limit, long offset) {
        var r = T_RAG_TRACE_RUN.as("r");
        var u = T_USER.as("u");
        return dsl.select(
                        r.TRACE_ID, r.TRACE_NAME, r.ENTRY_METHOD, r.CONVERSATION_ID,
                        r.TASK_ID, r.USER_ID, r.STATUS, r.ERROR_MESSAGE,
                        r.START_TIME, r.END_TIME, r.DURATION_MS, r.EXTRA_DATA, u.USERNAME)
                .from(r)
                .leftJoin(u).on(u.ID.eq(r.USER_ID))
                .where(runFilters(r, traceId, conversationId, taskId, status))
                .orderBy(r.START_TIME.desc(), r.ID.desc())
                .limit(limit)
                .offset(offset)
                .fetch(rec -> new RunRow(
                        rec.get(r.TRACE_ID),
                        rec.get(r.TRACE_NAME),
                        rec.get(r.ENTRY_METHOD),
                        rec.get(r.CONVERSATION_ID),
                        rec.get(r.TASK_ID),
                        rec.get(r.USER_ID),
                        rec.get(r.STATUS),
                        rec.get(r.ERROR_MESSAGE),
                        rec.get(r.START_TIME),
                        rec.get(r.END_TIME),
                        rec.get(r.DURATION_MS),
                        rec.get(r.EXTRA_DATA),
                        rec.get(u.USERNAME)));
    }

    public RunRow selectRunByTraceId(String traceId) {
        var r = T_RAG_TRACE_RUN.as("r");
        var u = T_USER.as("u");
        return dsl.select(
                        r.TRACE_ID, r.TRACE_NAME, r.ENTRY_METHOD, r.CONVERSATION_ID,
                        r.TASK_ID, r.USER_ID, r.STATUS, r.ERROR_MESSAGE,
                        r.START_TIME, r.END_TIME, r.DURATION_MS, r.EXTRA_DATA, u.USERNAME)
                .from(r)
                .leftJoin(u).on(u.ID.eq(r.USER_ID))
                .where(r.DELETED.eq(NOT_DELETED))
                .and(r.TRACE_ID.eq(traceId))
                .fetchOne(rec -> new RunRow(
                        rec.get(r.TRACE_ID),
                        rec.get(r.TRACE_NAME),
                        rec.get(r.ENTRY_METHOD),
                        rec.get(r.CONVERSATION_ID),
                        rec.get(r.TASK_ID),
                        rec.get(r.USER_ID),
                        rec.get(r.STATUS),
                        rec.get(r.ERROR_MESSAGE),
                        rec.get(r.START_TIME),
                        rec.get(r.END_TIME),
                        rec.get(r.DURATION_MS),
                        rec.get(r.EXTRA_DATA),
                        rec.get(u.USERNAME)));
    }

    public List<NodeRow> selectNodesByTraceId(String traceId) {
        return dsl.select(
                        T_RAG_TRACE_NODE.TRACE_ID, T_RAG_TRACE_NODE.NODE_ID, T_RAG_TRACE_NODE.PARENT_NODE_ID,
                        T_RAG_TRACE_NODE.DEPTH, T_RAG_TRACE_NODE.NODE_TYPE, T_RAG_TRACE_NODE.NODE_NAME,
                        T_RAG_TRACE_NODE.CLASS_NAME, T_RAG_TRACE_NODE.METHOD_NAME, T_RAG_TRACE_NODE.STATUS,
                        T_RAG_TRACE_NODE.ERROR_MESSAGE, T_RAG_TRACE_NODE.START_TIME, T_RAG_TRACE_NODE.END_TIME,
                        T_RAG_TRACE_NODE.DURATION_MS, T_RAG_TRACE_NODE.EXTRA_DATA)
                .from(T_RAG_TRACE_NODE)
                .where(T_RAG_TRACE_NODE.TRACE_ID.eq(traceId))
                .and(T_RAG_TRACE_NODE.DELETED.eq(NOT_DELETED))
                .orderBy(T_RAG_TRACE_NODE.START_TIME.asc(), T_RAG_TRACE_NODE.DEPTH.asc(), T_RAG_TRACE_NODE.ID.asc())
                .fetch(rec -> new NodeRow(
                        rec.get(T_RAG_TRACE_NODE.TRACE_ID),
                        rec.get(T_RAG_TRACE_NODE.NODE_ID),
                        rec.get(T_RAG_TRACE_NODE.PARENT_NODE_ID),
                        rec.get(T_RAG_TRACE_NODE.DEPTH),
                        rec.get(T_RAG_TRACE_NODE.NODE_TYPE),
                        rec.get(T_RAG_TRACE_NODE.NODE_NAME),
                        rec.get(T_RAG_TRACE_NODE.CLASS_NAME),
                        rec.get(T_RAG_TRACE_NODE.METHOD_NAME),
                        rec.get(T_RAG_TRACE_NODE.STATUS),
                        rec.get(T_RAG_TRACE_NODE.ERROR_MESSAGE),
                        rec.get(T_RAG_TRACE_NODE.START_TIME),
                        rec.get(T_RAG_TRACE_NODE.END_TIME),
                        rec.get(T_RAG_TRACE_NODE.DURATION_MS),
                        rec.get(T_RAG_TRACE_NODE.EXTRA_DATA)));
    }

    private Condition runFilters(com.documind.jooq.tables.TRagTraceRun r,
                                 String traceId, String conversationId, String taskId, String status) {
        List<Condition> conds = new ArrayList<>();
        conds.add(r.DELETED.eq(NOT_DELETED));
        if (traceId != null && !traceId.isEmpty()) {
            conds.add(r.TRACE_ID.eq(traceId));
        }
        if (conversationId != null && !conversationId.isEmpty()) {
            conds.add(r.CONVERSATION_ID.eq(conversationId));
        }
        if (taskId != null && !taskId.isEmpty()) {
            conds.add(r.TASK_ID.eq(taskId));
        }
        if (status != null && !status.isEmpty()) {
            conds.add(DSL.upper(r.STATUS).eq(status.toUpperCase()));
        }
        return DSL.and(conds);
    }

    /**
     * 在单个事务内按因果顺序批量提交 Trace 操作（RunInsert -> NodeInsert -> NodeFinish -> RunFinish）。
     */
    public void executeBatch(List<TraceOp> ops) {
        if (ops == null || ops.isEmpty()) {
            return;
        }
        List<RunInsert> runInserts = new ArrayList<>();
        List<NodeInsert> nodeInserts = new ArrayList<>();
        List<NodeFinish> nodeFinishes = new ArrayList<>();
        List<RunFinish> runFinishes = new ArrayList<>();
        for (TraceOp op : ops) {
            if (op instanceof RunInsert r) runInserts.add(r);
            else if (op instanceof NodeInsert n) nodeInserts.add(n);
            else if (op instanceof NodeFinish nf) nodeFinishes.add(nf);
            else if (op instanceof RunFinish rf) runFinishes.add(rf);
        }
        LocalDateTime now = LocalDateTime.now();
        dsl.transaction(cfg -> {
            DSLContext tx = DSL.using(cfg);
            if (!runInserts.isEmpty()) {
                List<Query> queries = new ArrayList<>(runInserts.size());
                for (RunInsert run : runInserts) {
                    queries.add(tx.insertInto(T_RAG_TRACE_RUN)
                            .set(T_RAG_TRACE_RUN.ID, run.id())
                            .set(T_RAG_TRACE_RUN.TRACE_ID, run.traceId())
                            .set(T_RAG_TRACE_RUN.TRACE_NAME, run.traceName())
                            .set(T_RAG_TRACE_RUN.ENTRY_METHOD, run.entryMethod())
                            .set(T_RAG_TRACE_RUN.CONVERSATION_ID, run.conversationId())
                            .set(T_RAG_TRACE_RUN.TASK_ID, run.taskId())
                            .set(T_RAG_TRACE_RUN.USER_ID, run.userId())
                            .set(T_RAG_TRACE_RUN.STATUS, run.status())
                            .set(T_RAG_TRACE_RUN.START_TIME, run.startTime())
                            .set(T_RAG_TRACE_RUN.EXTRA_DATA, run.extraData())
                            .set(T_RAG_TRACE_RUN.DELETED, NOT_DELETED));
                }
                tx.batch(queries).execute();
            }
            if (!nodeInserts.isEmpty()) {
                List<Query> queries = new ArrayList<>(nodeInserts.size());
                for (NodeInsert node : nodeInserts) {
                    queries.add(tx.insertInto(T_RAG_TRACE_NODE)
                            .set(T_RAG_TRACE_NODE.ID, node.id())
                            .set(T_RAG_TRACE_NODE.TRACE_ID, node.traceId())
                            .set(T_RAG_TRACE_NODE.NODE_ID, node.nodeId())
                            .set(T_RAG_TRACE_NODE.PARENT_NODE_ID, node.parentNodeId())
                            .set(T_RAG_TRACE_NODE.DEPTH, node.depth())
                            .set(T_RAG_TRACE_NODE.NODE_TYPE, node.nodeType())
                            .set(T_RAG_TRACE_NODE.NODE_NAME, node.nodeName())
                            .set(T_RAG_TRACE_NODE.CLASS_NAME, node.className())
                            .set(T_RAG_TRACE_NODE.METHOD_NAME, node.methodName())
                            .set(T_RAG_TRACE_NODE.STATUS, node.status())
                            .set(T_RAG_TRACE_NODE.START_TIME, node.startTime())
                            .set(T_RAG_TRACE_NODE.END_TIME, node.endTime())
                            .set(T_RAG_TRACE_NODE.DURATION_MS, node.durationMs())
                            .set(T_RAG_TRACE_NODE.EXTRA_DATA, node.extraData())
                            .set(T_RAG_TRACE_NODE.DELETED, NOT_DELETED));
                }
                tx.batch(queries).execute();
            }
            if (!nodeFinishes.isEmpty()) {
                List<Query> queries = new ArrayList<>(nodeFinishes.size());
                for (NodeFinish nf : nodeFinishes) {
                    queries.add(tx.update(T_RAG_TRACE_NODE)
                            .set(T_RAG_TRACE_NODE.STATUS, nf.status())
                            .set(T_RAG_TRACE_NODE.ERROR_MESSAGE, nf.errorMessage())
                            .set(T_RAG_TRACE_NODE.END_TIME, nf.endTime())
                            .set(T_RAG_TRACE_NODE.DURATION_MS, nf.durationMs())
                            .set(T_RAG_TRACE_NODE.EXTRA_DATA, nf.extraData())
                            .set(T_RAG_TRACE_NODE.UPDATE_TIME, now)
                            .where(T_RAG_TRACE_NODE.ID.eq(nf.id()))
                            .and(T_RAG_TRACE_NODE.DELETED.eq(NOT_DELETED)));
                }
                tx.batch(queries).execute();
            }
            if (!runFinishes.isEmpty()) {
                List<Query> queries = new ArrayList<>(runFinishes.size());
                for (RunFinish rf : runFinishes) {
                    queries.add(tx.update(T_RAG_TRACE_RUN)
                            .set(T_RAG_TRACE_RUN.STATUS, rf.status())
                            .set(T_RAG_TRACE_RUN.ERROR_MESSAGE, rf.errorMessage())
                            .set(T_RAG_TRACE_RUN.END_TIME, rf.endTime())
                            .set(T_RAG_TRACE_RUN.DURATION_MS, rf.durationMs())
                            .set(T_RAG_TRACE_RUN.EXTRA_DATA, rf.extraData())
                            .set(T_RAG_TRACE_RUN.UPDATE_TIME, now)
                            .where(T_RAG_TRACE_RUN.ID.eq(rf.id()))
                            .and(T_RAG_TRACE_RUN.DELETED.eq(NOT_DELETED)));
                }
                tx.batch(queries).execute();
            }
        });
    }

    /** 单条执行 Trace 操作，用于批量事务回滚后的逐条降级写入。 */
    public void executeSingle(TraceOp op) {
        if (op instanceof RunInsert r) insertRun(r);
        else if (op instanceof NodeInsert n) insertNode(n);
        else if (op instanceof NodeFinish nf) finishNode(nf.id(), nf.status(), nf.errorMessage(),
                nf.endTime(), nf.durationMs(), nf.extraData());
        else if (op instanceof RunFinish rf) finishRun(rf.id(), rf.status(), rf.errorMessage(),
                rf.endTime(), rf.durationMs(), rf.extraData());
    }

    public sealed interface TraceOp permits RunInsert, NodeInsert, NodeFinish, RunFinish { }

    public record RunInsert(String id, String traceId, String traceName, String entryMethod,
                            String conversationId, String taskId, String userId, String status,
                            LocalDateTime startTime, String extraData) implements TraceOp { }

    public record NodeInsert(String id, String traceId, String nodeId, String parentNodeId, Integer depth,
                             String nodeType, String nodeName, String className, String methodName,
                             String status, LocalDateTime startTime, LocalDateTime endTime,
                             Long durationMs, String extraData) implements TraceOp { }

    public record NodeFinish(String id, String status, String errorMessage,
                             LocalDateTime endTime, Long durationMs, String extraData) implements TraceOp { }

    public record RunFinish(String id, String status, String errorMessage,
                            LocalDateTime endTime, Long durationMs, String extraData) implements TraceOp { }

    public record RunRow(String traceId, String traceName, String entryMethod, String conversationId,
                         String taskId, String userId, String status, String errorMessage,
                         LocalDateTime startTime, LocalDateTime endTime, Long durationMs,
                         String extraData, String username) { }

    public record NodeRow(String traceId, String nodeId, String parentNodeId, Integer depth,
                          String nodeType, String nodeName, String className, String methodName,
                          String status, String errorMessage, LocalDateTime startTime,
                          LocalDateTime endTime, Long durationMs, String extraData) { }
}
