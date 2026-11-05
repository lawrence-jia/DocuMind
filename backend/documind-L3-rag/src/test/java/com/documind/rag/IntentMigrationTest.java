package com.documind.rag;

import com.documind.rag.core.intent.*;
import com.documind.rag.core.prompt.PromptTemplateLoader;
import com.documind.rag.dao.entity.IntentNodeDO;
import com.documind.rag.dao.mapper.IntentNodeMapper;
import com.documind.rag.enums.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IntentMigrationTest {
    private IntentNodeDO node(String code, String parent, int level) {
        return IntentNodeDO.builder().intentCode(code).name(code).parentCode(parent).level(level).kind(0)
            .collectionName("company").collectionNames(List.of("company")).examples("[\"报销\"]").enabled(1).deleted(0).build();
    }
    @Test void migratesIntegerEnumsAndJsonExamplesAndAcceptsOnlyKnownFiniteScores() {
        var mapper=mock(IntentNodeMapper.class); var templates=mock(PromptTemplateLoader.class); var cache=mock(IntentTreeCacheManager.class);
        when(mapper.selectList(any())).thenReturn(List.of(node("root",null,0),node("leaf","root",1)));
        when(templates.render(anyString(),anyMap())).thenReturn("分类提示");
        var classifier=new DefaultIntentClassifier(mapper,templates,cache);
        var scores=classifier.classifyTargets("报销", r -> "[{\"id\":\"leaf\",\"score\":0.9},{\"id\":\"unknown\",\"score\":1}]", Set.of("company"),"model");
        assertEquals(1,scores.size()); assertEquals(IntentKind.KB,scores.get(0).getNode().getKind());
        assertEquals(List.of("报销"),scores.get(0).getNode().getExamples());
    }
    @Test void cannotClassifyOutsideAllowedCollections() {
        var mapper=mock(IntentNodeMapper.class); var templates=mock(PromptTemplateLoader.class); var cache=mock(IntentTreeCacheManager.class);
        when(mapper.selectList(any())).thenReturn(List.of(node("leaf",null,0)));
        var classifier=new DefaultIntentClassifier(mapper,templates,cache);
        assertTrue(classifier.classifyTargets("报销", r -> { fail("不应调用模型"); return "[]"; }, Set.of("other"),"model").isEmpty());
    }
    @Test void missingOrDisabledParentDoesNotPromoteChildToRoot() {
        var mapper=mock(IntentNodeMapper.class); var templates=mock(PromptTemplateLoader.class); var cache=mock(IntentTreeCacheManager.class);
        when(mapper.selectList(any())).thenReturn(List.of(node("leaf","disabled-root",1)));
        var classifier=new DefaultIntentClassifier(mapper,templates,cache);
        assertTrue(classifier.classifyTargets("报销", r -> { fail("不应调用模型"); return "[]"; },Set.of("company"),"model").isEmpty());
    }
    @Test void cancellationIsNotDowngradedToAnEmptyIntent() {
        var mapper=mock(IntentNodeMapper.class); var templates=mock(PromptTemplateLoader.class); var cache=mock(IntentTreeCacheManager.class);
        when(mapper.selectList(any())).thenReturn(List.of(node("leaf",null,0)));
        when(templates.render(anyString(),anyMap())).thenReturn("分类提示");
        var classifier=new DefaultIntentClassifier(mapper,templates,cache);
        assertThrows(java.util.concurrent.CancellationException.class, () -> classifier.classifyTargets("报销",r -> {throw new java.util.concurrent.CancellationException();},Set.of("company"),"model"));
    }
    @Test void cachedIntentNodesRoundTripWithoutDerivedPropertyErrors() throws Exception {
        var json=new ObjectMapper();
        var node=IntentNode.builder().id("leaf").kind(IntentKind.KB).level(IntentLevel.TOPIC).collectionNames(List.of("company")).build();
        var decoded=json.readValue(json.writeValueAsString(List.of(node)),new TypeReference<List<IntentNode>>(){});
        assertEquals("leaf",decoded.get(0).getId()); assertEquals(IntentKind.KB,decoded.get(0).getKind());
    }
}
