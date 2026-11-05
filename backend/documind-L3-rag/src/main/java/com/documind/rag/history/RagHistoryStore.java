package com.documind.rag.history;

import cn.hutool.core.util.IdUtil;
import com.documind.foundation.exceptions.ClientException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Service
public class RagHistoryStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public RagHistoryStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        transactions = new TransactionTemplate(transactionManager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public History load(String userId, String conversationId, String currentTaskId, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("历史轮数必须在 1 至 100 之间");
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM t_chat_task t JOIN t_conversation c
                    ON c.conversation_id=t.conversation_id AND c.user_id=t.user_id
                    WHERE t.id=? AND t.user_id=? AND t.conversation_id=? AND t.status='RUNNING' AND c.deleted=0)
                """, Boolean.class, currentTaskId, userId, conversationId);
        if (!Boolean.TRUE.equals(exists)) throw new ClientException("会话或任务不存在，或无权访问");
        var summaries = jdbc.query("""
                SELECT s.content,s.last_task_id,s.version FROM t_conversation_summary s
                JOIN t_chat_task t ON t.id=s.last_task_id AND t.user_id=s.user_id AND t.conversation_id=s.conversation_id
                JOIN t_conversation c ON c.user_id=s.user_id AND c.conversation_id=s.conversation_id
                WHERE s.user_id=? AND s.conversation_id=? AND s.deleted=0 AND c.deleted=0 AND t.status='SUCCESS'
                """, (rs, row) -> new Summary(rs.getString(1), rs.getString(2), rs.getLong(3)), userId, conversationId);
        Summary summary = summaries.isEmpty() ? null : summaries.get(0);
        var recent = queryTurns(userId, conversationId, currentTaskId, summary, null, false, limit + 1);
        boolean hasOverflow = recent.size() > limit;
        if (hasOverflow) recent.remove(recent.size() - 1);
        Collections.reverse(recent);
        List<Turn> older = new ArrayList<>();
        boolean hasMoreOlder = false;
        if (hasOverflow) {
            older = queryTurns(userId, conversationId, currentTaskId, summary, recent.get(0).taskId(), true, limit + 1);
            hasMoreOlder = older.size() > limit;
            if (hasMoreOlder) older.remove(older.size() - 1);
        }
        return new History(List.copyOf(recent), summary, List.copyOf(older), hasMoreOlder);
    }

    private List<Turn> queryTurns(String userId, String conversationId, String currentTaskId, Summary summary,
                                  String beforeTaskId, boolean ascending, int limit) {
        String sql = """
                SELECT t.id,q.content,a.content FROM t_chat_task t
                JOIN t_conversation c ON c.user_id=t.user_id AND c.conversation_id=t.conversation_id AND c.deleted=0
                JOIN t_message q ON q.id=t.user_message_id AND q.user_id=t.user_id AND q.conversation_id=t.conversation_id AND q.deleted=0 AND q.role='user'
                JOIN t_message a ON a.id=t.assistant_message_id AND a.user_id=t.user_id AND a.conversation_id=t.conversation_id AND a.deleted=0 AND a.role='assistant'
                JOIN t_chat_task current ON current.id=? AND current.user_id=t.user_id AND current.conversation_id=t.conversation_id AND current.status='RUNNING'
                WHERE t.user_id=? AND t.conversation_id=? AND t.status='SUCCESS' AND q.content<>'' AND a.content<>''
                  AND (t.create_time,t.id)<(current.create_time,current.id)
                """;
        var args = new ArrayList<Object>(List.of(currentTaskId, userId, conversationId));
        if (summary != null) {
            sql += " AND (t.create_time,t.id)>(SELECT x.create_time,x.id FROM t_chat_task x WHERE x.id=? AND x.user_id=t.user_id AND x.conversation_id=t.conversation_id)";
            args.add(summary.throughTaskId());
        }
        if (beforeTaskId != null) {
            sql += " AND (t.create_time,t.id)<(SELECT x.create_time,x.id FROM t_chat_task x WHERE x.id=? AND x.user_id=t.user_id AND x.conversation_id=t.conversation_id)";
            args.add(beforeTaskId);
        }
        sql += ascending ? " ORDER BY t.create_time ASC,t.id ASC LIMIT ?" : " ORDER BY t.create_time DESC,t.id DESC LIMIT ?";
        args.add(limit);
        return new ArrayList<>(jdbc.query(sql, (rs, row) -> new Turn(rs.getString(1), rs.getString(2), rs.getString(3)), args.toArray()));
    }

    public boolean saveSummary(String userId, String conversationId, String currentTaskId, long expectedVersion,
                               String throughTaskId, String content) {
        if (expectedVersion < 0 || content == null || content.isBlank() || content.codePointCount(0, content.length()) > 10_000)
            throw new IllegalArgumentException("摘要内容或版本不合法");
        return Boolean.TRUE.equals(transactions.execute(status -> {
            var conversations = jdbc.queryForList("SELECT id FROM t_conversation WHERE user_id=? AND conversation_id=? AND deleted=0 FOR UPDATE", String.class, userId, conversationId);
            if (conversations.isEmpty()) return false;
            var target = jdbc.queryForList("""
                    SELECT t.assistant_message_id FROM t_chat_task t
                    JOIN t_chat_task current ON current.id=? AND current.user_id=t.user_id AND current.conversation_id=t.conversation_id AND current.status='RUNNING'
                    JOIN t_message q ON q.id=t.user_message_id AND q.user_id=t.user_id AND q.conversation_id=t.conversation_id AND q.deleted=0 AND q.role='user'
                    JOIN t_message a ON a.id=t.assistant_message_id AND a.user_id=t.user_id AND a.conversation_id=t.conversation_id AND a.deleted=0 AND a.role='assistant'
                    WHERE t.id=? AND t.user_id=? AND t.conversation_id=? AND t.status='SUCCESS'
                      AND q.content<>'' AND a.content<>'' AND (t.create_time,t.id)<(current.create_time,current.id)
                    """, String.class, currentTaskId, throughTaskId, userId, conversationId);
            if (target.size() != 1) return false;
            var previous = jdbc.query("SELECT last_task_id,version FROM t_conversation_summary WHERE user_id=? AND conversation_id=? AND deleted=0 FOR UPDATE",
                    (rs, row) -> new Summary(null, rs.getString(1), rs.getLong(2)), userId, conversationId);
            if (previous.isEmpty()) {
                if (expectedVersion != 0) return false;
                return jdbc.update("""
                        INSERT INTO t_conversation_summary(id,conversation_id,user_id,last_message_id,last_task_id,version,content,deleted)
                        VALUES (?,?,?,?,?,1,?,0)
                        """, IdUtil.getSnowflakeNextIdStr(), conversationId, userId, target.get(0), throughTaskId, content) == 1;
            }
            var old = previous.get(0);
            if (old.version() != expectedVersion) return false;
            if (old.throughTaskId() != null) {
                Boolean later = jdbc.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM t_chat_task old JOIN t_chat_task next
                          ON old.user_id=next.user_id AND old.conversation_id=next.conversation_id
                          WHERE old.id=? AND next.id=? AND old.user_id=? AND old.conversation_id=?
                            AND (old.create_time,old.id)<(next.create_time,next.id))
                        """, Boolean.class, old.throughTaskId(), throughTaskId, userId, conversationId);
                if (!Boolean.TRUE.equals(later)) return false;
            }
            return jdbc.update("""
                    UPDATE t_conversation_summary SET last_message_id=?,last_task_id=?,content=?,version=version+1,update_time=CURRENT_TIMESTAMP
                    WHERE user_id=? AND conversation_id=? AND deleted=0 AND version=?
                    """, target.get(0), throughTaskId, content, userId, conversationId, expectedVersion) == 1;
        }));
    }

    public record Turn(String taskId, String question, String answer) { }
    public record Summary(String content, String throughTaskId, long version) { }
    public record History(List<Turn> turns, Summary summary, List<Turn> olderTurns, boolean hasMoreOlder) { }
}
