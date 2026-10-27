package com.documind.kb.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.exceptions.ServiceException;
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
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.vector.VectorStoreAdmin;
import com.documind.repository.vector.model.VectorSpaceId;
import com.documind.repository.vector.model.VectorSpaceSpec;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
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

    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final MessageQueueProducer messageQueueProducer;
    private final FileStorageService fileStorageService;

    @Autowired(required = false)
    private VectorStoreAdmin vectorStoreAdmin;

    @Value("knowledge-base-cleanup_topic${unique-name:}")
    private String cleanupTopic;

    @Override
    @Transactional
    public String create(KnowledgeBaseCreateDTO requestParam) {
        // replaceAll第一个参数是正则表达式：\s+表示连续的多个空白字符
        String name = requestParam.getName().replaceAll("\\s+", "");
        Long count = knowledgeBaseMapper.selectCount(
                new LambdaQueryWrapper<KnowledgeBaseDO>()
                        .eq(KnowledgeBaseDO::getName, name)
                        .eq(KnowledgeBaseDO::getDeleted, 0)
        );
        if(count > 0){
            throw new ServiceException("知识库名称已经存在" + requestParam.getName());
        }
        Long collectionCount = knowledgeBaseMapper.selectCount(
                new LambdaQueryWrapper<KnowledgeBaseDO>()
                        .eq(KnowledgeBaseDO::getCollectionName, requestParam.getCollectionName())
                        .eq(KnowledgeBaseDO::getDeleted, 0)
        );
        if (collectionCount > 0) {
            throw new ServiceException("Collection 名称已存在：" + requestParam.getCollectionName());
        }

        KnowledgeBaseDO kbDO = KnowledgeBaseDO.builder()
                .name(requestParam.getName())
                .embeddingModel(requestParam.getEmbeddingModel())
                .collectionName(requestParam.getCollectionName())
                .createdBy(UserContext.getUsername())
                .updatedBy(UserContext.getUsername())
                .deleted(0)
                .build();

        knowledgeBaseMapper.insert(kbDO);

        // 在全局知识库桶下建立该知识库的虚拟目录（以 collectionName 命名，写入 0 字节标记占位符）
        fileStorageService.createKnowledgeSpace(requestParam.getCollectionName());

        // 若配置了向量库管理能力，同步初始化该知识库对应的向量空间与 HNSW 索引
        if (vectorStoreAdmin != null) {
            VectorSpaceSpec spaceSpec = VectorSpaceSpec.builder()
                    .spaceId(VectorSpaceId.builder()
                            .logicalName(requestParam.getCollectionName())
                            .build())
                    .remark(requestParam.getName())
                    .build();
            vectorStoreAdmin.ensureVectorSpace(spaceSpec);
        }

        return String.valueOf(kbDO.getId());
    }

    @Override
    public void rename(String kbId, KnowledgeBaseUpdateDTO requestParam) {
        KnowledgeBaseDO kb = knowledgeBaseMapper.selectById(kbId);
        if(kb == null || kb.getDeleted() != null && kb.getDeleted() == 1){
            throw new ClientException("知识库不存在");
        }
        KnowledgeBaseDO before = BeanUtil.copyProperties(kb, KnowledgeBaseDO.class);

        if (!StringUtils.hasText(requestParam.getName())) {
            throw new ClientException("知识库名称不能为空");
        }
        // 名称重复校验（排除当前知识库）
        String name = requestParam.getName().replaceAll("\\s+", "");
        Long count = knowledgeBaseMapper.selectCount(
                Wrappers.lambdaQuery(KnowledgeBaseDO.class)
                        .eq(KnowledgeBaseDO::getName, name)
                        .ne(KnowledgeBaseDO::getId, kbId)
                        .eq(KnowledgeBaseDO::getDeleted, 0)
        );
        if (count > 0) {
            throw new ServiceException("知识库名称已存在：" + requestParam.getName());
        }

        kb.setName(requestParam.getName());
        kb.setUpdatedBy(UserContext.getUsername());
        knowledgeBaseMapper.updateById(kb);
        log.info("成功重命名知识库, kbId={}, newName={}", kbId, requestParam.getName());
    }

    @Override
    public void delete(String kbId) {
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(kbId);
        if (kbDO == null || kbDO.getDeleted() != null && kbDO.getDeleted() == 1) {
            throw new ClientException("知识库不存在");
        }
        KnowledgeBaseDO before = BeanUtil.copyProperties(kbDO, KnowledgeBaseDO.class);

        Long docCount = knowledgeDocumentMapper.selectCount(
                Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                        .eq(KnowledgeDocumentDO::getKbId, kbId)
                        .eq(KnowledgeDocumentDO::getDeleted, 0)
        );
        if (docCount != null && docCount > 0) {
            throw new ClientException("当前知识库下还有文档，请删除文档");
        }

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
                    kbDO.setUpdatedBy(operator);
                    int rows  = knowledgeBaseMapper.deleteById(kbDO);
                    if(rows == 0){
                        throw new ClientException("知识库不存在或已删除");
                    }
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
