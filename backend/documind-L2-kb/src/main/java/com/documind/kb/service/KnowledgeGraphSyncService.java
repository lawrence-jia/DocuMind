/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.documind.kb.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.kb.dao.entity.KnowledgeChunkDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.repository.graph.GraphFileSource;
import com.documind.repository.graph.LightRagClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** 提交后同步完整文档；不能装饰也用于人工单块新增的 indexDocumentChunks。 */
@Slf4j
@Service
public class KnowledgeGraphSyncService {
    private final ObjectProvider<LightRagClient> clientProvider;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeChunkMapper chunkMapper;
    private final Executor executor;

    public KnowledgeGraphSyncService(ObjectProvider<LightRagClient> clientProvider,
                                     KnowledgeDocumentMapper documentMapper,
                                     KnowledgeBaseMapper knowledgeBaseMapper,
                                     KnowledgeChunkMapper chunkMapper,
                                     @Qualifier("kbGraphSyncExecutor") Executor executor) {
        this.clientProvider = clientProvider;
        this.documentMapper = documentMapper;
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.chunkMapper = chunkMapper;
        this.executor = executor;
    }

    /**
     * 整文发布后的同步钩子，亦供已有文档显式回填。不重新解析或生成向量。
     * 有事务时仅在提交后投递；无事务时直接投递，读取和网络调用均在工作线程执行。
     */
    public void syncDocument(String docId) {
        if (docId == null || docId.isBlank()) return;
        afterCommit("docId=" + docId, client -> replaceDocument(client, docId));
    }

    public void deleteDocument(String docId) {
        if (docId == null || docId.isBlank()) return;
        afterCommit("docId=" + docId, client -> client.deleteByDoc(docId));
    }

    public void deleteCollection(String collectionName) {
        if (collectionName == null || collectionName.isBlank()) return;
        afterCommit("collection=" + collectionName, client -> client.deleteByCollection(collectionName));
    }

    private void replaceDocument(LightRagClient client, String docId) {
        // 延后读取已提交的当前正文，避免把事务中的临时删除或未发布版本送入远端。
        // Mapper 的 @TableLogic 自动排除已删除文档、知识库与分块。
        var document = documentMapper.selectById(docId);
        var kb = document == null ? null : knowledgeBaseMapper.selectById(document.getKbId());
        String content = "";
        if (kb != null && Integer.valueOf(1).equals(document.getEnabled())) {
            if (kb.getCollectionName() == null || kb.getCollectionName().isBlank()) {
                throw new IllegalStateException("知识库缺少 Collection，无法同步图谱");
            }
            content = chunkMapper.selectList(Wrappers.lambdaQuery(KnowledgeChunkDO.class)
                            .eq(KnowledgeChunkDO::getDocId, docId)
                            .eq(KnowledgeChunkDO::getKbId, document.getKbId())
                            .eq(KnowledgeChunkDO::getEnabled, 1)
                            .orderByAsc(KnowledgeChunkDO::getChunkIndex, KnowledgeChunkDO::getId))
                    .stream().filter(chunk -> !"parent_text".equals(chunk.getChunkType())).map(KnowledgeChunkDO::getContent)
                    .filter(text -> text != null && !text.isBlank())
                    .collect(Collectors.joining("\n\n"));
        }
        // 完整重建先删除旧图；文档失效/禁用或没有有效正文时只清理，不新增。
        client.deleteByDoc(docId);
        if (!content.isBlank()) {
            client.insertText(content, GraphFileSource.encode(kb.getCollectionName(), docId));
        }
    }

    private void afterCommit(String source, Consumer<LightRagClient> action) {
        try {
            LightRagClient client = clientProvider.getIfAvailable();
            if (client == null) return;
            Runnable submit = () -> {
                try {
                    executor.execute(() -> {
                        try {
                            action.accept(client);
                        } catch (Exception e) {
                            log.warn("图谱同步失败，已跳过 {}", source, e);
                        }
                    });
                } catch (Exception e) {
                    // 有界线程池使用拒绝策略，绝不能回退到业务线程执行 HTTP。
                    log.warn("图谱同步投递失败，已跳过 {}", source, e);
                }
            };
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        submit.run();
                    }
                });
            } else {
                submit.run();
            }
        } catch (Exception e) {
            log.warn("图谱同步未注册，已跳过 {}", source, e);
        }
    }
}
