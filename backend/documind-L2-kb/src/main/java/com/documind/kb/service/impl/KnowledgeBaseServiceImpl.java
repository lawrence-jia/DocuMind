package com.documind.kb.service.impl;
import com.mzt.logapi.starter.annotation.LogRecord;
import com.documind.foundation.constants.BizChangeLogContext;


import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.repository.embedding.EmbeddingModelRegistry;
import org.springframework.dao.DuplicateKeyException;
import com.documind.foundation.mq.producer.MessageQueueProducer;
import com.documind.kb.controller.dto.KnowledgeBaseCreateDTO;
import com.documind.kb.controller.dto.KnowledgeBasePageDTO;
import com.documind.kb.controller.dto.KnowledgeBaseUpdateDTO;
import com.documind.kb.controller.vo.KnowledgeBaseVO;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.mq.event.KnowledgeBaseCleanupEvent;
import com.documind.kb.service.KnowledgeBaseService;
import com.documind.kb.service.KnowledgeGraphSyncService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class KnowledgeBaseServiceImpl implements KnowledgeBaseService {
    @org.springframework.beans.factory.annotation.Autowired private com.documind.kb.ingestion.IngestionPolicy ingestionPolicy;
    private final BizChangeLogContext audit;

    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final MessageQueueProducer messageQueueProducer;

    private final EmbeddingModelRegistry models;
    private final KnowledgeBaseInitializer initializer;
    private final PlatformTransactionManager transactions;
    private final KnowledgeGraphSyncService graphSyncService;

    @Value("knowledge-base-cleanup_topic${unique-name:}")
    private String cleanupTopic;

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @LogRecord(type="KNOWLEDGE_BASE", subType="CREATE", bizNo="{{#_ret}}", success="创建知识库", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public String create(KnowledgeBaseCreateDTO requestParam) {
        String name = normalizeName(requestParam.getName());
        String collection = requestParam.getCollectionName() == null ? "" : requestParam.getCollectionName().trim();
        if (!collection.matches("[a-z0-9][a-z0-9_]{0,63}")) {
            throw new ClientException("Collection 须为 1～64 位小写字母、数字或下划线，首位不能是下划线");
        }
        var model = Boolean.FALSE.equals(requestParam.getVectorEnabled()) && !StringUtils.hasText(requestParam.getEmbeddingModel()) ? null : resolveModel(requestParam.getEmbeddingModel());
        requireUniqueName(name, null);
        if (knowledgeBaseMapper.countReservedCollection(collection) > 0) {
            throw new ClientException("Collection 已使用，删除后也不可复用，请使用新名称");
        }
        KnowledgeBaseDO kb = KnowledgeBaseDO.builder().name(name).collectionName(collection)
                .vectorEnabled(!Boolean.FALSE.equals(requestParam.getVectorEnabled())).keywordEnabled(!Boolean.FALSE.equals(requestParam.getKeywordEnabled())).enrichmentConfig(requestParam.getEnrichmentConfig()==null?null:ingestionPolicy.normalize(requestParam.getEnrichmentConfig())).embeddingModel(model==null?null:model.candidate().getId()).createdBy(UserContext.getUsername())
                .updatedBy(UserContext.getUsername()).deleted(0).initStatus("initializing").nextInitTime(new java.util.Date()).build();
        try {
            // 预检查给出友好提示，数据库唯一约束负责并发竞争的最终判定。
            new TransactionTemplate(transactions)
                    .executeWithoutResult(status -> knowledgeBaseMapper.insert(kb));
        } catch (DuplicateKeyException e) {
            throw new ClientException("知识库名称或 Collection 已存在，Collection 删除后不可复用");
        }
        // 元数据先提交，失败也不会失去外部资源归属；定时扫描会重试初始化。
        initializer.initialize(kb.getId());
        audit.put(kb.getId(), null, kb);
        return kb.getId();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="KNOWLEDGE_BASE", subType="UPDATE", bizNo="{{#kbId}}", success="修改知识库", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void rename(String kbId, KnowledgeBaseUpdateDTO requestParam) {
        KnowledgeBaseDO kb = lockKnowledgeBase(kbId);
        var auditBefore = BeanUtil.copyProperties(kb, KnowledgeBaseDO.class);
        if ("initializing".equals(kb.getInitStatus())) throw new ClientException("知识库正在初始化，请稍后重试");
        if (requestParam.getName() == null && requestParam.getEmbeddingModel() == null && requestParam.getVectorEnabled()==null && requestParam.getKeywordEnabled()==null && requestParam.getEnrichmentConfig()==null) {
            throw new ClientException("请提供需要修改的名称或 Embedding 模型");
        }
        String name = requestParam.getName() == null ? kb.getName() : normalizeName(requestParam.getName());
        requireUniqueName(name, kbId);
        if (requestParam.getEmbeddingModel() != null) {
            var selected = resolveModel(requestParam.getEmbeddingModel());
            if (!models.matches(kb.getEmbeddingModel(), selected.candidate())) {
                long running = knowledgeDocumentMapper.selectCount(Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                        .eq(KnowledgeDocumentDO::getKbId, kbId).in(KnowledgeDocumentDO::getStatus, "running","finalizing"));
                if (running > 0 || knowledgeBaseMapper.hasIndexedData(kbId, kb.getCollectionName())) {
                    throw new ClientException("知识库已有分块/向量或正在处理文档，不能更换 Embedding 模型");
                }
            }
            kb.setEmbeddingModel(selected.candidate().getId());
        }
        boolean settings=requestParam.getVectorEnabled()!=null||requestParam.getKeywordEnabled()!=null||requestParam.getEnrichmentConfig()!=null;
        if(settings&&knowledgeDocumentMapper.selectCount(Wrappers.lambdaQuery(KnowledgeDocumentDO.class).eq(KnowledgeDocumentDO::getKbId,kbId).in(KnowledgeDocumentDO::getStatus,"running","finalizing"))>0)throw new ClientException("文档正在处理，暂不能修改处理配置");
        if(requestParam.getVectorEnabled()!=null)kb.setVectorEnabled(requestParam.getVectorEnabled());
        if(requestParam.getKeywordEnabled()!=null)kb.setKeywordEnabled(requestParam.getKeywordEnabled());
        if(requestParam.getEnrichmentConfig()!=null)kb.setEnrichmentConfig(ingestionPolicy.normalize(requestParam.getEnrichmentConfig()));
        if(!Boolean.FALSE.equals(kb.getVectorEnabled())&&!StringUtils.hasText(kb.getEmbeddingModel()))throw new ClientException("向量索引需要配置 Embedding 模型");
        kb.setName(name);
        kb.setUpdatedBy(UserContext.getUsername());
        try { knowledgeBaseMapper.updateById(kb); }
        catch (DuplicateKeyException e) { throw new ClientException("知识库名称已存在"); }
        audit.put(kbId, auditBefore, kb);
    }

    private KnowledgeBaseDO lockKnowledgeBase(String kbId) {
        var kb = knowledgeBaseMapper.selectOne(Wrappers.lambdaQuery(KnowledgeBaseDO.class)
                .eq(KnowledgeBaseDO::getId, kbId).last("FOR UPDATE"));
        if (kb == null) throw new ClientException("知识库不存在");
        return kb;
    }

    private String normalizeName(String value) {
        String name = value == null ? "" : value.trim().replaceAll("\\s+", " ");
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 128) {
            throw new ClientException("知识库名称须为 1～128 个字符");
        }
        return name;
    }

    private EmbeddingModelRegistry.ResolvedModel resolveModel(String value) {
        if (!StringUtils.hasText(value)) throw new ClientException("请选择 Embedding 模型");
        return models.resolve(value);
    }

    private void requireUniqueName(String name, String excludingId) {
        long count = knowledgeBaseMapper.selectCount(Wrappers.lambdaQuery(KnowledgeBaseDO.class)
                .eq(KnowledgeBaseDO::getName, name).ne(excludingId != null, KnowledgeBaseDO::getId, excludingId));
        if (count > 0) throw new ClientException("知识库名称已存在");
    }

    @Override
    @LogRecord(type="KNOWLEDGE_BASE", subType="DELETE", bizNo="{{#kbId}}", success="删除知识库", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void delete(String kbId) {
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(kbId);
        if (kbDO == null || kbDO.getDeleted() != null && kbDO.getDeleted() == 1) {
            throw new ClientException("知识库不存在");
        }

        Long docCount = knowledgeDocumentMapper.selectCount(
                Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                        .eq(KnowledgeDocumentDO::getKbId, kbId)
                        .eq(KnowledgeDocumentDO::getDeleted, 0)
        );
        if (docCount != null && docCount > 0) {
            throw new ClientException("当前知识库下还有文档，请删除文档");
        }

        audit.put(kbId, kbDO, null);
        String operator = UserContext.getUsername();
        KnowledgeBaseCleanupEvent event = KnowledgeBaseCleanupEvent.builder()
                .kbId(kbId)
                .collectionName(kbDO.getCollectionName())
                .operator(operator)
                .build();
        // 事务消息：本地事务软删知识库，提交后由消费者异步回收底层物理资源
        messageQueueProducer.sendInTransaction(
                cleanupTopic,
                kbId,
                "知识库删除清理",
                event,
                arg ->{
                    KnowledgeBaseDO current = lockKnowledgeBase(kbId);
                    if ("initializing".equals(current.getInitStatus())) throw new ClientException("知识库正在初始化，请稍后重试");
                    if (knowledgeDocumentMapper.selectCount(Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                            .eq(KnowledgeDocumentDO::getKbId, kbId)) > 0) {
                        throw new ClientException("当前知识库下还有文档，请删除文档");
                    }
                    current.setUpdatedBy(operator);
                    int rows = knowledgeBaseMapper.deleteById(current);
                    if(rows == 0){
                        throw new ClientException("知识库不存在或已删除");
                    }
                    // 本地删除事务提交后清理共享 LightRAG 中该 Collection 的来源；
                    // 不创建按库实例，不把图谱失败并入向量/对象存储资源清理的重试流程。
                    graphSyncService.deleteCollection(current.getCollectionName());
                }
        );

    }

    @Override
    public KnowledgeBaseVO queryById(String kbId) {
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(kbId);
        if (kbDO == null || kbDO.getDeleted() != null && kbDO.getDeleted() == 1) {
            throw new ClientException("知识库不存在");
        }
        return BeanUtil.toBean(kbDO, KnowledgeBaseVO.class);
    }

    @Override
    public IPage<KnowledgeBaseVO> pageQuery(KnowledgeBasePageDTO requestParam) {
        LambdaQueryWrapper<KnowledgeBaseDO> queryWrapper = Wrappers.lambdaQuery(KnowledgeBaseDO.class)
                .like(StringUtils.hasText(requestParam.getName()), KnowledgeBaseDO::getName, requestParam.getName())
                .eq(KnowledgeBaseDO::getDeleted, 0)
                .orderByDesc(KnowledgeBaseDO::getUpdateTime);

        Page<KnowledgeBaseDO> page = new Page<>(requestParam.getCurrent(), requestParam.getSize());
        IPage<KnowledgeBaseDO> result = knowledgeBaseMapper.selectPage(page, queryWrapper);

        Map<String, Long> docCountMap = new HashMap<>();
        if(CollUtil.isNotEmpty(result.getRecords())){
            List<String> kbIds = result.getRecords().stream()
                    .map(KnowledgeBaseDO::getId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
            if(!kbIds.isEmpty()){
                List<Map<String, Object>> rows = knowledgeDocumentMapper.selectMaps(
                        Wrappers.query(KnowledgeDocumentDO.class)
                                .select("kb_id", "COUNT(1) AS doc_count")
                                .in("kb_id", kbIds)
                                .eq("deleted", 0)
                                .groupBy("kb_id")
                );
                for(Map<String, Object> row: rows){
                    Object kbIdValue = row.get("kb_id");
                    Object countValue = row.get("doc_count");
                    if (kbIdValue == null || countValue == null) {
                        continue;
                    }
                    docCountMap.put(kbIdValue.toString(), ((Number) countValue).longValue());
                }
            }

        }
        return result.convert(each -> {
            KnowledgeBaseVO vo = BeanUtil.toBean(each, KnowledgeBaseVO.class);
            Long docCount = docCountMap.get(each.getId());
            vo.setDocumentCount(docCount != null ? docCount:0L);
            return vo;
        });
    }

}
