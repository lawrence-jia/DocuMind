package com.documind.kb.service;

import cn.hutool.core.util.IdUtil;
import cn.hutool.crypto.digest.DigestUtil;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.RetrievalPatchMapper;
import com.documind.kb.dao.mapper.RetrievalPatchMapper.Original;
import com.documind.kb.dao.mapper.RetrievalPatchMapper.Patch;
import com.documind.kb.dao.mapper.RetrievalPatchMapper.Row;
import com.documind.kb.ingestion.IndexStorageLedger;
import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

@Service
@RequiredArgsConstructor
public class RetrievalPatchService {
    public enum Kind {
        question,
        interval,
        wiki
    }

    public record Source(String chunkId, long version, int fromCp, String quote) {}

    public record Proposal(
            Kind kind,
            String sampleRef,
            String searchText,
            String topic,
            String sectionTitle,
            List<Source> sources) {}

    public record Position(
            String kbId,
            String docId,
            String chunkId,
            long version,
            Integer startOffset,
            Integer endOffset) {}

    public record EmbeddingInput(String text, String model, String docId, long version) {}

    private final RetrievalPatchMapper mapper;
    private final KnowledgeBaseMapper bases;
    private final IndexStorageLedger ledger;
    private final ObjectMapper json;

    @Transactional
    public String propose(String kb, Proposal proposal) {
        if (proposal == null
                || proposal.kind() == null
                || proposal.sources() == null
                || proposal.sources().isEmpty()
                || proposal.sources().size() > 12)
            throw new ClientException("需要提供修复类型和 1～12 处已核对的原文");
        var kind = proposal.kind();
        String sample = required(proposal.sampleRef(), 256);
        String keyText = required(proposal.searchText(), 2000);
        String topic = kind == Kind.wiki ? required(proposal.topic(), 100) : "";
        String section = kind == Kind.wiki ? required(proposal.sectionTitle(), 180) : "";
        var originals = new ArrayList<Original>();
        var identity = new ArrayList<Object>(List.of(kind, topic, section, keyText));
        var spans = new ArrayList<Source>();
        var chunks = new HashSet<String>();
        var docs = new HashSet<String>();
        var combined = new StringBuilder();
        Integer lastEnd = null;
        for (var ref : proposal.sources()) {
            if (ref == null
                    || ref.quote() == null
                    || ref.quote().isBlank()
                    || !chunks.add(ref.chunkId())) throw new ClientException("每个来源须有唯一块和原文引句");
            var row = mapper.original(kb, ref.chunkId());
            if (row == null || row.version() != ref.version()) throw new ClientException("来源版本已变更");
            int length = row.content().codePointCount(0, row.content().length());
            if (ref.fromCp() < 0
                    || ref.fromCp() >= length
                    || !row.content()
                            .startsWith(
                                    ref.quote(), row.content().offsetByCodePoints(0, ref.fromCp())))
                throw new ClientException("引句与指定码点位置的原文不符");
            if (kind == Kind.interval) {
                if (row.startOffset() == null
                        || row.endOffset() == null
                        || row.endOffset() - row.startOffset() != length)
                    throw new ClientException("区间修复需要连续原文的可靠定位");
                int last =
                        originals.size() == proposal.sources().size() - 1
                                ? ref.fromCp() + points(ref.quote())
                                : length;
                int start = row.startOffset();
                int end = row.startOffset() + last;
                String excerpt = row.content().substring(0, row.content().offsetByCodePoints(0, last));
                if (lastEnd != null) {
                    var prev = originals.get(originals.size() - 1);
                    if (!prev.docId().equals(row.docId()) || prev.chunkIndex() + 1 != row.chunkIndex()
                            || end <= lastEnd) {
                        throw new ClientException("区间须按顺序引用同文档相邻的文本块");
                    }
                }
                appendSegment(combined, excerpt, start, lastEnd);
                lastEnd = end;
                spans.add(new Source(ref.chunkId(), ref.version(), 0, excerpt));
            } else {
                spans.add(ref);
            }
            var span = spans.get(spans.size() - 1);
            identity.add(List.of(row.id(), row.version(), row.stamp(), span.fromCp(), span.quote()));
            originals.add(row);
            docs.add(row.docId());
        }
        if ((kind == Kind.question && originals.size() != 1)
                || (kind == Kind.interval && originals.size() < 2)
                || (kind == Kind.wiki && docs.size() < 2))
            throw new ClientException("来源数量或文档范围与修复类型不符");
        String indexText =
                switch (kind) {
                    case question -> keyText;
                    case interval -> keyText + "\n" + combined;
                    case wiki -> topic + "\n" + section + "\n" + keyText;
                };
        String key;
        try {
            key = DigestUtil.sha256Hex(json.writeValueAsBytes(identity));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        String id = IdUtil.getSnowflakeNextIdStr();
        if (mapper.insert(
                        new Patch(
                                id,
                                kb,
                                kind.name(),
                                key,
                                sample,
                                indexText,
                                topic,
                                section,
                                "draft"))
                == 0) return mapper.findId(kb, key);
        for (int i = 0; i < originals.size(); i++) {
            var ref = spans.get(i);
            mapper.insertSource(
                    id, i, originals.get(i), ref.fromCp(), ref.fromCp() + points(ref.quote()));
        }
        if (!mapper.current(id)) throw new ClientException("来源已停用或发生变化");
        var first = originals.get(0);
        String owner = "feedback/" + id;
        long bytes =
                indexText.getBytes(StandardCharsets.UTF_8).length * 2L + 256L * originals.size();
        ledger.reserve(bases.selectById(kb), first.docId(), first.version(), owner, bytes);
        ledger.commit(first.docId(), first.version(), owner);
        return id;
    }

    @Transactional
    public void publish(String kb, String id, boolean active) {
        // Serialize section replacement and page revision updates for this KB.
        mapper.lockBase(kb);
        Patch p = mapper.lockPatch(kb, id);
        if (p == null) throw new ClientException("找不到修复记录");
        if (active && !mapper.current(id)) throw new ClientException("来源已失效，请重新生成修复");
        String status = active ? "active" : "withdrawn";
        if (status.equals(p.status())
                && !(active && p.kind().equals("wiki") && mapper.pageDirty(id))) return;
        if (!p.kind().equals("wiki") || (!active && p.status().equals("draft"))) {
            mapper.setStatus(id, status);
            return;
        }
        var page = mapper.lockPage(kb, p.topic(), IdUtil.getSnowflakeNextIdStr());
        if (active) mapper.retireSection(p);
        mapper.setStatus(id, status);
        mapper.rebuildPage(kb, p.topic(), page);
        mapper.linkRevision(page);
        mapper.clearSources(page);
        mapper.writeSources(page);
        mapper.saveRevision(page);
    }

    /** Locate the model-selected quotation in a current physical text chunk. */
    public Source locateOriginal(String kb, List<String> candidateIds, String quote) {
        for (String chunkId : candidateIds) {
            var original = mapper.original(kb, chunkId);
            if (original == null) continue;
            int at = original.content().indexOf(quote);
            if (at >= 0) {
                return new Source(chunkId, original.version(),
                        original.content().codePointCount(0, at), quote);
            }
        }
        return null;
    }

    @Transactional
    public boolean publishMemory(String kb, String id) {
        // Serialize the capacity check with publication and prevent reactivating withdrawn keys.
        mapper.lockBase(kb);
        var patch = mapper.lockPatch(kb, id);
        if (patch == null || !patch.kind().equals("question") || !patch.status().equals("draft")
                || !patch.sampleRef().startsWith("erm/") || !mapper.current(id)
                || mapper.countActiveMemoryForSource(id) >= 3) {
            return false;
        }
        mapper.setStatus(id, "active");
        return true;
    }

    public Set<String> validIds(String kb, Set<String> ids, String draft) {
        return validIds(kb, ids, draft, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public Set<String> validIds(String kb, Set<String> ids, String draft, OffsetDateTime asOf) {
        return ids.isEmpty() ? Set.of() : Set.copyOf(mapper.validIds(kb, List.copyOf(ids), draft, asOf));
    }

    public List<Position> positions(String kb, List<String> ids) {
        return ids.isEmpty() ? List.of() : mapper.positions(kb, ids);
    }

    public List<Hit> search(String kb, String query, List<Kind> kinds, String draft, int limit) {
        return search(kb, query, kinds, draft, limit, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public List<Hit> search(String kb, String query, List<Kind> kinds, String draft, int limit, OffsetDateTime asOf) {
        if (kinds.isEmpty()) return List.of();
        return hits(
                mapper.search(kb, query, kinds.stream().map(Enum::name).toList(), draft, limit, asOf));
    }

    public List<Hit> searchIntervals(
            String kb, String model, float[] vector, double maxDistance, String draft, int limit) {
        return searchIntervals(kb, model, vector, maxDistance, draft, limit, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public List<Hit> searchIntervals(
            String kb, String model, float[] vector, double maxDistance, String draft, int limit, OffsetDateTime asOf) {
        return hits(
                mapper.searchIntervals(
                        kb, model, Arrays.toString(vector), maxDistance, draft, limit, asOf));
    }

    public EmbeddingInput embeddingInput(String kb, String id) {
        var input = mapper.embeddingInput(kb, id);
        if (input == null) throw new ClientException("仅可为当前向量知识库中的区间草稿生成向量");
        return input;
    }

    @Transactional
    public void saveEmbedding(String kb, String id, EmbeddingInput input, List<Float> vector) {
        if (mapper.saveVector(kb, id, input.model(), vector.toString()) != 1)
            throw new ClientException("区间、状态或模型已变化，请重新生成");
        String owner = "feedback-vector/" + id;
        ledger.reserve(
                bases.selectById(kb), input.docId(), input.version(), owner, vector.size() * 4L);
        ledger.commit(input.docId(), input.version(), owner);
    }

    private List<Hit> hits(List<Row> rows) {
        var groups = new LinkedHashMap<String, List<Row>>();
        for (var row : rows)
            groups.computeIfAbsent(row.patchId(), key -> new ArrayList<>()).add(row);
        var hits = new ArrayList<Hit>();
        for (var group : groups.values()) {
            if ("interval".equals(group.get(0).kind())) hits.add(hit(group));
            else for (var row : group) hits.add(hit(List.of(row)));
        }
        return hits;
    }

    private Hit hit(List<Row> rows) {
        Row first = rows.get(0);
        var text = new StringBuilder();
        var locators = new ArrayList<Map<String, Object>>();
        Integer previousEnd = null;
        for (var row : rows) {
            int start = row.startOffset() == null ? 0 : row.startOffset() + row.fromCp();
            appendSegment(text, row.excerpt(), start, previousEnd);
            previousEnd = start + points(row.excerpt());
            var span = new LinkedHashMap<String, Object>();
            span.put("patchId", row.patchId());
            span.put("chunkId", row.chunkId());
            span.put("version", row.version());
            span.put("fromCp", row.fromCp());
            span.put("toCp", row.toCp());
            if (row.locators() != null) {
                try {
                    locators.addAll(
                            json.readValue(
                                    row.locators(),
                                    new TypeReference<List<Map<String, Object>>>() {}));
                } catch (java.io.IOException e) {
                    throw new IllegalStateException("Invalid chunk locator", e);
                }
            }
            locators.add(span);
        }
        var ids = rows.stream().map(Row::chunkId).toList();
        return new Hit(
                first.chunkId(),
                first.docId(),
                first.kbId(),
                text.toString(),
                null,
                first.docName(),
                first.fileType(),
                locators,
                "feedback_" + first.kind(),
                first.score(),
                ids,
                ids,
                first.authorityTier(), first.versionLabel(), first.effectiveFrom(),
                first.effectiveTo(), first.version());
    }

    /** Overlapping chunks share source coordinates. Gaps are displayed as separate excerpts. */
    private static void appendSegment(StringBuilder text, String excerpt, int start, Integer previousEnd) {
        if (previousEnd == null || start >= previousEnd) {
            if (previousEnd != null && start > previousEnd) text.append("\n\n");
            text.append(excerpt);
            return;
        }
        int overlap = previousEnd - start;
        int cut = excerpt.offsetByCodePoints(0, overlap);
        if (!text.toString().endsWith(excerpt.substring(0, cut))) {
            throw new ClientException("重叠部分原文不一致");
        }
        text.append(excerpt.substring(cut));
    }

    private static int points(String value) {
        return value.codePointCount(0, value.length());
    }

    private static String required(String value, int max) {
        if (value == null || value.isBlank() || points(value) > max)
            throw new ClientException("字段为空或超过长度限制");
        return value.strip();
    }
}
