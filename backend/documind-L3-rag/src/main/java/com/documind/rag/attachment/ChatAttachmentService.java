package com.documind.rag.attachment;

import com.documind.rag.dao.RagIds;
import com.documind.doc.parser.*;
import com.documind.foundation.exceptions.*;
import com.documind.foundation.file.FileFormats;
import com.documind.kb.service.impl.ResourceExtractionProcessor;
import com.documind.repository.chat.ChatMessage;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.resource.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.security.*;
import java.util.*;

@Service
public class ChatAttachmentService {
    private final RagIds ragIds;
    private final ChatAttachmentMapper attachments;
    private final ResourceCatalog resources;
    private final ResourceExtractionProcessor images;
    private final DocumentExtractor extractor;
    private final ResourceProperties properties;
    private final ObjectMapper json;
    private final AiModelProperties models;
    private final com.documind.rag.config.RagChatProperties chatProperties;
    private final TransactionTemplate tx;

    public ChatAttachmentService(
            ChatAttachmentMapper attachments,
            ResourceCatalog resources,
            ResourceExtractionProcessor images,
            DocumentExtractor extractor,
            ResourceProperties properties,
            ObjectMapper json,
            AiModelProperties models,
            PlatformTransactionManager transactions,
            com.documind.rag.config.RagChatProperties chatProperties, RagIds ragIds) {
        this.ragIds = ragIds;
        this.attachments = attachments;
        this.resources = resources;
        this.images = images;
        this.extractor = extractor;
        this.properties = properties;
        this.json = json;
        this.models = models;
        this.chatProperties = chatProperties;
        tx = new TransactionTemplate(transactions);
    }

    public AttachmentView upload(String userId, MultipartFile file) throws Exception {
        if (file == null || file.isEmpty() || file.getSize() > 50 * 1024 * 1024L)
            throw new ClientException("附件不能为空且不能超过 50 MB");
        FileFormats.Format format;
        String hash;
        try (var input = new BufferedInputStream(file.getInputStream())) {
            format = FileFormats.detect(input, file.getOriginalFilename());
        }
        boolean image = format.mimeType().startsWith("image/");
        if (image
                && !Set.of("image/png", "image/jpeg", "image/gif", "image/webp")
                        .contains(format.mimeType()))
            throw new ClientException("聊天图片支持 PNG、JPEG、GIF 和 WebP，请转换后上传");
        if (image && file.getSize() > 10 * 1024 * 1024L)
            throw new ClientException("聊天图片不能超过 10 MB");
        if (!image)
            try (var input = new BufferedInputStream(file.getInputStream())) {
                extractor.detectSupportedType(input, file.getOriginalFilename(), "auto");
            }
        try (var stream = file.getInputStream()) {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = new byte[8192];
            int count;
            while ((count = stream.read(bytes)) != -1) digest.update(bytes, 0, count);
            hash = HexFormat.of().formatHex(digest.digest());
        }
        var source =
                resources.store(
                        "user:" + userId,
                        file.getSize(),
                        hash,
                        file.getOriginalFilename(),
                        format.mimeType(),
                        image ? "chat-images" : "chat-attachments",
                        false,
                        () -> {
                            try {
                                return file.getInputStream();
                            } catch (IOException e) {
                                throw new java.io.UncheckedIOException(e);
                            }
                        });
        var row = new ChatAttachmentDO();
        row.setId(ragIds.nextId());
        row.setUserId(userId);
        row.setName(source.getOriginalName());
        row.setFileType(format.extension());
        row.setMimeType(format.mimeType());
        row.setSize(file.getSize());
        row.setFileHash(hash);
        row.setResourceRef(source.reference());
        row.setKind(image ? "image" : "document");
        row.setStatus(image ? "ready" : "parsing");
        row.setExpiresAt(
                new Date(
                        System.currentTimeMillis()
                                + (image
                                        ? Math.max(1, properties.getOrphanGraceMinutes()) * 60_000L
                                        : Math.max(1, properties.getTemporaryHours())
                                                * 3_600_000L)));
        tx.executeWithoutResult(
                status -> {
                    attachments.insert(row);
                    resources.bind(
                            row.getResourceRef(),
                            "temporary_document",
                            row.getId(),
                            image ? "attachment" : "source_file",
                            "",
                            row.getExpiresAt());
                });
        if (!image) parse(row);
        return AttachmentView.of(row);
    }

