package com.documind.kb.service;

import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.service.impl.DefaultKnowledgeBaseCatalog;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class KnowledgeBaseCatalogTest {
    @Test void missingOrUninitializedKbCannotBecomeRetrievalScope() {
        var mapper = mock(KnowledgeBaseMapper.class); var catalog = new DefaultKnowledgeBaseCatalog(mapper, mock(KnowledgeDocumentMapper.class));
        assertThrows(RuntimeException.class, () -> catalog.requireReady("missing"));
        when(mapper.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").initStatus("failed").build());
        assertThrows(RuntimeException.class, () -> catalog.requireReady("kb"));
    }
    @Test void readyScopeUsesServerStoredModelAndCollection() {
        var mapper = mock(KnowledgeBaseMapper.class);
        when(mapper.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").name("KB").embeddingModel("model").collectionName("space").build());
        var scope = new DefaultKnowledgeBaseCatalog(mapper, mock(KnowledgeDocumentMapper.class)).requireReady("kb");
        assertEquals("space", scope.collectionName()); assertEquals("model", scope.embeddingModel());
    }
}
