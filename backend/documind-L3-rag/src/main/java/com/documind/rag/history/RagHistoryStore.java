package com.documind.rag.history;

import com.documind.rag.dao.RagIds;
import com.documind.foundation.exceptions.ClientException;
import com.documind.rag.dao.mapper.RagHistoryMapper;
import com.documind.rag.dao.mapper.RagHistoryMapper.SummaryWrite;
import com.documind.rag.dao.mapper.RagHistoryMapper.TaskScope;
import com.documind.rag.dao.mapper.RagHistoryMapper.TurnQuery;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Service
public class RagHistoryStore {
    private final RagIds ragIds;
    private final RagHistoryMapper historyMapper;
    private final TransactionTemplate transactions;

    public RagHistoryStore(RagHistoryMapper historyMapper, PlatformTransactionManager transactionManager, RagIds ragIds) {
        this.ragIds = ragIds;
        this.historyMapper = historyMapper;
        transactions = new TransactionTemplate(transactionManager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public History load(String userId, String conversationId, String currentTaskId, int limit) {
        return loadInternal(userId, conversationId, currentTaskId, limit, false);
    }

    /** 加载包含已完成当前轮次的会话历史，供回合结束后的异步摘要使用。 */
    public History loadForSummary(String userId, String conversationId, String currentTaskId, int limit) {
        return loadInternal(userId, conversationId, currentTaskId, limit, true);
    }

    private History loadInternal(
            String userId, String conversationId, String currentTaskId, int limit, boolean includeCompletedCurrent) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("历史轮数必须在 1 至 100 之间");
        var scope = new TaskScope(userId, conversationId, currentTaskId);
        boolean accessible = includeCompletedCurrent
                ? historyMapper.hasTask(scope)
                : historyMapper.hasRunningTask(scope);
        if (!accessible) {
            throw new ClientException("会话或任务不存在，或无权访问");
        }
        var stored = historyMapper.selectSummary(scope);
        Summary summary = stored == null ? null : new Summary(stored.content(), stored.throughTaskId(), stored.version());
        String afterTaskId = summary == null ? null : summary.throughTaskId();
        var recent = queryTurns(new TurnQuery(scope, afterTaskId, null, false, limit + 1), includeCompletedCurrent);
        boolean hasOverflow = recent.size() > limit;
        if (hasOverflow) recent.remove(recent.size() - 1);
        Collections.reverse(recent);
        List<Turn> older = new ArrayList<>();
        boolean hasMoreOlder = false;
        if (hasOverflow) {
            older = queryTurns(new TurnQuery(scope, afterTaskId, recent.get(0).taskId(), true, limit + 1), includeCompletedCurrent);
            hasMoreOlder = older.size() > limit;
            if (hasMoreOlder) older.remove(older.size() - 1);
        }
        return new History(List.copyOf(recent), summary, List.copyOf(older), hasMoreOlder);
    }

    private List<Turn> queryTurns(TurnQuery query, boolean includeCompletedCurrent) {
        List<RagHistoryMapper.TurnRow> rows = includeCompletedCurrent
                ? historyMapper.selectTurnsIncludingCurrent(query)
                : historyMapper.selectTurns(query);
        return new ArrayList<>(rows.stream()
                .map(row -> new Turn(row.taskId(), row.user(), row.assistant()))
                .toList());
    }

    public boolean saveSummary(String userId, String conversationId, String currentTaskId, long expectedVersion,
                               String throughTaskId, String content) {
        if (expectedVersion < 0 || content == null || content.isBlank() || content.codePointCount(0, content.length()) > 10_000)
            throw new IllegalArgumentException("摘要内容或版本不合法");
        var scope = new TaskScope(userId, conversationId, currentTaskId);
        return Boolean.TRUE.equals(transactions.execute(status -> {
            if (historyMapper.lockLiveConversation(scope) == null) return false;
            String messageId = historyMapper.selectSummaryTarget(scope, throughTaskId);
            if (messageId == null) return false;
            var old = historyMapper.lockSummary(scope);
            if (old == null) {
                if (expectedVersion != 0) return false;
                return historyMapper.insertSummary(new SummaryWrite(scope, ragIds.nextId(),
                        messageId, throughTaskId, content, expectedVersion)) == 1;
            }
            if (old.version() != expectedVersion) return false;
            if (old.throughTaskId() != null && !historyMapper.isLaterTask(old.throughTaskId(), throughTaskId)) return false;
            return historyMapper.updateSummary(new SummaryWrite(scope, null, messageId, throughTaskId,
                    content, expectedVersion)) == 1;
        }));
    }

    public record Turn(String taskId, String question, String answer) { }
    public record Summary(String content, String throughTaskId, long version) { }
    public record History(List<Turn> turns, Summary summary, List<Turn> olderTurns, boolean hasMoreOlder) { }
}
