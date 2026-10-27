package com.documind.kb.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.SecureUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.doc.parser.TextCleanupUtil;
import com.documind.doc.parser.TikaDocumentParser;
import com.documind.foundation.context.UserContext;
import com.documind.repository.embedding.ChunkEmbeddingService;
import com.documind.repository.vector.config.RagVectorProperties;
import com.documind.repository.vector.model.VectorChunk;
import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.foundation.mq.producer.MessageQueueProducer;
import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.kb.controller.dto.KnowledgeDocumentPageRequest;
import com.documind.kb.controller.dto.KnowledgeDocumentUpdateRequest;
import com.documind.kb.controller.dto.KnowledgeDocumentUploadDTO;
import com.documind.kb.controller.vo.KnowledgeDocumentChunkLogVO;
import com.documind.kb.controller.vo.KnowledgeDocumentSearchVO;
import com.documind.kb.controller.vo.KnowledgeDocumentVO;
import com.documind.kb.dao.entity.*;
import com.documind.kb.dao.mapper.*;
import com.documind.kb.enums.DocumentStatus;
import com.documind.kb.enums.ProcessMode;
import com.documind.kb.enums.SourceType;
import com.documind.kb.mq.event.KnowledgeDocumentChunkEvent;
import com.documind.kb.schedule.CronScheduleHelper;
import com.documind.kb.service.KnowledgeChunkService;
import com.documind.kb.service.KnowledgeDocumentService;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.storage.dto.StoredFileDTO;
import com.documind.repository.storage.fetcher.RemoteFileFetcher;
import com.documind.repository.vector.VectorStoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 知识库文档服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentServiceImpl implements KnowledgeDocumentService {

    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeChunkMapper chunkMapper;
    private final KnowledgeDocumentChunkLogMapper chunkLogMapper;
    private final KnowledgeDocumentScheduleMapper scheduleMapper;
    private final KnowledgeScheduleProperties knowledgeScheduleProperties;
    private final FileStorageService fileStorageService;
    private final RemoteFileFetcher remoteFileFetcher;
    private final MessageQueueProducer messageQueueProducer;
    private final KnowledgeChunkService chunkService;
    private final TikaDocumentParser tikaDocumentParser;
    private final ChunkEmbeddingService chunkEmbeddingService;

    @Autowired(required = false)
    private RagVectorProperties ragVectorProperties;

    @Autowired(required = false)
    private VectorStoreService vectorStoreService;

    @Value("knowledge-document-chunk_topic${unique-name:}")
    private String chunkTopic;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeDocumentVO upload(String kbId, KnowledgeDocumentUploadDTO requestParam, MultipartFile file) {
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(kbId);
        Assert.notNull(kbDO, () -> new ClientException("知识库不存在"));

        SourceType sourceType = SourceType.valueOf(requestParam.getSourceType().toUpperCase());
        validateSourceAndSchedule(sourceType, requestParam);

        StoredFileDTO stored = resolveStoredFile(kbDO.getCollectionName(), sourceType, requestParam.getSourceLocation(), file);

        String processMode = StringUtils.hasText(requestParam.getProcessMode())
                ? requestParam.getProcessMode()
                : ProcessMode.CHUNK.getValue();

        String rawType = stored.getDetectedType();
        String normalizedFileType = normalizeFileType(stored.getOriginalFilename(), rawType);

        KnowledgeDocumentDO documentDO = KnowledgeDocumentDO.builder()
                .kbId(kbId)
                .docName(stored.getOriginalFilename())
                .enabled(1)
                .chunkCount(0)
                .fileUrl(stored.getUrl())
                .fileType(normalizedFileType)
                .fileSize(stored.getSize())
                .status(DocumentStatus.PENDING.getCode())
                .sourceType(sourceType.name().toLowerCase())
                .sourceLocation(SourceType.URL == sourceType ? StrUtil.trimToNull(requestParam.getSourceLocation()) : null)
                .scheduleEnabled(isScheduleEnabled(sourceType, requestParam) ? 1 : 0)
                .scheduleCron(isScheduleEnabled(sourceType, requestParam) ? StrUtil.trimToNull(requestParam.getScheduleCron()) : null)
                .processMode(processMode)
                .chunkStrategy(requestParam.getChunkStrategy())
                .chunkConfig(requestParam.getChunkConfig())
                .pipelineId(requestParam.getPipelineId())
                .createdBy(UserContext.getUsername())
                .updatedBy(UserContext.getUsername())
                .build();

        documentMapper.insert(documentDO);

        // 如果开启了定时刷新，记录调度任务并计算首次执行时间
        if (isScheduleEnabled(sourceType, requestParam)) {
            Date nextRun = CronScheduleHelper.nextRunTime(documentDO.getScheduleCron(), new Date());
            KnowledgeDocumentScheduleDO scheduleDO = KnowledgeDocumentScheduleDO.builder()
                    .docId(documentDO.getId())
                    .kbId(kbId)
                    .cronExpr(documentDO.getScheduleCron())
                    .enabled(1)
                    .nextRunTime(nextRun)
                    .build();
            scheduleMapper.insert(scheduleDO);
        }

        log.info("文档上传成功，docId={}, docName={}, kbId={}", documentDO.getId(), documentDO.getDocName(), kbId);
        return toVO(documentDO);
    }

    @Override
    public void startChunk(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        if (!Integer.valueOf(1).equals(documentDO.getEnabled())) {
            throw new ClientException("文档未启用，暂不支持分块操作");
        }

        KnowledgeDocumentChunkEvent event = KnowledgeDocumentChunkEvent.builder()
                .docId(docId)
                .kbId(documentDO.getKbId())
                .operator(UserContext.getUsername())
                .build();

        messageQueueProducer.sendInTransaction(
                chunkTopic,
                docId,
                "文档分块",
                event,
                arg -> {
                    int updated = documentMapper.update(
                            new LambdaUpdateWrapper<KnowledgeDocumentDO>()
                                    .set(KnowledgeDocumentDO::getStatus, DocumentStatus.RUNNING.getCode())
                                    .set(KnowledgeDocumentDO::getUpdatedBy, event.getOperator())
                                    .set(KnowledgeDocumentDO::getUpdateTime, new Date())
                                    .eq(KnowledgeDocumentDO::getId, docId)
                                    .ne(KnowledgeDocumentDO::getStatus, DocumentStatus.RUNNING.getCode())
                    );
                    if (updated == 0) {
                        throw new ClientException("文档分块操作正在进行中，请稍后再试");
                    }
                }
        );
        log.info("文档分块任务已发送至 MQ, docId={}", docId);
    }

    @Override
    public void executeChunk(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        if (documentDO == null) {
            log.warn("文档不存在，跳过分块任务, docId={}", docId);
            return;
        }

        long totalStartTime = System.currentTimeMillis();
        KnowledgeDocumentChunkLogDO chunkLog = KnowledgeDocumentChunkLogDO.builder()
                .docId(docId)
                .status(DocumentStatus.RUNNING.getCode())
                .processMode(documentDO.getProcessMode())
                .chunkStrategy(documentDO.getChunkStrategy())
                .startTime(new Date())
                .build();
        chunkLogMapper.insert(chunkLog);

        try {
            // 1. 读取原始文件内容
            long extractStart = System.currentTimeMillis();
            String fullText = readContentAsString(documentDO);
            long extractDuration = System.currentTimeMillis() - extractStart;

            // 2. 清理历史切片
            chunkService.deleteByDocId(docId);
            KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(documentDO.getKbId());
            if (kbDO != null && kbDO.getCollectionName() != null && vectorStoreService != null) {
                vectorStoreService.deleteDocumentVectors(kbDO.getCollectionName(), docId);
            }

            // 3. 执行切块（段落切分 + 长度保护）
            long chunkStart = System.currentTimeMillis();
            List<String> textChunks = splitIntoChunks(fullText, 500, 50);
            long chunkDuration = System.currentTimeMillis() - chunkStart;

            // 4. 持久化切片到关系数据库 (t_knowledge_chunk)
            long persistStart = System.currentTimeMillis();
            int index = 0;
            List<ChunkEmbeddingService.ChunkItem> chunkItemsToEmbed = new ArrayList<>();
            for (String chunkText : textChunks) {
                String cleanChunk = TextCleanupUtil.cleanup(chunkText);
                if (cleanChunk.isEmpty()) {
                    continue;
                }
                KnowledgeChunkDO chunkDO = KnowledgeChunkDO.builder()
                        .kbId(documentDO.getKbId())
                        .docId(docId)
                        .chunkIndex(index++)
                        .content(cleanChunk)
                        .contentHash(SecureUtil.sha256(cleanChunk))
                        .charCount(cleanChunk.length())
                        .tokenCount(Math.max(1, cleanChunk.length() / 2))
                        .enabled(1)
                        .createdBy(documentDO.getCreatedBy())
                        .updatedBy(documentDO.getUpdatedBy())
                        .build();
                chunkMapper.insert(chunkDO);

                // 收集用于向量化计算的 Item
                chunkItemsToEmbed.add(new ChunkEmbeddingService.ChunkItem(
                        chunkDO.getId(),
                        chunkDO.getChunkIndex(),
                        chunkDO.getContent(),
                        Map.of(
                                "kb_id", documentDO.getKbId(),
                                "doc_id", docId,
                                "doc_name", documentDO.getDocName(),
                                "chunk_index", chunkDO.getChunkIndex()
                        )
                ));
            }
            long persistDuration = System.currentTimeMillis() - persistStart;

            // 5. 向量化计算与写入向量数据库 (t_knowledge_vector)
            long embedStart = System.currentTimeMillis();
            if (vectorStoreService != null && kbDO != null && kbDO.getCollectionName() != null && !chunkItemsToEmbed.isEmpty()) {
                int expectedDim = ragVectorProperties != null ? ragVectorProperties.getDimension() : 1536;
                String embeddingModel = kbDO.getEmbeddingModel();
                log.info("开始计算切片向量，docId={}, chunkCount={}, model={}, expectedDim={}",
                        docId, chunkItemsToEmbed.size(), embeddingModel, expectedDim);

                List<VectorChunk> vectorChunks = chunkEmbeddingService.embedChunks(
                        chunkItemsToEmbed, embeddingModel, expectedDim);

                vectorStoreService.indexDocumentChunks(kbDO.getCollectionName(), docId, vectorChunks);
                log.info("写入向量数据库成功，collectionName={}, docId={}, vectorCount={}",
                        kbDO.getCollectionName(), docId, vectorChunks.size());
            }
            long embedDuration = System.currentTimeMillis() - embedStart;

            // 6. 更新文档与日志状态
            documentMapper.update(new LambdaUpdateWrapper<KnowledgeDocumentDO>()
                    .set(KnowledgeDocumentDO::getStatus, DocumentStatus.SUCCESS.getCode())
                    .set(KnowledgeDocumentDO::getChunkCount, textChunks.size())
                    .set(KnowledgeDocumentDO::getUpdateTime, new Date())
                    .eq(KnowledgeDocumentDO::getId, docId));

            long totalDuration = System.currentTimeMillis() - totalStartTime;
            chunkLog.setStatus(DocumentStatus.SUCCESS.getCode());
            chunkLog.setChunkCount(textChunks.size());
            chunkLog.setExtractDuration(extractDuration);
            chunkLog.setChunkDuration(chunkDuration);
            chunkLog.setPersistDuration(persistDuration);
            chunkLog.setEmbedDuration(embedDuration);
            chunkLog.setTotalDuration(totalDuration);
            chunkLog.setEndTime(new Date());
            chunkLogMapper.updateById(chunkLog);

            log.info("文档分块与向量化处理全部完成，docId={}, 生成切片数={}", docId, textChunks.size());
        } catch (Exception e) {
            log.error("文档分块失败，docId={}", docId, e);
            documentMapper.update(new LambdaUpdateWrapper<KnowledgeDocumentDO>()
                    .set(KnowledgeDocumentDO::getStatus, DocumentStatus.FAILED.getCode())
                    .set(KnowledgeDocumentDO::getUpdateTime, new Date())
                    .eq(KnowledgeDocumentDO::getId, docId));

            chunkLog.setStatus(DocumentStatus.FAILED.getCode());
            chunkLog.setErrorMessage(e.getMessage());
            chunkLog.setEndTime(new Date());
            chunkLog.setTotalDuration(System.currentTimeMillis() - totalStartTime);
            chunkLogMapper.updateById(chunkLog);
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void delete(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        documentMapper.deleteById(docId);
        chunkService.deleteByDocId(docId);

        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(documentDO.getKbId());
        if (kbDO != null && kbDO.getCollectionName() != null && vectorStoreService != null) {
            vectorStoreService.deleteDocumentVectors(kbDO.getCollectionName(), docId);
        }

        // 删除关联的调度配置
        scheduleMapper.delete(new LambdaQueryWrapper<KnowledgeDocumentScheduleDO>()
                .eq(KnowledgeDocumentScheduleDO::getDocId, docId));

        // 物理清理：彻底删除 RustFS/S3 对象存储中的原始物理文件
        deleteStoredFileQuietly(documentDO);

        log.info("删除文档成功，docId={}, kbId={}", docId, documentDO.getKbId());
    }

    private void deleteStoredFileQuietly(KnowledgeDocumentDO documentDO) {
        if (documentDO == null || !StringUtils.hasText(documentDO.getFileUrl())) {
            return;
        }
        try {
            fileStorageService.deleteByUrl(documentDO.getFileUrl());
            log.info("物理删除对象存储中的文件成功, docId={}, fileUrl={}", documentDO.getId(), documentDO.getFileUrl());
        } catch (Exception e) {
            log.warn("物理删除对象存储文件失败（静默降级）, docId={}, fileUrl={}", documentDO.getId(), documentDO.getFileUrl(), e);
        }
    }

    @Override
    public KnowledgeDocumentVO get(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));
        return toVO(documentDO);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void update(String docId, KnowledgeDocumentUpdateRequest requestParam) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        KnowledgeDocumentDO update = KnowledgeDocumentDO.builder()
                .id(docId)
                .docName(requestParam.getDocName())
                .chunkStrategy(requestParam.getChunkStrategy())
                .chunkConfig(requestParam.getChunkConfig())
                .sourceLocation(requestParam.getSourceLocation())
                .scheduleEnabled(requestParam.getScheduleEnabled())
                .scheduleCron(requestParam.getScheduleCron())
                .updatedBy(UserContext.getUsername())
                .build();
        documentMapper.updateById(update);
        log.info("更新文档信息成功，docId={}", docId);
    }

    @Override
    public IPage<KnowledgeDocumentVO> page(String kbId, KnowledgeDocumentPageRequest requestParam) {
        LambdaQueryWrapper<KnowledgeDocumentDO> queryWrapper = new LambdaQueryWrapper<KnowledgeDocumentDO>()
                .eq(KnowledgeDocumentDO::getKbId, kbId)
                .eq(StringUtils.hasText(requestParam.getStatus()), KnowledgeDocumentDO::getStatus, requestParam.getStatus())
                .like(StringUtils.hasText(requestParam.getKeyword()), KnowledgeDocumentDO::getDocName, requestParam.getKeyword())
                .orderByDesc(KnowledgeDocumentDO::getCreateTime);

        Page<KnowledgeDocumentDO> page = new Page<>(requestParam.getCurrent(), requestParam.getSize());
        IPage<KnowledgeDocumentDO> result = documentMapper.selectPage(page, queryWrapper);
        return result.convert(this::toVO);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void enable(String docId, boolean enabled) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        int targetEnabled = enabled ? 1 : 0;
        documentMapper.update(new LambdaUpdateWrapper<KnowledgeDocumentDO>()
                .set(KnowledgeDocumentDO::getEnabled, targetEnabled)
                .set(KnowledgeDocumentDO::getUpdatedBy, UserContext.getUsername())
                .eq(KnowledgeDocumentDO::getId, docId));

        chunkService.updateEnabledByDocId(docId, documentDO.getKbId(), enabled);
        log.info("{} 文档成功，docId={}", enabled ? "启用" : "禁用", docId);
    }

    @Override
    public List<KnowledgeDocumentSearchVO> search(String keyword, int limit) {
        if (!StringUtils.hasText(keyword)) {
            return List.of();
        }
        List<KnowledgeDocumentDO> list = documentMapper.selectList(
                new LambdaQueryWrapper<KnowledgeDocumentDO>()
                        .like(KnowledgeDocumentDO::getDocName, keyword)
                        .eq(KnowledgeDocumentDO::getEnabled, 1)
                        .last("LIMIT " + Math.max(1, limit))
        );

        if (list.isEmpty()) {
            return List.of();
        }

        Set<String> kbIds = new HashSet<>();
        for (KnowledgeDocumentDO doc : list) {
            kbIds.add(doc.getKbId());
        }
        Map<String, String> kbNameMap = new HashMap<>();
        if (!kbIds.isEmpty()) {
            List<KnowledgeBaseDO> kbs = knowledgeBaseMapper.selectBatchIds(kbIds);
            for (KnowledgeBaseDO kb : kbs) {
                kbNameMap.put(kb.getId(), kb.getName());
            }
        }

        List<KnowledgeDocumentSearchVO> vos = new ArrayList<>(list.size());
        for (KnowledgeDocumentDO doc : list) {
            KnowledgeDocumentSearchVO vo = new KnowledgeDocumentSearchVO();
            vo.setId(doc.getId());
            vo.setKbId(doc.getKbId());
            vo.setDocName(doc.getDocName());
            vo.setKbName(kbNameMap.get(doc.getKbId()));
            vos.add(vo);
        }
        return vos;
    }

    @Override
    public IPage<KnowledgeDocumentChunkLogVO> getChunkLogs(String docId, Page<KnowledgeDocumentChunkLogVO> page) {
        Page<KnowledgeDocumentChunkLogDO> doPage = new Page<>(page.getCurrent(), page.getSize());
        IPage<KnowledgeDocumentChunkLogDO> result = chunkLogMapper.selectPage(
                doPage,
                new LambdaQueryWrapper<KnowledgeDocumentChunkLogDO>()
                        .eq(KnowledgeDocumentChunkLogDO::getDocId, docId)
                        .orderByDesc(KnowledgeDocumentChunkLogDO::getCreateTime)
        );
        return result.convert(each -> BeanUtil.toBean(each, KnowledgeDocumentChunkLogVO.class));
    }

    @Override
    public String preview(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));
        return readContentAsString(documentDO);
    }

    // ==================== 私有辅助方法 ====================

    private String readContentAsString(KnowledgeDocumentDO documentDO) {
        try (InputStream is = fileStorageService.openStream(documentDO.getFileUrl())) {
            return tikaDocumentParser.parse(is, documentDO.getDocName());
        } catch (Exception e) {
            log.error("读取并解析文档内容失败, docId={}", documentDO.getId(), e);
            throw new ServiceException("读取并解析文档内容失败: " + e.getMessage());
        }
    }

    private List<String> splitIntoChunks(String text, int targetChunkSize, int overlap) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> chunks = new ArrayList<>();
        String[] paragraphs = text.split("\n\n+");
        StringBuilder currentChunk = new StringBuilder();

        for (String para : paragraphs) {
            String trimmed = para.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (currentChunk.length() + trimmed.length() > targetChunkSize && currentChunk.length() > 0) {
                chunks.add(currentChunk.toString().trim());
                currentChunk = new StringBuilder();
            }
            if (currentChunk.length() > 0) {
                currentChunk.append("\n\n");
            }
            currentChunk.append(trimmed);
        }
        if (currentChunk.length() > 0) {
            chunks.add(currentChunk.toString().trim());
        }
        return chunks.isEmpty() ? List.of(text.trim()) : chunks;
    }

    private StoredFileDTO resolveStoredFile(String bucketName, SourceType sourceType, String sourceLocation, MultipartFile file) {
        if (SourceType.FILE == sourceType) {
            Assert.notNull(file, () -> new ClientException("上传文件不能为空"));
            return fileStorageService.upload(bucketName, file);
        }
        return remoteFileFetcher.fetchAndStore(bucketName, sourceLocation);
    }

    private void validateSourceAndSchedule(SourceType sourceType, KnowledgeDocumentUploadDTO requestParam) {
        String sourceLocation = StrUtil.trimToNull(requestParam.getSourceLocation());
        if (SourceType.URL == sourceType && !StringUtils.hasText(sourceLocation)) {
            throw new ClientException("来源地址不能为空");
        }
        if (!isScheduleEnabled(sourceType, requestParam)) {
            return;
        }
        String scheduleCron = StrUtil.trimToNull(requestParam.getScheduleCron());
        if (!StringUtils.hasText(scheduleCron)) {
            throw new ClientException("定时表达式不能为空");
        }
        try {
            if (CronScheduleHelper.isIntervalLessThan(scheduleCron, new Date(), knowledgeScheduleProperties.getMinIntervalSeconds())) {
                throw new ClientException("定时周期不能小于 " + knowledgeScheduleProperties.getMinIntervalSeconds() + " 秒");
            }
        } catch (IllegalArgumentException e) {
            throw new ClientException("定时表达式不合法");
        }
    }

    private boolean isScheduleEnabled(SourceType sourceType, KnowledgeDocumentUploadDTO requestParam) {
        return SourceType.URL == sourceType && Boolean.TRUE.equals(requestParam.getScheduleEnabled());
    }

    private String normalizeFileType(String filename, String rawType) {
        if (StringUtils.hasText(filename) && filename.contains(".")) {
            String ext = filename.substring(filename.lastIndexOf(".") + 1).toLowerCase();
            if (ext.length() <= 16) {
                return ext;
            }
        }
        if (rawType != null) {
            String cleaned = rawType.split(";")[0].trim().toLowerCase();
            return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
        }
        return "unknown";
    }

    private KnowledgeDocumentVO toVO(KnowledgeDocumentDO documentDO) {
        return BeanUtil.toBean(documentDO, KnowledgeDocumentVO.class);
    }
}
