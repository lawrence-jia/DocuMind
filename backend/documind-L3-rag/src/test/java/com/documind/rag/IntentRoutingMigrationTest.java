package com.documind.rag;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.rag.core.intent.*;
import com.documind.rag.core.guidance.*;
import com.documind.rag.dto.SubQuestionIntent;
import com.documind.rag.enums.IntentKind;
import com.documind.rag.service.IntentRoutingService;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IntentRoutingMigrationTest {
    @Test void explicitSelectionCannotBeExpandedByClassifier() {
        var catalog=mock(KnowledgeBaseCatalog.class); var resolver=mock(IntentResolver.class); var guidance=mock(IntentGuidanceService.class);
        when(catalog.requireReady("chosen")).thenReturn(new KnowledgeBaseCatalog.Scope("chosen","已选库","chosen_collection","embedding-a"));
        var outside=IntentNode.builder().id("outside").kind(IntentKind.KB).collectionNames(List.of("other_collection")).build();
        when(resolver.resolve(anyList(),any(),anySet(),anyString())).thenReturn(List.of(new SubQuestionIntent("问题",List.of(new NodeScore(outside,0.9)))));
        when(guidance.detectAmbiguity(anyString(),anyList(),any(),anyString())).thenReturn(GuidanceDecision.none());
        var result=new IntentRoutingService(catalog,resolver,guidance).route(List.of("chosen"),List.of("问题"),"问题",r->"[]","model");
        assertEquals(List.of("chosen"),result.targets().stream().map(x->x.kbId()).toList());
        verify(catalog,never()).listReady();
    }
    @Test void automaticNoMatchAsksForScopeInsteadOfSearchingAllLibraries() {
        var catalog=mock(KnowledgeBaseCatalog.class); var resolver=mock(IntentResolver.class); var guidance=mock(IntentGuidanceService.class);
        when(catalog.listReady()).thenReturn(List.of(new KnowledgeBaseCatalog.Scope("a","库","collection","embedding")));
        when(resolver.resolve(anyList(),any(),anySet(),anyString())).thenReturn(List.of(new SubQuestionIntent("问题",List.of())));
        when(guidance.detectAmbiguity(anyString(),anyList(),any(),anyString())).thenReturn(GuidanceDecision.none());
        var result=new IntentRoutingService(catalog,resolver,guidance).route(List.of(),List.of("问题"),"问题",r->"[]","model");
        assertNotNull(result.reply()); assertTrue(result.targets().isEmpty());
    }
    @Test void clarificationHasNoRetrievalTargets() {
        var catalog=mock(KnowledgeBaseCatalog.class); var resolver=mock(IntentResolver.class); var guidance=mock(IntentGuidanceService.class);
        when(catalog.listReady()).thenReturn(List.of()); when(resolver.resolve(anyList(),any(),anySet(),anyString())).thenReturn(List.of());
        when(guidance.detectAmbiguity(anyString(),anyList(),any(),anyString())).thenReturn(GuidanceDecision.prompt("请选择主题"));
        var result=new IntentRoutingService(catalog,resolver,guidance).route(List.of(),List.of("问题"),"问题",r->"[]","model");
        assertEquals("请选择主题",result.reply()); assertTrue(result.targets().isEmpty());
    }
}