    private void parse(ChatAttachmentDO row) {
        try (var source = resources.open(resources.require(row.getResourceRef()))) {
            var parsed = extractor.extract(source, row.getName(), "auto", "{}");
            if (!row.getFileHash().equals(parsed.metadata().get("source_sha256")))
                throw new ServiceException("附件源文件 hash 不匹配");
            var prepared = images.prepare(parsed, "temporary:" + row.getId(), true);
            var anchors =
                    prepared.sourceBlocks().stream()
                            .map(
                                    block -> {
                                        var locator = new LinkedHashMap<>(block.locator());
                                        locator.put("source_hash", row.getFileHash());
                                        return new DocumentExtraction.SourceBlock(
                                                block.start(), block.end(), locator);
                                    })
                            .toList();
            var result =
                    new DocumentExtraction(
                            prepared.markdown(),
                            prepared.engine(),
                            prepared.metadata(),
                            anchors,
                            prepared.assets());
            String encoded = json.writeValueAsString(result);
            tx.executeWithoutResult(
                    status -> {
                        var current = attachments.lock(row.getId());
                        if (current == null
                                || !"parsing".equals(current.getStatus())
                                || !current.getExpiresAt().after(new Date()))
                            throw new ClientException("附件已失效");
                        images.bind(
                                result, "temporary_document", row.getId(), "", row.getExpiresAt());
                        row.setStatus("ready");
                        row.setExtractionJson(encoded);
                        attachments.parsed(row);
                    });
        } catch (Exception e) {
            row.setStatus("failed");
            row.setExtractionJson(null);
            row.setErrorMessage("附件解析失败，请检查文件格式或解析服务后重新上传");
            attachments.parsed(row);
        }
    }

    public ChatAttachmentDO requireOwned(String userId, String id) {
        var row = attachments.find(id);
        if (row == null
                || !row.getUserId().equals(userId)
                || Set.of("deleted", "expired").contains(row.getStatus())
                || row.getExpiresAt() != null && !row.getExpiresAt().after(new Date()))
            throw new ClientException("附件不存在或已过期");
        return row;
    }

    public DocumentExtraction extraction(String user, String id) {
        var row = requireOwned(user, id);
        if (row.getExtractionJson() == null) throw new ClientException("附件暂无提取结果");
        try {
            return json.readValue(row.getExtractionJson(), DocumentExtraction.class);
        } catch (Exception e) {
            throw new ServiceException("附件提取结果无效");
        }
    }

    /** Runs inside ChatTaskService's acceptance transaction, after its conversation lock. */
    public List<AttachmentView> bindMessage(
            String user, List<String> ids, String conversation, String message) {
        if (ids == null || ids.isEmpty()) return List.of();
        if (ids.size() > 5 || new HashSet<>(ids).size() != ids.size())
            throw new ClientException("附件最多 5 个且不能重复");
        var selected = new ArrayList<ChatAttachmentDO>();
        for (String id : ids.stream().sorted().toList()) {
            var row = attachments.lock(id);
            if (row == null
                    || !user.equals(row.getUserId())
                    || !"ready".equals(row.getStatus())
                    || row.getMessageId() != null
                    || row.getExpiresAt() == null
                    || !row.getExpiresAt().after(new Date()))
                throw new ClientException("附件不存在、未就绪、已发送或已过期");
            if (row.getKind().equals("image")) visionModel();
            selected.add(row);
        }
        if (selected.stream()
                        .filter(a -> a.getKind().equals("image"))
                        .mapToLong(ChatAttachmentDO::getSize)
                        .sum()
                > 20 * 1024 * 1024L) throw new ClientException("单次聊天图片总大小不能超过 20 MB");
        var result = new ArrayList<AttachmentView>();
        for (String id : ids) {
            var row = selected.stream().filter(a -> a.getId().equals(id)).findFirst().orElseThrow();
            row.setConversationId(conversation);
            row.setMessageId(message);
            if (row.getKind().equals("image")) row.setExpiresAt(null);
            if (attachments.bindMessage(row) != 1) throw new ClientException("附件状态已变化");
            resources.bind(
                    row.getResourceRef(),
                    "message",
                    message,
                    row.getKind().equals("image") ? "attachment" : "source_file",
                    "",
                    row.getExpiresAt());
            if (row.getExtractionJson() != null)
                try {
                    images.bind(
                            json.readValue(row.getExtractionJson(), DocumentExtraction.class),
                            "message",
                            message,
                            "",
                            row.getExpiresAt());
                } catch (IOException e) {
                    throw new ServiceException("附件提取结果无效");
                }
            result.add(AttachmentView.of(row));
        }
        return result;
    }

    public record Context(String text, List<String> imageRefs) {
        public boolean present() {
            return !text.isBlank() || !imageRefs.isEmpty();
        }
    }

