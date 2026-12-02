package com.documind.kb.multimodal;

import cn.hutool.core.util.IdUtil;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.doc.parser.*;
import com.documind.foundation.mq.producer.MessageQueueProducer;
import com.documind.kb.dao.entity.*;
import com.documind.kb.dao.mapper.*;
import com.documind.kb.service.impl.KnowledgeDocumentTaskService;
import com.documind.kb.service.impl.DocumentPostprocessingService;
import com.documind.repository.embedding.ChunkEmbeddingService;
import com.documind.repository.vector.VectorStoreService;
import com.documind.repository.vector.config.RagVectorProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.stream.Collectors;

/**
 * WeKnora image fan-out / retry / child chunks / finalization adapted to a durable RocketMQ outbox.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ImageEnrichmentService {

    @org.springframework.beans.factory.annotation.Autowired private com.documind.kb.ingestion.IngestionPolicy policy;
    @org.springframework.beans.factory.annotation.Autowired private com.documind.kb.ingestion.IngestionStages stages;
    @org.springframework.beans.factory.annotation.Autowired private com.documind.kb.ingestion.IndexStorageLedger storage;
    private final DocumentImageTaskMapper jobs;
    private final KnowledgeDocumentMapper documents;
    private final KnowledgeBaseMapper bases;
    private final KnowledgeChunkMapper chunks;
    private final KnowledgeDocumentChunkLogMapper logs;
    private final KnowledgeDocumentTaskService tasks;
    private final ImageEnrichmentProperties properties;
    private final ImageRecognition recognition;
    private final ChunkEmbeddingService embeddings;
    private final VectorStoreService vectors;
    private final RagVectorProperties vectorProperties;
    private final ObjectMapper json;
    private final PlatformTransactionManager transactions;
    private final MessageQueueProducer queue;
    private final DocumentPostprocessingService postprocessing;

    @Value("knowledge-image-enrichment_topic${unique-name:}")
    private String topic;

    public record Event(String id) {}

    public void retireVersion(String docId, long version) {
        jobs.cancelVersion(docId, version);
    }

    /** Called in the main publication transaction, after text chunks and vectors exist. */
    public boolean plan(
            KnowledgeDocumentDO document,
            KnowledgeDocumentChunkLogDO task,
            List<KnowledgeChunkDO> rows,
            DocumentExtraction extraction) {
        if (!properties.isEnabled() || extraction.assets().isEmpty()) return false;
        var references = ImageReferences.scan(extraction.markdown()).stream()
                .collect(Collectors.groupingBy(ImageReferences.Reference::value));
        if (references.isEmpty()) return false;
        var index = new SourceIndex(extraction);
        var textChunks = rows.stream().filter(chunk -> "text".equals(chunk.getChunkType())).toList();
        var seen = new HashSet<String>();
        boolean pending = false;
        for (var asset : extraction.assets()) {
            if (!seen.add(asset.originalRef())) continue;
            var occurrences = references.get(asset.originalRef());
            if (occurrences == null) continue;
            int first = extraction.markdown().codePointCount(0, occurrences.get(0).start());
            var parent =
                    textChunks.stream()
                            .filter(
                                    chunk ->
                                            chunk.getStartOffset() != null
                                                    && chunk.getStartOffset() <= first
                                                    && chunk.getEndOffset() > first)
                            .findFirst()
                            .orElse(null);
            if (parent == null) continue;
            var row = new ImageTask();
            row.setId(IdUtil.getSnowflakeNextIdStr());
            row.setDocId(document.getId());
            row.setKbId(document.getKbId());
            row.setTaskId(task.getId());
            row.setParseVersion(task.getTaskVersion());
            row.setParentChunkId(parent.getId());
            row.setImageRef(asset.originalRef());
            row.setSourceType(Objects.requireNonNullElse(asset.sourceType(), "embedded_image"));
            row.setCachedOcr(com.documind.kb.ingestion.Utf8Text.clean(Objects.requireNonNullElse(asset.ocrText(), "")));
            try {
                var config =
                        json.readTree(Objects.requireNonNullElse(document.getParserConfig(), "{}"));
                row.setOcrEnabled(!"off".equals(config.path("ocr_mode").asText("auto")));
                row.setOcrLanguage(config.path("ocr_language").asText(properties.getOcrLanguage()));
                row.setModelId(Objects.requireNonNullElse(recognition.visionModel(), ""));
            } catch (Exception invalid) {
                throw new IllegalStateException("图片增强配置无效", invalid);
            }
            var locations = new ArrayList<java.util.Map<String, Object>>();
            for (var occurrence : occurrences) {
                int start = extraction.markdown().codePointCount(0, occurrence.start());
                for (var locator :
                        index.locators(
                                start,
                                start
                                        + asset.originalRef()
                                                .codePointCount(0, asset.originalRef().length())))
                    if (!locations.contains(locator)) locations.add(locator);
            }
            row.setSourceLocators(encode(locations));
            jobs.insert(row);
            pending = true;
        }
        return pending;
    }

    @Scheduled(fixedDelayString = "${rag.document.multimodal.dispatch-delay-ms:5000}")
    public void dispatch() {
        for (var job : jobs.due())
            try {
                // Persist dispatch time before publishing; retry availability is tracked
                // separately.
                jobs.dispatched(job.getId());
                queue.send(topic, job.getId(), "图片 OCR 与描述", new Event(job.getId()));
            } catch (RuntimeException failed) {
                log.warn("图片任务派发失败，outbox 将重试，id={}", job.getId());
            }
    }

    public void process(String id) {
        var job =
                new TransactionTemplate(transactions)
                        .execute(
                                tx -> {
                                    var snapshot = jobs.find(id);
                                    if (snapshot == null) return null;
                                    var document = lockDocument(snapshot.getDocId());
                                    var current = jobs.lock(id);
                                    if (current == null
                                            || !(current.getStatus().equals("pending")
                                                    || current.getStatus().equals("running")
                                                            && current.getLeaseUntil() != null
                                                            && current.getLeaseUntil()
                                                                    .before(new Date())))
                                        return null;
                                    String lease = UUID.randomUUID().toString().replace("-", "");
                                    if (jobs.claim(
                                                    id,
                                                    lease,
                                                    Math.max(30, properties.getTimeoutSeconds()))
                                            != 1) return null;
                                    var claimed = jobs.find(id);
                                    if (!current(document, claimed)
                                            || claimed.getAttempts()
                                                    > Math.max(0, properties.getMaxRetries()) + 1) {
                                        jobs.finish(
                                                claimed,
                                                current(document, claimed) ? "failed" : "cancelled",
                                                "任务已失效或重试耗尽",
                                                null);
                                        finalizeAttempt(claimed);
                                        return null;
                                    }
                                    var parentTask = logs.selectById(claimed.getTaskId());
                                    if (parentTask == null) return null;
                                    tasks.requireRunning(parentTask);
                                    return claimed;
                                });
        if (job == null) return;
        try {
            var result = recognition.recognize(job);
            var kb = bases.selectById(job.getKbId());
            if (kb == null) throw new IllegalStateException("知识库已删除");
            var produced = new ArrayList<KnowledgeChunkDO>();
            if (!result.ocr().isBlank())
                produced.add(child(job, "image_ocr", result.ocr(), result.locators()));
            if (!result.caption().isBlank())
                produced.add(
                        child(
                                job,
                                "image_caption",
                                result.caption(),
                                decode(job.getSourceLocators())));
            var sourceDocument = documents.selectById(job.getDocId());
            for (var child : produced) child.buildIndexContent(sourceDocument.getDocName());
            var items =
                    produced.stream()
                            .map(
                                    c ->
                                            new ChunkEmbeddingService.ChunkItem(
                                                    c.getId(),
                                                    c.getChunkIndex(),
                                                    c.getContent(),
                                                    Map.<String, Object>of(
                                                            "doc_id",
                                                            c.getDocId(),
                                                            "kb_id",
                                                            c.getKbId(),
                                                            "parent_chunk_id",
                                                            c.getParentChunkId(),
                                                            "chunk_type",
                                                            c.getChunkType(),
                                                            "image_ref",
                                                            c.getImageRef(),
                                                            "source_locators",
                                                            decode(c.getSourceLocators())),c.embeddingContent()))
                            .toList();
            new TransactionTemplate(transactions).executeWithoutResult(tx->{
                var document=lockDocument(job.getDocId());if(!current(document,job)||!owns(jobs.lock(job.getId()),job))throw new IllegalStateException("图片任务已失效");
                storage.release(job.getDocId(),job.getParseVersion(),job.getId());
                storage.reserve(kb,job.getDocId(),job.getParseVersion(),job.getId(),storage.estimate(produced,policy.vector(kb),policy.keyword(kb),vectorProperties.getDimension()));
            });
            var embedded =
                    policy.vector(kb) ? embeddings.embedChunks(
                            items, kb.getEmbeddingModel(), vectorProperties.getDimension()) : java.util.List.<com.documind.repository.vector.model.VectorChunk>of();
            new TransactionTemplate(transactions)
                    .executeWithoutResult(
                            tx -> {
                                var document = lockDocument(job.getDocId());
                                var locked = jobs.lock(job.getId());
                                if (!owns(locked, job)) return;
                                var parent = chunks.selectById(job.getParentChunkId());
                                if (!current(document, job)
                                        || parent == null
                                        || !Integer.valueOf(1).equals(parent.getEnabled())
                                        || !Boolean.TRUE.equals(parent.getPublished())
                                        || !Objects.equals(parent.getDocId(), job.getDocId())
                                        || !Objects.equals(parent.getParseVersion(), job.getParseVersion())) {
                                    storage.release(job.getDocId(), job.getParseVersion(), job.getId());
                                    jobs.finish(job, "cancelled", "父文档或父切片已变化", null);
                                    finalizeAttempt(job);
                                    return;
                                }
                                var currentKb =
                                        bases.selectOne(
                                                Wrappers.lambdaQuery(KnowledgeBaseDO.class)
                                                        .eq(KnowledgeBaseDO::getId, kb.getId())
                                                        .last("FOR UPDATE"));
                                if (currentKb == null
                                        || !Objects.equals(
                                                kb.getEmbeddingModel(),
                                                currentKb.getEmbeddingModel())
                                        || !Objects.equals(
                                                kb.getCollectionName(),
                                                currentKb.getCollectionName()))
                                    throw new IllegalStateException("知识库模型已变化");
                                for (var child : produced) chunks.insert(child);
                                if (!embedded.isEmpty())
                                    vectors.indexDocumentChunks(
                                            kb.getCollectionName(), job.getDocId(), embedded);
                                storage.commit(job.getDocId(),job.getParseVersion(),job.getId());
                                jobs.finish(job, "success", null, encode(result.details()));
                                finalizeAttempt(job);
                            });
        } catch (RuntimeException failure) {
            log.warn("图片增强失败，id={}，type={}", job.getId(), failure.getClass().getSimpleName());
            new TransactionTemplate(transactions)
                    .executeWithoutResult(
                            tx -> {
                                var document = lockDocument(job.getDocId());
                                var locked = jobs.lock(job.getId());
                                if (!owns(locked, job)) return;
                                storage.release(job.getDocId(),job.getParseVersion(),job.getId());
                                if (!current(document, job))
                                    jobs.finish(job, "cancelled", "文档已删除、禁用或被新版本替代", null);
                                else if (job.getAttempts()
                                        <= Math.max(0, properties.getMaxRetries())) {
                                    jobs.retry(job, "图片识别或索引失败，等待重试");
                                    return;
                                } else
                                    jobs.finish(
                                            job, "failed", "图片增强失败，请检查 OCR、视觉模型或向量服务后重新处理", null);
                                finalizeAttempt(job);
                            });
        }
    }

    private KnowledgeChunkDO child(
            ImageTask job, String type, String content, List<Map<String, Object>> locators) {
        content=com.documind.kb.ingestion.Utf8Text.clean(content);
        return KnowledgeChunkDO.builder()
                .id(IdUtil.getSnowflakeNextIdStr())
                .kbId(job.getKbId())
                .docId(job.getDocId())
                .parentChunkId(job.getParentChunkId())
                .imageRef(job.getImageRef())
                .chunkType(type)
                .parseVersion(job.getParseVersion())
                .chunkIndex(type.equals("image_ocr") ? -1 : -2)
                .sourceLocators(encode(locators))
                .content(content)
                .contentHash(
                        com.documind.repository.resource.ResourceCatalog.hash(
                                content.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .charCount(content.codePointCount(0, content.length()))
                .tokenCount(Math.max(1, content.length() / 2))
                .enabled(1)
                .createdBy("image-enrichment")
                .updatedBy("image-enrichment")
                .build();
    }

    /** Caller holds the document lock: the final image alone releases the parent attempt. */
    private void finalizeAttempt(ImageTask job) {
        var document = documents.selectById(job.getDocId());
        if (!current(document, job) || jobs.unfinished(job.getDocId(), job.getParseVersion()) > 0)
            return;
        var stored = logs.selectById(job.getTaskId());
        if (stored == null) return;
        var log =
                cn.hutool.core.bean.BeanUtil.copyProperties(
                        stored, KnowledgeDocumentChunkLogDO.class);
        int failed = jobs.failures(job.getDocId(), job.getParseVersion());
        log.setStage("postprocess");
        int count = Math.toIntExact(chunks.selectCount(Wrappers.lambdaQuery(KnowledgeChunkDO.class)
                .eq(KnowledgeChunkDO::getDocId, job.getDocId())
                .eq(KnowledgeChunkDO::getParseVersion, job.getParseVersion())
                .eq(KnowledgeChunkDO::getPublished, true)
                .ne(KnowledgeChunkDO::getChunkType, "parent_text")));
        log.setChunkCount(count);
        documents.update(Wrappers.lambdaUpdate(KnowledgeDocumentDO.class).eq(KnowledgeDocumentDO::getId,document.getId()).set(KnowledgeDocumentDO::getChunkCount,count));
        tasks.recordProgress(log);
        stages.record(log,"multimodal","done",Map.of("failed",failed),null);
        if(failed>0)stages.appendError(document.getId(),"multimodal",failed+" 个图片增强任务失败");
        postprocessing.plan(document,log);
    }

    private boolean owns(ImageTask current, ImageTask expected) {
        return current != null
                && "running".equals(current.getStatus())
                && Objects.equals(current.getLeaseToken(), expected.getLeaseToken())
                && current.getLeaseUntil() != null
                && current.getLeaseUntil().after(new Date());
    }

    private boolean current(KnowledgeDocumentDO document, ImageTask job) {
        return document != null
                && Integer.valueOf(1).equals(document.getEnabled())
                && "running".equals(document.getStatus())
                && Objects.equals(document.getChunkVersion(), job.getParseVersion())
                && Objects.equals(document.getPublishedParseVersion(), job.getParseVersion())
                && Objects.equals(document.getChunkTaskId(), job.getTaskId());
    }

    private KnowledgeDocumentDO lockDocument(String id) {
        return documents.selectOne(
                Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                        .eq(KnowledgeDocumentDO::getId, id)
                        .last("FOR UPDATE"));
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }

    private List<Map<String, Object>> decode(String value) {
        try {
            return json.readValue(value, new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }
}
