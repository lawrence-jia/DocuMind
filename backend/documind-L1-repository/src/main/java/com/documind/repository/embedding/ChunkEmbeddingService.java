package com.documind.repository.embedding;

import com.documind.foundation.exceptions.ServiceException;
import com.documind.repository.vector.model.VectorChunk;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 块向量化编排服务（严格对齐 Ragent ChunkEmbeddingService）
 * 负责批量为 Chunk 计算向量，并严格校验输出维度
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChunkEmbeddingService {

    private final EmbeddingService embeddingService;

    /**
     * 批量计算切片向量，组装为 VectorChunk
     *
     * @param chunkItems     分块元数据项 (包含 chunkId, index, content)
     * @param embeddingModel 模型名称或配置 ID
     * @param expectedDim    期望的向量物理维度 (例如 1024)
     * @return 携带 float[] 向量的 VectorChunk 列表
     */
    public List<VectorChunk> embedChunks(List<ChunkItem> chunkItems, String embeddingModel, int expectedDim) {
        if (chunkItems == null || chunkItems.isEmpty()) {
            return Collections.emptyList();
        }

        String modelSignature = embeddingService.modelSignature(embeddingModel);
        List<String> texts = chunkItems.stream().map(item->item.embeddingText()==null?item.content():item.embeddingText()).toList();
        List<List<Float>> vectors = embeddingService.embedBatch(texts, embeddingModel);

        if (vectors == null || vectors.size() != chunkItems.size()) {
            throw new ServiceException(String.format("向量结果条数与分块不符: 期望 %d, 实际 %s",
                    chunkItems.size(), vectors == null ? "null" : String.valueOf(vectors.size())));
        }

        List<VectorChunk> result = new ArrayList<>(chunkItems.size());
        for (int i = 0; i < chunkItems.size(); i++) {
            ChunkItem item = chunkItems.get(i);
            List<Float> row = vectors.get(i);
            if (row == null || row.isEmpty()) {
                throw new ServiceException("切片向量结果缺失，序号: " + i);
            }
            if (expectedDim > 0 && row.size() != expectedDim) {
                throw new ServiceException(String.format(
                        "嵌入维度与物理向量空间不符: 模型输出 %d 维，数据库物理要求 %d 维，请使用匹配维度的嵌入模型！",
                        row.size(), expectedDim));
            }

            float[] embeddingArray = new float[row.size()];
            for (int j = 0; j < row.size(); j++) {
                Float value = row.get(j);
                if (value == null || !Float.isFinite(value)) throw new ServiceException("切片向量包含非法数值，分块序号: " + i + "，元素: " + j);
                embeddingArray[j] = value;
            }

            Map<String, Object> metadata = item.metadata() != null ? item.metadata() : Map.of();
            if (modelSignature != null) {
                metadata = new LinkedHashMap<>(metadata);
                metadata.put("embedding_model_signature", modelSignature);
            }
            result.add(VectorChunk.builder()
                    .chunkId(item.chunkId())
                    .index(item.index())
                    .content(item.content())
                    .metadata(metadata)
                    .embedding(embeddingArray)
                    .build());
        }

        return result;
    }

    public record ChunkItem(
            String chunkId,
            int index,
            String content,
            Map<String, Object> metadata,
            String embeddingText
    ) {
        public ChunkItem(String chunkId,int index,String content,Map<String,Object> metadata){this(chunkId,index,content,metadata,null);}
    }
}
