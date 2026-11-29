package com.documind.kb.schedule;

import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.mq.*;
import com.documind.kb.mq.event.KnowledgeBaseCleanupEvent;
import com.documind.foundation.mq.MessageWrapper;
import com.documind.foundation.mq.producer.DelegatingTransactionListener;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.vector.VectorStoreAdmin;
import org.junit.jupiter.api.Test;

import com.documind.kb.service.impl.DocumentPostprocessingService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KnowledgeBaseCleanupOwnershipTest {
    final KnowledgeBaseMapper bases=mock(KnowledgeBaseMapper.class);
    final FileStorageService files=mock(FileStorageService.class);
    final VectorStoreAdmin vectors=mock(VectorStoreAdmin.class);
    final DocumentPostprocessingService postprocessing = mock(DocumentPostprocessingService.class);
    final KnowledgeBaseCleanupEvent event=KnowledgeBaseCleanupEvent.builder().kbId("kb").collectionName("space").build();
    KnowledgeBaseCleanupConsumer consumer() {
        return new KnowledgeBaseCleanupConsumer(postprocessing, files, bases, vectors, mock(com.documind.kb.dao.mapper.KnowledgeDocumentExtractionMapper.class));
    }
    MessageWrapper<KnowledgeBaseCleanupEvent> message() { return MessageWrapper.<KnowledgeBaseCleanupEvent>builder().body(event).build(); }
    @Test void mismatchedOrActiveOrMissingOwnerCannotDeleteResources() {
        var consumer=consumer();
        for (var owner : java.util.List.of(KnowledgeBaseDO.builder().id("kb").collectionName("other").deleted(1).build(),
                KnowledgeBaseDO.builder().id("kb").collectionName("space").deleted(0).build())) {
            when(bases.selectIncludingDeleted("kb")).thenReturn(owner);
            assertThrows(RuntimeException.class,() -> consumer.onMessage(message()));
        }
        when(bases.selectIncludingDeleted("kb")).thenReturn(null);
        assertThrows(RuntimeException.class,() -> consumer.onMessage(message())); verifyNoInteractions(files,vectors,postprocessing);
    }
    @Test void repeatedCleanupOnlyUsesTheReservedDeletedCollection() {
        when(bases.selectIncludingDeleted("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").collectionName("space").deleted(1).build());
        var consumer=consumer(); consumer.onMessage(message()); consumer.onMessage(message());
        verify(postprocessing, times(2)).retireKnowledgeBase("kb");
        verify(files,times(2)).deleteKnowledgeSpace("space"); verify(vectors,times(2)).dropVectorSpace("space");
    }
    @Test void storageFailureStillRequestsMqRetry() {
        when(bases.selectIncludingDeleted("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").collectionName("space").deleted(1).build());
        doThrow(new IllegalStateException("offline")).when(files).deleteKnowledgeSpace("space");
        assertThrows(RuntimeException.class,() -> consumer().onMessage(message()));
    }

    @Test void transactionCheckRequiresTheExactDeletedOwner() {
        var checker=new KnowledgeBaseCleanupTransactionChecker(bases,mock(DelegatingTransactionListener.class));
        assertFalse(checker.check(event));
        when(bases.selectIncludingDeleted("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").collectionName("other").deleted(1).build()); assertFalse(checker.check(event));
        when(bases.selectIncludingDeleted("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").collectionName("space").deleted(1).build()); assertTrue(checker.check(event));
    }
}
