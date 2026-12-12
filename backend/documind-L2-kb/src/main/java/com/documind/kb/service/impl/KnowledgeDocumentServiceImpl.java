package com.documind.kb.service.impl;
import com.mzt.logapi.starter.annotation.LogRecord;
import com.documind.foundation.constants.BizChangeLogContext;


import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.IdUtil;
import com.documind.doc.chunk.blockaware.DocumentChunkingService;
import com.documind.doc.parser.DocumentExtractor;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.database.PageResult;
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
import com.documind.kb.enums.SourceType;
import com.documind.kb.mq.event.KnowledgeDocumentChunkEvent;
import com.documind.kb.service.KnowledgeChunkService;
import com.documind.kb.service.KnowledgeDocumentService;
import com.documind.kb.schedule.KnowledgeFileCleanupService;
import com.documind.kb.schedule.ScheduleStateManager;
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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;

import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static com.documind.kb.service.impl.DocumentSupersession.isPublishedActive;

/**
 * 知识库文档服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentServiceImpl implements KnowledgeDocumentService {
    private static final List<String> REPROCESS_STAGES = List.of("parse", "chunk", "index");

    private final BizChangeLogContext audit;

    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeChunkMapper knowledgeChunkMapper;
    private final KnowledgeDocumentChunkLogMapper chunkLogMapper;
    private final KnowledgeDocumentScheduleMapper scheduleMapper;
    private final FileStorageService fileStorageService;
    private final RemoteFileFetcher remoteFileFetcher;
    private final MessageQueueProducer messageQueueProducer;
    private final KnowledgeChunkService chunkService;
    private final DocumentExtractor documentExtractor;
    private final KnowledgeDocumentExtractionService extractionService;
    private final DocumentConfigFingerprints fingerprints;
    private final DocumentPostprocessingService postprocessing;
    private final ObjectMapper json;
    private final DocumentChunkingService documentChunkingService;
    private final KnowledgeDocumentAvailabilityService availabilityService;
    private final com.documind.kb.dao.mapper.DocumentImageTaskMapper imageTasks;

    private final KnowledgeDocumentIndexWriter indexWriter;
    private final KnowledgeDocumentTaskService taskService;
    private final VectorStoreService vectorStoreService;
    private final KnowledgeDocumentScheduleService documentScheduleService;
    private final KnowledgeFileCleanupService fileCleanup;
    private final ScheduleStateManager refreshStates;

    @Value("knowledge-document-chunk_topic${unique-name:}")
    private String chunkTopic;

    // ==================== 业务流程 1: 文档上传与入库准备 ====================
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @LogRecord(type="KNOWLEDGE_DOCUMENT", subType="CREATE", bizNo="{{#_ret.id}}", success="创建文档", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public KnowledgeDocumentVO upload(String kbId, KnowledgeDocumentUploadDTO requestParam, MultipartFile file) {
        return upload(kbId, requestParam, file, null);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public KnowledgeDocumentVO importFromDataSource(String kbId, String dataSourceId, String url) {
        var request = new KnowledgeDocumentUploadDTO();
        request.setSourceType("url");
        request.setSourceLocation(url);
        return importFromDataSource(kbId, dataSourceId, request);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public KnowledgeDocumentVO importFromDataSource(String kbId, String dataSourceId, KnowledgeDocumentUploadDTO request) {
        if (!"url".equals(request.getSourceType())) throw new ClientException("数据源导入需要 URL");
        return upload(kbId, request, null, dataSourceId);
    }

    private KnowledgeDocumentVO upload(String kbId, KnowledgeDocumentUploadDTO requestParam,
                                       MultipartFile file, String dataSourceId) {
        String operator = dataSourceId == null ? UserContext.getUsername() : "system";
        // 1. 知识库前置校验：确认知识库存在且处于就绪状态
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(kbId);
        Assert.notNull(kbDO, () -> new ClientException("知识库不存在"));

        requireReady(kbDO);

        if (SourceType.fromValue(requestParam.getSourceType()) == null) throw new ClientException("请选择有效的文档来源类型");
        var source = documentScheduleService.normalize(requestParam.getSourceType(), requestParam.getSourceLocation(),
                Boolean.TRUE.equals(requestParam.getScheduleEnabled()) ? 1 : 0, requestParam.getScheduleCron());
        SourceType sourceType = SourceType.fromValue(source.type());

        // 2. 切分配置前置校验：在上传大文件之前拒绝非法参数，避免产生孤立脏数据
        var chunkConfiguration = documentChunkingService.resolve(
                requestParam.getChunkStrategy(), requestParam.getChunkConfig());
        if (sourceType == SourceType.FILE && (file == null || file.isEmpty())) throw new ClientException("上传文件不能为空");
        String parserEngine = documentExtractor.normalizeEngine(requestParam.getParserEngine());
        String parserConfig = documentExtractor.normalizeConfig(requestParam.getParserConfig());
        String family = governanceText(requestParam.getDocFamilyId());
        String supersedes = governanceText(requestParam.getSupersedesDocId());
        String docId = IdUtil.getSnowflakeNextIdStr();
        String key = fileCleanup.stageUpload(docId, kbDO.getCollectionName());
        try {
            // 3. 文件转存：流式写入 S3 / MinIO 对象存储，并探测文件真实类型
            StoredFileDTO stored = resolveStoredFile(key, sourceType, source.location(), file, parserEngine);

            String rawType = stored.getDetectedType();
            String normalizedFileType = normalizeFileType(stored.getOriginalFilename(), rawType);

            KnowledgeDocumentDO documentDO = KnowledgeDocumentDO.builder()
                    .id(docId).kbId(kbId).docFamilyId(family == null ? docId : family)
                    .supersedesDocId(supersedes).lifecycleStatus("active").authorityTier(2)
                    .parserEngine(parserEngine).parserConfig(parserConfig)
                    .docName(stored.getOriginalFilename())
                    .enabled(1)
                    .chunkCount(0)
                    .fileUrl(stored.getUrl())
                    .fileType(normalizedFileType)
                    .fileSize(stored.getSize()).fileHash(stored.getContentHash())
                    .status(DocumentStatus.PENDING.getCode())
                    .sourceType(source.type()).sourceLocation(source.location()).dataSourceId(dataSourceId)
                    .scheduleEnabled(source.enabled()).scheduleCron(source.cron())
                    .chunkStrategy(chunkConfiguration.mode().getValue())
                    .chunkConfig(chunkConfiguration.json())
                    .createdBy(operator)
                    .updatedBy(operator)
                    .build();

            // 4. 元数据落库与发布：与知识库删除操作互斥（FOR UPDATE），成功后确认文件正式生效
            var result = toVO(documentDO);
            var event = submitChunk(documentDO, operator, "上传并处理文档", () -> {
                if (supersedes != null) {
                    var predecessor = documentMapper.selectByIdForUpdate(supersedes);
                    if (predecessor == null || !kbId.equals(predecessor.getKbId()) || !isPublishedActive(predecessor)) {
                        throw new ClientException("被取代文档必须是同一知识库中已发布的有效文档");
                    }
                    String inherited = Objects.requireNonNullElse(predecessor.getDocFamilyId(), predecessor.getId());
                    if (family != null && !family.equals(inherited))
                        throw new ClientException("文档家族必须和被取代文档一致");
                    documentDO.setDocFamilyId(inherited);
                }
                var current = knowledgeBaseMapper.lockById(kbId);
                Assert.notNull(current, () -> new ClientException("知识库已删除"));
                requireReady(current);
                if (supersedes == null && sourceType == SourceType.FILE && stored.getContentHash() != null
                        && documentMapper.existsActiveFileDuplicate(kbId, documentDO.getDocName(), stored.getContentHash())) {
                    throw new ClientException("该知识库已存在内容相同的同名文件，请编辑已有文档或更换文件");
                }
                if (stored.getContentHash() != null) {
                    String duplicateId = documentMapper.findFirstActiveIdByHash(kbId, stored.getContentHash());
                    if (duplicateId != null) result.setDuplicateOfDocId(duplicateId);
                }
                documentMapper.insert(documentDO);
                documentScheduleService.sync(null, documentDO);
                fileCleanup.published(docId, docId, key, null);
            });
            documentDO.setStatus(DocumentStatus.RUNNING.getCode());
            documentDO.setChunkTaskId(event.getTaskId());documentDO.setChunkVersion(event.getTaskVersion());

            if (dataSourceId == null) audit.put(docId, null, documentDO);
            log.info("文档上传成功，docId={}, docName={}, kbId={}", documentDO.getId(), documentDO.getDocName(), kbId);
            BeanUtil.copyProperties(documentDO, result);
            return result;
        } catch (Exception e) {
            try { fileCleanup.retire(docId, key); }
            catch (Exception cleanupError) { e.addSuppressed(cleanupError); }
            throw e instanceof RuntimeException runtime ? runtime : new ServiceException("上传文件失败: " + e.getMessage());
        }
    }

    // ==================== 业务流程 2: 提交异步分块处理任务 ====================
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @LogRecord(type="KNOWLEDGE_DOCUMENT", subType="PROCESS", bizNo="{{#docId}}", success="受理处理：文档", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void startChunk(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        if (!Integer.valueOf(1).equals(documentDO.getEnabled())) {
            throw new ClientException("文档未启用，暂不支持分块操作");
        }

        documentChunkingService.resolve(documentDO.getChunkStrategy(), documentDO.getChunkConfig());
        submitChunk(documentDO, UserContext.getUsername(), "文档分块", null);
    }

    private KnowledgeDocumentChunkEvent submitChunk(KnowledgeDocumentDO document, String operator,
                                                    String description, Runnable beforeAccept) {
        // 准备任务上下文并通过 RocketMQ 发送半事务消息，保障任务受理与消息投递原子一致
        var event = taskService.prepare(document, operator);
        messageQueueProducer.sendInTransaction(chunkTopic, event.getTaskId(), description, event, arg -> {
            if (beforeAccept != null) beforeAccept.run();
            taskService.accept(event);
        });
        log.info("文档分块任务已提交, docId={}, taskId={}", document.getId(), event.getTaskId());
        return event;
    }

    private String reprocessStaleStage(KnowledgeDocumentDO document, KnowledgeBaseDO base) {
        fingerprints.requireSameEmbeddingModel(document, base);
        var target = fingerprints.target(document, base, null);
        String knownSignature = knownEmbeddingSignature(base);
        if (knownSignature != null && !knownSignature.equals(target.embeddingSignature())) {
            throw new ClientException("知识库已有不同 Embedding 模型配置生成的向量，请恢复原配置或使用新的知识库");
        }
        return target.staleStage(document);
    }

    private String knownEmbeddingSignature(KnowledgeBaseDO base) {
        return Boolean.FALSE.equals(base.getVectorEnabled()) ? null
                : vectorStoreService.knownModelSignature(base.getCollectionName());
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

    // ==================== 业务流程 3: 异步消费执行切片与向量索引 ====================
    private boolean execute(KnowledgeDocumentChunkEvent event, StoredFileDTO stored) {
        String docId = event.getDocId();
        KnowledgeDocumentChunkLogDO chunkLog = null;
        try {
            // 节点 1: 任务认领与幂等防重（基于版本号乐观锁，防止集群多节点重复处理）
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
                documentDO.setFileHash(stored.getContentHash());
            }
            KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(documentDO.getKbId());
            Assert.notNull(kbDO, () -> new ClientException("知识库不存在"));
            Assert.notBlank(kbDO.getCollectionName(), () -> new ClientException("知识库向量空间未配置"));
            // 定时任务也会直接进入 executeChunk，因此这里必须再次校验历史/执行时配置。
            var configuration = documentChunkingService.resolve(
                    documentDO.getChunkStrategy(), documentDO.getChunkConfig());
            chunkLog.setChunkStrategy(configuration.mode().getValue());
            log.info("执行文档分块, docId={}, strategy={}, config={}", docId,
                    configuration.mode().getValue(), configuration.json());

            // 节点 2 [extract]: 按格式提取、逐页 OCR、图片绑定与来源定位；完整结果独立缓存。
            // Finish stage-specific jobs accepted before the submission endpoint was retired.
            String stage = chunkLog.getReprocessStage();
            KnowledgeDocumentExtractionService.View reusable = null;
            if (stage != null) {
                if (!isPublishedActive(documentDO)) throw new ClientException("文档已失效，不能定向重跑");
                String stale = reprocessStaleStage(documentDO, kbDO);
                if (stale != null && REPROCESS_STAGES.indexOf(stale) < REPROCESS_STAGES.indexOf(stage)) stage = stale;
                if (!"parse".equals(stage)) {
                    reusable = extractionService.publishedExtraction(documentDO);
                }
            }
            var publishedExtraction = reusable;
            boolean forceParse = "parse".equals(stage);
            var extraction = timedPhase(chunkLog, "extract", () -> publishedExtraction != null ? publishedExtraction
                    : extractionService.extract(documentDO, forceParse));
            taskService.finishPreparationStage(chunkLog, Map.of("engine", extraction.document().engine(), "images", extraction.document().assets().size()));
            if(documentDO.getFileHash()==null && extraction.document().metadata().get("source_sha256") instanceof String hash)
                documentDO.setFileHash(hash); // Published with this source snapshot only after downstream success.

            // 节点 3 [chunk]: 按自适应策略分块，或在仅重建索引时复用已发布切片。
            final var chunkLogForDiagnostics=chunkLog;
            boolean reuseChunks = "index".equals(stage);
            List<KnowledgeChunkDO> chunks = timedPhase(chunkLog, "chunk", () -> {
                if (reuseChunks) {
                    chunkLogForDiagnostics.setChunkingDiagnostics(documentDO.getChunkingDiagnostics());
                    return copyPublishedChunks(documentDO);
                }
                var split = documentChunkingService.splitDocument(extraction.document(), configuration.options());
                if (split.slices().isEmpty()) throw new ClientException("文档没有可用于分块的正文，请检查文件内容");
                String diagnostics = encode(split.diagnostics());
                documentDO.setChunkingDiagnostics(diagnostics);
                chunkLogForDiagnostics.setChunkingDiagnostics(diagnostics);
                return prepareChunks(documentDO, split);
            });

            taskService.finishPreparationStage(chunkLog, Map.of("chunks", chunks.size()));
            indexWriter.process(documentDO, kbDO, chunks, chunkLog, extraction);
            log.info("文档分块与向量化处理全部完成，docId={}, 生成切片数={}", docId, chunks.size());
            return true;
        } catch (Exception e) {
            log.error("文档分块失败，不自动重试, docId={}, taskId={}, reason={}", docId, event.getTaskId(), com.documind.kb.schedule.KnowledgeLogSanitizer.sanitize(e.getMessage()));
            return taskService.fail(event, e.getMessage(), chunkLog);
        }
    }

    private List<KnowledgeChunkDO> copyPublishedChunks(KnowledgeDocumentDO document) {
        var rows = knowledgeChunkMapper.listPublishedTextAndParentChunks(
                document.getId(), document.getPublishedParseVersion());
        if (rows.isEmpty()) throw new ClientException("文档没有已发布的分块，请从 chunk 阶段重跑");
        var ids = new HashMap<String, String>();
        for (var row : rows) ids.put(row.getId(), IdUtil.getSnowflakeNextIdStr());
        return rows.stream().map(row -> {
            var copy = BeanUtil.copyProperties(row, KnowledgeChunkDO.class);
            copy.setId(ids.get(row.getId()));
            copy.setGenerationTaskId(null);
            copy.setParseVersion(document.getChunkVersion());
            copy.setParentChunkId(ids.get(row.getParentChunkId()));
            copy.setPreChunkId(ids.get(row.getPreChunkId()));
            copy.setNextChunkId(ids.get(row.getNextChunkId()));
            copy.setRelationChunks(remapChunkIds(row.getRelationChunks(), ids));
            copy.setEvidenceChunkIds(remapChunkIds(row.getEvidenceChunkIds(), ids));
            return copy;
        }).toList();
    }

    private String remapChunkIds(String value, Map<String, String> ids) {
        if (value == null) return null;
        try {
            List<String> oldIds = json.readValue(value, new TypeReference<>() {});
            return oldIds == null ? null : encode(oldIds.stream().map(ids::get).filter(Objects::nonNull).toList());
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("无法读取分块关联", failure);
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
                default -> throw new IllegalArgumentException(stage);
            }
        }
    }

    private List<KnowledgeChunkDO> prepareChunks(KnowledgeDocumentDO document, DocumentChunkingService.Result split) {
        var index = new com.documind.doc.parser.SourceIndex(split.document());
        var parents = new ArrayList<KnowledgeChunkDO>();
        for (var slice : split.parents()) {
            parents.add(prepareChunk(document, slice, "parent_text", parents.size(), index));
        }
        var texts = new ArrayList<KnowledgeChunkDO>();
        for (var slice : split.slices()) {
            var child = prepareChunk(document, slice, "text", texts.size(), index);
            if (slice.parentIndex() >= 0) child.setParentChunkId(parents.get(slice.parentIndex()).getId());
            texts.add(child);
        }
        linkChunks(parents.isEmpty() ? texts : parents);
        parents.addAll(texts);
        return parents;
    }

    private KnowledgeChunkDO prepareChunk(KnowledgeDocumentDO document, DocumentChunkingService.Slice slice,
            String type, int sequence, com.documind.doc.parser.SourceIndex index) {
        return KnowledgeChunkDO.builder()
                .id(IdUtil.getSnowflakeNextIdStr()).kbId(document.getKbId()).docId(document.getId())
                .chunkIndex(sequence).content(slice.content()).enabled(1)
                .startOffset(slice.start()).endOffset(slice.end())
                .contextHeader(slice.contextHeader()).contextBody(slice.contextBody())
                .sourceLocators(encode(index.locators(slice.start(), slice.end())))
                .chunkType(type).parseVersion(document.getChunkVersion())
                .createdBy(document.getCreatedBy()).updatedBy(document.getUpdatedBy())
                .build();
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("无法保存切块信息", failure);
        }
    }

    private void linkChunks(List<KnowledgeChunkDO> rows) {
        for (int i = 1; i < rows.size(); i++) {
            var previous = rows.get(i - 1);
            var current = rows.get(i);
            previous.setNextChunkId(current.getId());
            current.setPreChunkId(previous.getId());
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="KNOWLEDGE_DOCUMENT", subType="DELETE", bizNo="{{#docId}}", success="删除文档", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void delete(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectByIdForUpdate(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        audit.put(docId, documentDO, null);
        taskService.cancel(docId, "文档已删除");
        refreshStates.cancelDocument(docId);
        imageTasks.cancelDocument(docId);
        postprocessing.purgeDocument(docId);
        extractionService.deleteDocument(docId);
        documentMapper.softDeleteById(docId, UserContext.getUsername());
        chunkService.deleteByDocId(docId);

        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(documentDO.getKbId());
        if (kbDO != null && kbDO.getCollectionName() != null) {
            vectorStoreService.deleteDocumentVectors(kbDO.getCollectionName(), docId);
        }

        // 删除关联的调度配置
        scheduleMapper.deleteByDocId(docId);

        // 审计日志保留；源文件的删除随数据库事务记账，提交后交给清理任务。
        fileCleanup.retire(docId, documentDO.getFileUrl());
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
    @LogRecord(type="KNOWLEDGE_DOCUMENT", subType="UPDATE", bizNo="{{#docId}}", success="修改文档", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void update(String docId, KnowledgeDocumentUpdateRequest requestParam) {
        KnowledgeDocumentDO documentDO = documentMapper.selectByIdForUpdate(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        if (("running".equals(documentDO.getStatus())||"finalizing".equals(documentDO.getStatus()))) {
            throw new ClientException("文档正在分块处理中，暂不支持修改配置");
        }
        String nextStrategy = requestParam.getChunkStrategy() != null ? requestParam.getChunkStrategy() : documentDO.getChunkStrategy();
        // 只改名称时沿用旧配置；切换策略且未提供配置时使用新策略默认值。
        String nextConfig = requestParam.getChunkConfig() != null ? requestParam.getChunkConfig()
                : Objects.equals(nextStrategy, documentDO.getChunkStrategy()) ? documentDO.getChunkConfig() : null;
        var chunkConfiguration = documentChunkingService.resolve(nextStrategy, nextConfig);

        String name = requestParam.getDocName() == null ? documentDO.getDocName() : requestParam.getDocName().trim();
        if (!StringUtils.hasText(name) || name.codePointCount(0, name.length()) > 256) {
            throw new ClientException("文档名称须为 1～256 个字符");
        }
        // 省略/null 表示保留，空字符串清空可选字段；URL 是必填字段，不能清空。
        var source = documentScheduleService.normalize(documentDO.getSourceType(),
                requestParam.getSourceLocation() == null ? documentDO.getSourceLocation() : requestParam.getSourceLocation(),
                requestParam.getScheduleEnabled() == null ? documentDO.getScheduleEnabled() : requestParam.getScheduleEnabled(),
                requestParam.getScheduleCron() == null ? documentDO.getScheduleCron() : requestParam.getScheduleCron());
        if (documentDO.getDataSourceId() != null && (!Objects.equals(source.location(), documentDO.getSourceLocation())
                || source.enabled() != 0 || source.cron() != null)) {
            throw new ClientException("请在知识库的数据源设置中管理同步地址和频率");
        }
        KnowledgeDocumentDO after = BeanUtil.copyProperties(documentDO, KnowledgeDocumentDO.class);
        after.setDocName(name);
        after.setParserEngine(documentExtractor.normalizeEngine(requestParam.getParserEngine() == null ? documentDO.getParserEngine() : requestParam.getParserEngine()));
        after.setParserConfig(documentExtractor.normalizeConfig(requestParam.getParserConfig() == null ? documentDO.getParserConfig() : requestParam.getParserConfig()));
        after.setSourceType(source.type()); after.setSourceLocation(source.location());
        after.setScheduleEnabled(source.enabled()); after.setScheduleCron(source.cron());
        after.setChunkStrategy(chunkConfiguration.mode().getValue()); after.setChunkConfig(chunkConfiguration.json());
        // 显式写入 null，避免忽略 null 而无法清空 Cron。
        documentMapper.updateDocumentSettings(after, UserContext.getUsername());
        documentScheduleService.sync(documentDO, after);
        audit.put(docId, documentDO, after);
        log.info("更新文档信息成功，docId={}", docId);
    }

    private static String governanceText(String value) {
        if (!StringUtils.hasText(value)) return null;
        String text = value.strip();
        if (text.codePointCount(0, text.length()) > 64)
            throw new ClientException("治理元数据文本不能超过 64 个字符");
        return text;
    }

    public record DocumentGovernanceChanged(String collectionName) {}

    @Override
    public PageResult<KnowledgeDocumentVO> page(String kbId, KnowledgeDocumentPageRequest requestParam) {
        long size = Math.min(200L, Math.max(1L, requestParam.getSize()));
        PageResult<KnowledgeDocumentDO> result = documentMapper.findPage(
                kbId, requestParam.getCurrent(), size, requestParam.getStatus(), requestParam.getKeyword());
        return result.map(this::toVO);
    }

    /** 文档启停是检索总开关；保留分块个人状态和所有向量，细节集中在可见性服务中。 */
    @Override
    @LogRecord(type="KNOWLEDGE_DOCUMENT", subType="TOGGLE", bizNo="{{#docId}}", success="切换启停：文档", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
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
        int cappedLimit = Math.min(200, Math.max(1, limit));
        List<KnowledgeDocumentDO> list = documentMapper.searchEnabledByName(keyword, cappedLimit);

        if (list.isEmpty()) {
            return List.of();
        }

        Set<String> kbIds = new HashSet<>();
        for (KnowledgeDocumentDO doc : list) {
            kbIds.add(doc.getKbId());
        }
        Map<String, String> kbNameMap = new HashMap<>();
        if (!kbIds.isEmpty()) {
            List<KnowledgeBaseDO> kbs = knowledgeBaseMapper.listByIds(new ArrayList<>(kbIds));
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
    public PageResult<KnowledgeDocumentChunkLogVO> getChunkLogs(String docId, long current, long size) {
        long safeCurrent = Math.max(1L, current);
        long safeSize = Math.max(1L, Math.min(size, 100L));
        PageResult<KnowledgeDocumentChunkLogDO> result = chunkLogMapper.findPageByDocId(docId, safeCurrent, safeSize);
        return result.map(each -> BeanUtil.toBean(each, KnowledgeDocumentChunkLogVO.class));
    }

    @Override
    public String preview(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));
        return readContentAsString(documentDO);
    }

    // ==================== 私有辅助方法 ====================

    private String readContentAsString(KnowledgeDocumentDO documentDO) {
        return extractionService.extract(documentDO, false).document().markdown();
    }

    private void requireReady(KnowledgeBaseDO kb) {
        if (!"ready".equals(kb.getInitStatus())) throw new ClientException("知识库资源尚未初始化完成，请稍后重试");
    }

    private StoredFileDTO resolveStoredFile(String key, SourceType sourceType, String sourceLocation, MultipartFile file, String parserEngine) throws java.io.IOException {
        if (SourceType.FILE == sourceType) {
            try (var stream = new java.io.BufferedInputStream(file.getInputStream())) {
                String mime = documentExtractor.detectSupportedType(stream, file.getOriginalFilename(), parserEngine);
                var digest = sha256();
                var stored = fileStorageService.uploadAtKey(
                        key, new DigestInputStream(stream, digest), file.getSize(), file.getOriginalFilename(), mime);
                stored.setContentHash(HexFormat.of().formatHex(digest.digest()));
                return stored;
            }
        }
        try (var fetched = remoteFileFetcher.fetchIfChanged(sourceLocation, null, null, null, "remote-file");
             var stream = new java.io.BufferedInputStream(java.nio.file.Files.newInputStream(fetched.tempFile()))) {
            String mime = documentExtractor.detectSupportedType(stream, fetched.fileName(), parserEngine);
            var stored = fileStorageService.uploadAtKey(key, stream, fetched.size(), fetched.fileName(), mime);
            stored.setContentHash(fetched.contentHash());
            return stored;
        }
    }

    private MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private String normalizeFileType(String filename, String rawType) {
        // fileType 用真实类型派生；docName 保留原始展示文件名，不依赖其扩展名判断内容。
        if (rawType != null && rawType.contains("/")) {
            return com.documind.foundation.file.FileFormats.fromMime(rawType.split(";")[0].trim());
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
