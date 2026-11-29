package com.documind.kb.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.kb.dao.entity.KnowledgeDocumentExtractionDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface KnowledgeDocumentExtractionMapper extends BaseMapper<KnowledgeDocumentExtractionDO> {
    void saveResult(@Param("row") KnowledgeDocumentExtractionDO row);
    void saveAsset(@Param("extractionId") String extractionId, @Param("id") String id,
                   @Param("mime") String mime, @Param("data") byte[] data);
    void saveResourceAsset(@Param("extractionId") String extractionId,@Param("id") String id,@Param("mime") String mime,@Param("ref") String resourceRef);
    void releaseKnowledgeBaseAssets(@Param("kbId") String kbId);
    AssetRow findAsset(@Param("extractionId") String extractionId, @Param("docId") String docId, @Param("id") String id);
    void deleteDocument(@Param("docId") String docId);
    void deleteKnowledgeBase(@Param("kbId") String kbId);
    record AssetRow(String mimeType, byte[] content,String resourceRef) {
        public AssetRow(String mimeType,byte[] content){this(mimeType,content,null);}
    }
}