    public Context context(String user, String conversation, String message) {
        var parts = new ArrayList<Map<String, String>>();
        var imageRefs = new ArrayList<String>();
        int remaining = 12_000;
        long imageBytes = 0;
        for (var row : attachments.forContext(user, conversation, message)) {
            if (!"ready".equals(row.getStatus())
                    || row.getExpiresAt() != null && !row.getExpiresAt().after(new Date()))
                continue;
            if (row.getKind().equals("image")) {
                if (imageRefs.size() < 5
                        && imageBytes + row.getSize() <= 20 * 1024 * 1024L
                        && !imageRefs.contains(row.getResourceRef())) {
                    imageRefs.add(row.getResourceRef());
                    imageBytes += row.getSize();
                }
                continue;
            }
            if (row.getExtractionJson() != null)
                try {
                    String text =
                            json.readValue(row.getExtractionJson(), DocumentExtraction.class)
                                    .markdown();
                    String promptName =
                            row.getName()
                                    .substring(
                                            0,
                                            row.getName()
                                                    .offsetByCodePoints(
                                                            0,
                                                            Math.min(
                                                                    80,
                                                                    row.getName()
                                                                            .codePointCount(
                                                                                    0,
                                                                                    row.getName()
                                                                                            .length()))));
                    int count = Math.min(remaining, text.codePointCount(0, text.length()));
                    int low = 0,
                            high = count,
                            budget =
                                    Math.min(
                                            32_000,
                                            Math.max(512, chatProperties.getMaxInputBytes() / 3));
                    while (low < high) {
                        int mid = (low + high + 1) / 2;
                        var candidate =
                                Map.of(
                                        "file",
                                        promptName,
                                        "resource",
                                        row.getResourceRef(),
                                        "content",
                                        text.substring(0, text.offsetByCodePoints(0, mid)),
                                        "truncated",
                                        String.valueOf(
                                                mid < text.codePointCount(0, text.length())));
                        parts.add(candidate);
                        boolean fits = json.writeValueAsBytes(parts).length <= budget;
                        parts.remove(parts.size() - 1);
                        if (fits) low = mid;
                        else high = mid - 1;
                    }
                    if (low > 0) {
                        parts.add(
                                Map.of(
                                        "file",
                                        promptName,
                                        "resource",
                                        row.getResourceRef(),
                                        "content",
                                        text.substring(0, text.offsetByCodePoints(0, low)),
                                        "truncated",
                                        String.valueOf(
                                                low < text.codePointCount(0, text.length()))));
                        remaining -= low;
                    }
                } catch (IOException e) {
                    throw new ServiceException("附件提取结果无效");
                }
        }
        try {
            return new Context(
                    parts.isEmpty() ? "" : json.writeValueAsString(parts), List.copyOf(imageRefs));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public List<ChatMessage> withImages(List<ChatMessage> messages, Context attachments) {
        if (!attachments.present()) return messages;
        var result = new ArrayList<>(messages);
        int last = result.size() - 1;
        var message = result.get(last);

        var data = attachments.imageRefs().stream().map(resources::dataUri).toList();
        result.set(last, new ChatMessage(message.role(), message.content(), data));
        return result;
    }

    public String visionModel() {
        String id = models.getChat().getVisionModel();
        if (id == null || id.isBlank()) id = models.getChat().getDefaultModel();
        final String selected = id;
        var model =
                models.getChat().getCandidates().stream()
                        .filter(
                                candidate ->
                                        Objects.equals(candidate.getId(), selected)
                                                && Boolean.TRUE.equals(candidate.getEnabled())
                                                && candidate.isSupportsImages())
                        .findFirst();
        if (model.isEmpty()) throw new ClientException("请先配置支持图片的视觉模型");
        return selected;
    }

    public void remove(String user, String id) {
        tx.executeWithoutResult(
                status -> {
                    var row = attachments.lock(id);
                    if (row == null || !row.getUserId().equals(user) || row.getMessageId() != null)
                        throw new ClientException("不能删除该附件");
                    attachments.deleteUnbound(user, id);
                    resources.release("temporary_document", id);
                });
    }

    public void deleteConversation(String user, String conversation) {
        for (var row : attachments.forConversation(user, conversation)) {
            resources.release("temporary_document", row.getId());
            if (row.getMessageId() != null) resources.release("message", row.getMessageId());
        }
        attachments.deleteConversation(user, conversation);
    }

    public void expire() {
        for (var row : attachments.expired())
            tx.executeWithoutResult(
                    status -> {
                        var current = attachments.lock(row.getId());
                        if (current == null
                                || current.getExpiresAt() == null
                                || current.getExpiresAt().after(new Date())) return;
                        attachments.expire(current.getId());
                        resources.release("temporary_document", current.getId());
                        // Message claims already have the same expiry; other attachments on the
                        // message remain intact.
                    });
    }
}
