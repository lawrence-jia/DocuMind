package com.documind.kb.service.impl;
import com.mzt.logapi.starter.annotation.LogRecord;
import com.documind.foundation.constants.BizChangeLogContext;


import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.IdUtil;
import cn.hutool.crypto.SecureUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.doc.chunk.blockaware.DocumentChunkingService;
import com.documind.doc.parser.TikaDocumentParser;
import com.documind.foundation.context.UserContext;
import com.documind.repository.embedding.ChunkEmbeddingService;
import com.documind.repository.vector.config.RagVectorProperties;
import com.documind.repository.vector.model.VectorChunk;
import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.foundation.mq.producer.MessageQueueProducer;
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
import com.documind.kb.service.KnowledgeChunkService;
import com.documind.kb.service.KnowledgeDocumentService;
import com.documind.kb.service.KnowledgeGraphSyncService;
import com.documind.kb.schedule.KnowledgeFileCleanupService;
import com.documind.kb.schedule.ScheduleStateManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.storage.dto.StoredFileDTO;
import com.documind.repository.storage.fetcher.RemoteFileFetcher;
import com.documind.repository.vector.VectorStoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.util.*;

/**
 * 知识库文档服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentServiceImpl implements KnowledgeDocumentService {
    @org.springframework.beans.factory.annotation.Autowired
    private BizChangeLogContext audit = new BizChangeLogContext(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());

    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeDocumentChunkLogMapper chunkLogMapper;
    private final KnowledgeDocumentScheduleMapper scheduleMapper;
    private final FileStorageService fileStorageService;
    private final RemoteFileFetcher remoteFileFetcher;
    private final MessageQueueProducer messageQueueProducer;
    private final KnowledgeChunkService chunkService;
    private final TikaDocumentParser tikaDocumentParser;
    private final DocumentChunkingService documentChunkingService;
    private final ChunkEmbeddingService chunkEmbeddingService;
    private final KnowledgeDocumentAvailabilityService availabilityService;

    private final KnowledgeDocumentIndexWriter indexWriter;
    private final KnowledgeDocumentTaskService taskService;
    private final RagVectorProperties ragVectorProperties;
    private final VectorStoreService vectorStoreService;
    private final KnowledgeDocumentScheduleService documentScheduleService;
    private final KnowledgeFileCleanupService fileCleanup;
    private final ScheduleStateManager refreshStates;
    private final PlatformTransactionManager transactions;
    private final KnowledgeGraphSyncService graphSyncService;

    @Value("knowledge-document-chunk_topic${unique-name:}")
    private String chunkTopic;

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @LogRecord(type="KNOWLEDGE_DOCUMENT", subType="CREATE", bizNo="{{#_ret.id}}", success="CREATE KNOWLEDGE_DOCUMENT", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public KnowledgeDocumentVO upload(String kbId, KnowledgeDocumentUploadDTO requestParam, MultipartFile file) {
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(kbId);
        Assert.notNull(kbDO, () -> new ClientException("知识库不存在"));

        requireReady(kbDO);

        if (SourceType.fromValue(requestParam.getSourceType()) == null) throw new ClientException("请选择有效的文档来源类型");
        var source = documentScheduleService.normalize(requestParam.getSourceType(), requestParam.getSourceLocation(),
                Boolean.TRUE.equals(requestParam.getScheduleEnabled()) ? 1 : 0, requestParam.getScheduleCron());
        SourceType sourceType = SourceType.fromValue(source.type());

        // 在上传文件之前拒绝错误配置，避免产生无法执行的文档和孤立文件。
        var chunkConfiguration = resolveChunkConfiguration(requestParam.getProcessMode(),
                requestParam.getChunkStrategy(), requestParam.getChunkConfig());
        if (sourceType == SourceType.FILE && (file == null || file.isEmpty())) throw new ClientException("上传文件不能为空");
        String docId = IdUtil.getSnowflakeNextIdStr();
        String key = fileCleanup.stageUpload(docId, kbDO.getCollectionName());
        try {
            StoredFileDTO stored = resolveStoredFile(key, sourceType, source.location(), file);

            String processMode = ProcessMode.CHUNK.getValue();

            String rawType = stored.getDetectedType();
            String normalizedFileType = normalizeFileType(stored.getOriginalFilename(), rawType);

            KnowledgeDocumentDO documentDO = KnowledgeDocumentDO.builder()
                    .id(docId).kbId(kbId)
                    .docName(stored.getOriginalFilename())
                    .enabled(1)
                    .chunkCount(0)
                    .fileUrl(stored.getUrl())
                    .fileType(normalizedFileType)
                    .fileSize(stored.getSize())
                    .status(DocumentStatus.PENDING.getCode())
                    .sourceType(source.type()).sourceLocation(source.location())
                    .scheduleEnabled(source.enabled()).scheduleCron(source.cron())
                    .processMode(processMode)
                    .chunkStrategy(chunkConfiguration.mode().getValue())
                    .chunkConfig(chunkConfiguration.json())
                    .pipelineId(requestParam.getPipelineId())
                    .createdBy(UserContext.getUsername())
                    .updatedBy(UserContext.getUsername())
                    .build();

            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                // 与知识库删除共用行锁，上传期间删除成功则拒绝落库并回收候选文件。
                var current = knowledgeBaseMapper.selectOne(new LambdaQueryWrapper<KnowledgeBaseDO>()
                        .eq(KnowledgeBaseDO::getId, kbId).last("FOR UPDATE"));
                Assert.notNull(current, () -> new ClientException("知识库已删除"));
                requireReady(current);
                documentMapper.insert(documentDO);
                documentScheduleService.sync(null, documentDO);
                fileCleanup.published(docId, docId, key, null);
            });

            audit.put(docId, null, documentDO);
            log.info("文档上传成功，docId={}, docName={}, kbId={}", documentDO.getId(), documentDO.getDocName(), kbId);
            return toVO(documentDO);
        } catch (Exception e) {
            // 即使补偿记账失败，上传前的 staged 记录也会在截止时间后被扫描回收。
            try { fileCleanup.retire(docId, key); }
            catch (Exception cleanupError) { e.addSuppressed(cleanupError); }
            throw e instanceof RuntimeException runtime ? runtime : new ServiceException("上传文件失败: " + e.getMessage());
        }
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @LogRecord(type="KNOWLEDGE_DOCUMENT", subType="PROCESS", bizNo="{{#docId}}", success="PROCESS KNOWLEDGE_DOCUMENT", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void startChunk(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        if (!Integer.valueOf(1).equals(documentDO.getEnabled())) {
            throw new ClientException("文档未启用，暂不支持分块操作");
        }

        // 入队前校验历史配置，错误任务不会先占用 RUNNING 状态。
        resolveChunkConfiguration(documentDO.getProcessMode(), documentDO.getChunkStrategy(), documentDO.getChunkConfig());
        var event = taskService.prepare(docId, UserContext.getUsername());
        messageQueueProducer.sendInTransaction(chunkTopic, event.getTaskId(), "文档分块", event,
                arg -> taskService.accept(event));
        log.info("文档分块任务已提交, docId={}, taskId={}", docId, event.getTaskId());
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean executeChunk(KnowledgeDocumentChunkEvent event) {
        return execute(event, null);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean executeRefresh(KnowledgeDocumentChunkEvent event, StoredFileDTO stored) {
        return execute(event, stored);
    }

    private boolean execute(KnowledgeDocumentChunkEvent event, StoredFileDTO stored) {
        String docId = event.getDocId();
        KnowledgeDocumentChunkLogDO chunkLog = null;
        try {
            var claim = taskService.claim(event);
            if (claim == null) {
                log.info("跳过已处理或失效任务, docId={}, taskId={}", docId, event.getTaskId());
                return false;
            }
            KnowledgeDocumentDO documentDO = claim.document();
            chunkLog = claim.task();
            chunkLog.setStage("validate");
            if (stored != null) {
                // 仅修改本次计算快照；失败时数据库仍指向旧文件。
                documentDO.setFileUrl(stored.getUrl());
                documentDO.setDocName(stored.getOriginalFilename());
                documentDO.setFileType(normalizeFileType(stored.getOriginalFilename(), stored.getDetectedType()));
                documentDO.setFileSize(stored.getSize());
            }
            KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(documentDO.getKbId());
            Assert.notNull(kbDO, () -> new ClientException("知识库不存在"));
            Assert.notBlank(kbDO.getCollectionName(), () -> new ClientException("知识库向量空间未配置"));
            // 定时任务也会直接进入 executeChunk，因此这里必须再次校验历史/执行时配置。
            var configuration = resolveChunkConfiguration(documentDO.getProcessMode(),
                    documentDO.getChunkStrategy(), documentDO.getChunkConfig());
            chunkLog.setProcessMode(ProcessMode.CHUNK.getValue());
            chunkLog.setChunkStrategy(configuration.mode().getValue());
            log.info("执行文档分块, docId={}, strategy={}, config={}", docId,
                    configuration.mode().getValue(), configuration.json());
            String fullText = timedPhase(chunkLog, "extract", () -> readContentAsString(documentDO));
            List<KnowledgeChunkDO> chunks = timedPhase(chunkLog, "chunk", () -> {
                var textChunks = documentChunkingService.split(fullText, configuration.options());
                if (textChunks.isEmpty()) throw new ClientException("文档没有可用于分块的正文，请检查文件内容");
                return prepareChunks(documentDO, textChunks);
            });

            // 在内存中预先分配 ID，使正文和向量使用相同主键；此时不修改任何旧数据。
            var items = chunks.stream().map(chunk -> new ChunkEmbeddingService.ChunkItem(
                    chunk.getId(), chunk.getChunkIndex(), chunk.getContent(), Map.of(
                    "kb_id", documentDO.getKbId(), "doc_id", docId,
                    "doc_name", documentDO.getDocName(), "chunk_index", chunk.getChunkIndex()))).toList();
            List<VectorChunk> vectors = timedPhase(chunkLog, "embed", () -> chunkEmbeddingService.embedChunks(
                    items, kbDO.getEmbeddingModel(), ragVectorProperties.getDimension()));

            // 只有所有向量计算、校验完成后，才进入短事务发布；写入失败会整体回滚。
            final var progress = chunkLog;
            timedPhase(chunkLog, "persist", () -> { indexWriter.replace(documentDO, kbDO, chunks, vectors, progress); return null; });
            log.info("文档分块与向量化处理全部完成，docId={}, 生成切片数={}", docId, chunks.size());
            return true;
        } catch (Exception e) {
            log.error("文档分块失败，不自动重试, docId={}, taskId={}, reason={}", docId, event.getTaskId(), com.documind.kb.schedule.KnowledgeLogSanitizer.sanitize(e.getMessage()));
            return taskService.fail(event, e.getMessage(), chunkLog);
        }
    }

    /** 即使阶段抛异常也留下耗时，随后由失败事务保存诊断信息。 */
    private <T> T timedPhase(KnowledgeDocumentChunkLogDO progress, String stage, java.util.function.Supplier<T> action) {
        progress.setStage(stage);
        taskService.recordProgress(progress);
        long start = System.nanoTime();
        try { return action.get(); }
        finally {
            long elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            switch (stage) {
                case "extract" -> progress.setExtractDuration(elapsed);
                case "chunk" -> progress.setChunkDuration(elapsed);
                case "embed" -> progress.setEmbedDuration(elapsed);
                case "persist" -> progress.setPersistDuration(elapsed);
                default -> throw new IllegalArgumentException(stage);
            }
        }
    }

    private List<KnowledgeChunkDO> prepareChunks(KnowledgeDocumentDO document, List<String> texts) {
        List<KnowledgeChunkDO> chunks = new ArrayList<>(texts.size());
        for (String text : texts) {
            // 文本已由分块器清洗；保留窗口原文，避免再次 trim 改变重叠边界。
            chunks.add(KnowledgeChunkDO.builder()
                    .id(IdUtil.getSnowflakeNextIdStr())
                    .kbId(document.getKbId()).docId(document.getId()).chunkIndex(chunks.size())
                    .content(text).contentHash(SecureUtil.sha256(text))
                    .charCount(text.codePointCount(0, text.length()))
                    .tokenCount(Math.max(1, text.length() / 2)).enabled(1)
                    .createdBy(document.getCreatedBy()).updatedBy(document.getUpdatedBy())
                    .build());
        }
        return chunks;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="KNOWLEDGE_DOCUMENT", subType="DELETE", bizNo="{{#docId}}", success="DELETE KNOWLEDGE_DOCUMENT", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void delete(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectOne(new LambdaQueryWrapper<KnowledgeDocumentDO>()
                .eq(KnowledgeDocumentDO::getId, docId).last("FOR UPDATE"));
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        audit.put(docId, documentDO, null);
        taskService.cancel(docId, "文档已删除");
        refreshStates.cancelDocument(docId);
        documentMapper.deleteById(docId);
        chunkService.deleteByDocId(docId);

        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(documentDO.getKbId());
        if (kbDO != null && kbDO.getCollectionName() != null) {
            vectorStoreService.deleteDocumentVectors(kbDO.getCollectionName(), docId);
        }

        // 删除关联的调度配置
        scheduleMapper.delete(new LambdaQueryWrapper<KnowledgeDocumentScheduleDO>()
                .eq(KnowledgeDocumentScheduleDO::getDocId, docId));

        // 审计日志保留；源文件的删除随数据库事务记账，提交后交给清理任务。
        fileCleanup.retire(docId, documentDO.getFileUrl());
        // 图谱删除在业务事务提交后异步执行；不能挂在整文重建也调用的向量删除接口上。
        graphSyncService.deleteDocument(docId);
        log.info("删除文档成功，docId={}, kbId={}", docId, documentDO.getKbId());
    }

    @Override
    public KnowledgeDocumentVO get(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));
        return toVO(documentDO);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="KNOWLEDGE_DOCUMENT", subType="UPDATE", bizNo="{{#docId}}", success="UPDATE KNOWLEDGE_DOCUMENT", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void update(String docId, KnowledgeDocumentUpdateRequest requestParam) {
        KnowledgeDocumentDO documentDO = documentMapper.selectOne(new LambdaQueryWrapper<KnowledgeDocumentDO>()
                .eq(KnowledgeDocumentDO::getId, docId).last("FOR UPDATE"));
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        if (DocumentStatus.RUNNING.getCode().equals(documentDO.getStatus())) {
            throw new ClientException("文档正在分块处理中，暂不支持修改配置");
        }
        String nextMode = requestParam.getProcessMode() != null ? requestParam.getProcessMode() : documentDO.getProcessMode();
        String nextStrategy = requestParam.getChunkStrategy() != null ? requestParam.getChunkStrategy() : documentDO.getChunkStrategy();
        // 只改名称时沿用旧配置；切换策略且未提供配置时使用新策略默认值。
        String nextConfig = requestParam.getChunkConfig() != null ? requestParam.getChunkConfig()
                : Objects.equals(nextStrategy, documentDO.getChunkStrategy()) ? documentDO.getChunkConfig() : null;
        var chunkConfiguration = resolveChunkConfiguration(nextMode, nextStrategy, nextConfig);

        String name = requestParam.getDocName() == null ? documentDO.getDocName() : requestParam.getDocName().trim();
        if (!StringUtils.hasText(name) || name.codePointCount(0, name.length()) > 256) {
            throw new ClientException("文档名称须为 1～256 个字符");
        }
        // 省略/null 表示保留，空字符串清空可选字段；URL 是必填字段，不能清空。
        var source = documentScheduleService.normalize(documentDO.getSourceType(),
                requestParam.getSourceLocation() == null ? documentDO.getSourceLocation() : requestParam.getSourceLocation(),
                requestParam.getScheduleEnabled() == null ? documentDO.getScheduleEnabled() : requestParam.getScheduleEnabled(),
                requestParam.getScheduleCron() == null ? documentDO.getScheduleCron() : requestParam.getScheduleCron());
        KnowledgeDocumentDO after = BeanUtil.copyProperties(documentDO, KnowledgeDocumentDO.class);
        after.setDocName(name);
        after.setSourceType(source.type()); after.setSourceLocation(source.location());
        after.setScheduleEnabled(source.enabled()); after.setScheduleCron(source.cron());
        after.setChunkStrategy(chunkConfiguration.mode().getValue()); after.setChunkConfig(chunkConfiguration.json());
        after.setProcessMode(ProcessMode.CHUNK.getValue());
        after.setChunkVersion(Objects.requireNonNullElse(documentDO.getChunkVersion(), 0L) + 1);
        // Wrapper 显式写入 null，避免 MyBatis 默认忽略 null 而无法清空 Cron。
        documentMapper.update(new LambdaUpdateWrapper<KnowledgeDocumentDO>()
                .eq(KnowledgeDocumentDO::getId, docId)
                .set(KnowledgeDocumentDO::getDocName, after.getDocName())
                .set(KnowledgeDocumentDO::getProcessMode, after.getProcessMode())
                .set(KnowledgeDocumentDO::getChunkStrategy, after.getChunkStrategy())
                .set(KnowledgeDocumentDO::getChunkConfig, after.getChunkConfig(), "typeHandler=com.documind.foundation.database.JsonbTypeHandler")
                .set(KnowledgeDocumentDO::getSourceType, after.getSourceType())
                .set(KnowledgeDocumentDO::getSourceLocation, after.getSourceLocation())
                .set(KnowledgeDocumentDO::getScheduleEnabled, after.getScheduleEnabled())
                .set(KnowledgeDocumentDO::getScheduleCron, after.getScheduleCron())
                .set(KnowledgeDocumentDO::getChunkVersion, after.getChunkVersion())
                .set(KnowledgeDocumentDO::getUpdatedBy, UserContext.getUsername())
                .set(KnowledgeDocumentDO::getUpdateTime, new Date()));
        documentScheduleService.sync(documentDO, after);
        audit.put(docId, documentDO, after);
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

    /** 文档启停是检索总开关；保留分块个人状态和所有向量，细节集中在可见性服务中。 */
    @Override
    @LogRecord(type="KNOWLEDGE_DOCUMENT", subType="TOGGLE", bizNo="{{#docId}}", success="TOGGLE KNOWLEDGE_DOCUMENT", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void enable(String docId, boolean enabled) {
        var before = documentMapper.selectById(docId);
        availabilityService.setEnabled(docId, enabled);
        audit.put(docId, before, documentMapper.selectById(docId));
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
        Page<KnowledgeDocumentChunkLogDO> doPage = new Page<>(Math.max(1,page.getCurrent()), Math.max(1,Math.min(page.getSize(),100)));
        IPage<KnowledgeDocumentChunkLogDO> result = chunkLogMapper.selectPage(
                doPage,
                new LambdaQueryWrapper<KnowledgeDocumentChunkLogDO>()
                        .eq(KnowledgeDocumentChunkLogDO::getDocId, docId)
                        .orderByDesc(KnowledgeDocumentChunkLogDO::getCreateTime)
                        .orderByDesc(KnowledgeDocumentChunkLogDO::getId)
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
            log.error("读取并解析文档内容失败, docId={}, reason={}", documentDO.getId(), com.documind.kb.schedule.KnowledgeLogSanitizer.sanitize(e.getMessage()));
            throw new ServiceException("读取并解析文档内容失败: " + e.getMessage());
        }
    }

    private DocumentChunkingService.Configuration resolveChunkConfiguration(String mode, String strategy, String config) {
        if (StringUtils.hasText(mode) && !ProcessMode.CHUNK.getValue().equalsIgnoreCase(mode.trim())) {
            // Pipeline 尚未接入知识库执行器，必须明确拒绝，不能保存后静默走直切。
            throw new ClientException("当前知识库仅支持直接分块，暂不支持处理模式: " + mode);
        }
        return documentChunkingService.resolve(strategy, config);
    }

    private void requireReady(KnowledgeBaseDO kb) {
        if (!"ready".equals(kb.getInitStatus())) throw new ClientException("知识库资源尚未初始化完成，请稍后重试");
    }

    private StoredFileDTO resolveStoredFile(String key, SourceType sourceType, String sourceLocation, MultipartFile file) throws java.io.IOException {
        if (SourceType.FILE == sourceType) {
            try (var stream = org.apache.tika.io.TikaInputStream.get(file.getInputStream())) {
                String mime = tikaDocumentParser.detectSupportedType(stream);
                return fileStorageService.uploadAtKey(key, stream, file.getSize(), file.getOriginalFilename(), mime);
            }
        }
        try (var fetched = remoteFileFetcher.fetchIfChanged(sourceLocation, null, null, null, "remote-file");
             var stream = org.apache.tika.io.TikaInputStream.get(fetched.tempFile())) {
            String mime = tikaDocumentParser.detectSupportedType(stream);
            return fileStorageService.uploadAtKey(key, stream, fetched.size(), fetched.fileName(), mime);
        }
    }

    private String normalizeFileType(String filename, String rawType) {
        // fileType 用真实类型派生；docName 保留原始展示文件名，不依赖其扩展名判断内容。
        if (rawType != null && rawType.contains("/")) {
            try {
                String extension = org.apache.tika.mime.MimeTypes.getDefaultMimeTypes()
                        .forName(rawType.split(";")[0].trim()).getExtension();
                if (!extension.isBlank()) return extension.substring(1);
            } catch (org.apache.tika.mime.MimeTypeException e) { throw new ClientException("未知文档 MIME: " + rawType); }
        }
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
