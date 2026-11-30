package com.documind.kb.mq;

import com.documind.foundation.mq.producer.DelegatingTransactionListener;
import com.documind.foundation.mq.producer.TransactionChecker;
import com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper;
import com.documind.kb.mq.event.KnowledgeDocumentChunkEvent;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.util.Objects;

/** 任务记录与启动状态在同一事务提交；此记录证明提交成功，与任务后来成功/失败无关。 */
@Component
@RequiredArgsConstructor
public class KnowledgeDocumentChunkTransactionChecker implements TransactionChecker<KnowledgeDocumentChunkEvent> {
    private final KnowledgeDocumentChunkLogMapper taskMapper;
    private final DelegatingTransactionListener transactionListener;
    @Value("knowledge-document-chunk_topic${unique-name:}")
    private String chunkTopic;

    @PostConstruct
    public void init() { transactionListener.registerChecker(chunkTopic, this); }
    @Override
    public Class<KnowledgeDocumentChunkEvent> bodyType() { return KnowledgeDocumentChunkEvent.class; }
    @Override
    public boolean check(KnowledgeDocumentChunkEvent event) {
        if (event.getTaskId() == null || event.getTaskVersion() == null) return false;
        var task = taskMapper.selectById(event.getTaskId());
        return task != null && Objects.equals(task.getDocId(), event.getDocId())
                && Objects.equals(task.getTaskVersion(), event.getTaskVersion());
    }
}
