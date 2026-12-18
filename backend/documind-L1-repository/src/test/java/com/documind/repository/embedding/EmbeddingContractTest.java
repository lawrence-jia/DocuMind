package com.documind.repository.embedding;

import com.documind.repository.embedding.client.OllamaEmbeddingClient;
import com.documind.repository.embedding.client.OpenAiEmbeddingClient;
import com.documind.foundation.exceptions.ServiceException;
import com.google.gson.JsonParser;
import okio.Buffer;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.embedding.impl.RoutingEmbeddingService;
import okhttp3.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class EmbeddingContractTest {
    @Test void bgeUsesNativeDimensionsAndChecksResponseLength() {
        var model = candidate();
        model.setUrl("https://api.siliconflow.cn/v1/");
        model.setApiKey("test-key");
        model.setModel("BAAI/bge-m3");
        model.setDimension(1024);
        model.setSendDimensions(false);
        var http = new OkHttpClient.Builder().addInterceptor(chain -> {
            Request request = chain.request();
            assertEquals("https://api.siliconflow.cn/v1/embeddings", request.url().toString());
            assertEquals("Bearer test-key", request.header("Authorization"));
            Buffer buffer = new Buffer();
            request.body().writeTo(buffer);
            var body = JsonParser.parseString(buffer.readUtf8()).getAsJsonObject();
            assertEquals(model.getModel(), body.get("model").getAsString());
            assertFalse(body.has("dimensions"));
            assertEquals("float", body.get("encoding_format").getAsString());
            assertEquals("[\"中文\",\"English\"]", body.get("input").toString());
            String zeros = ",0".repeat(1023);
            String json = "{\"usage\":{\"total_tokens\":9},\"data\":[{\"index\":1,\"embedding\":[2" + zeros
                    + "]},{\"index\":0,\"embedding\":[1" + zeros + "]}]}";
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ResponseBody.create(json, MediaType.get("application/json"))).build();
        }).build();
        var batch = new OpenAiEmbeddingClient(http).embedWithUsage(List.of("中文", "English"), model);
        assertEquals(9, batch.tokens());
        var results = batch.vectors();
        assertEquals(1024, results.get(0).size());
        assertEquals(1f, results.get(0).get(0));
        assertEquals(2f, results.get(1).get(0));
    }

    @Test void openAiRejectsMissingKeysAndDoesNotEchoUpstreamErrors() {
        var model = candidate();
        var http = new OkHttpClient.Builder().addInterceptor(chain -> {
            assertEquals("Bearer test-key", chain.request().header("Authorization"));
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(429)
                    .message("rate limited").body(ResponseBody.create("private input", MediaType.get("text/plain"))).build();
        }).build();
        var client = new OpenAiEmbeddingClient(http);
        assertThrows(ServiceException.class, () -> client.embed("private input", model));
        model.setApiKey("test-key");
        var error = assertThrows(ServiceException.class, () -> client.embed("private input", model));
        assertTrue(error.getMessage().contains("429"));
        assertFalse(error.getMessage().contains("private input"));
        assertFalse(error.getMessage().contains("test-key"));
    }

    AiModelProperties.ModelCandidate candidate() {
        var c=new AiModelProperties.ModelCandidate(); c.setDimension(2); c.setModel("test"); c.setUrl("http://localhost"); return c;
    }
    List<List<Float>> response(String json,List<String> texts) {
        var http=new OkHttpClient.Builder().addInterceptor(chain -> new Response.Builder().request(chain.request())
                .protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(ResponseBody.create(json,MediaType.get("application/json"))).build()).build();
        return new OllamaEmbeddingClient(http).embedBatch(texts,candidate());
    }
    @Test void responseIndicesRestoreInputOrder() {
        assertEquals(List.of(List.of(1f,2f),List.of(3f,4f)),response("{\"data\":[{\"index\":1,\"embedding\":[3,4]},{\"index\":0,\"embedding\":[1,2]}]}",List.of("a","b")));
    }
    @Test void shortVectorCannotBePaddedToSuccess() {
        assertThrows(RuntimeException.class,() -> response("{\"data\":[{\"index\":0,\"embedding\":[1]}]}",List.of("a")));
    }
    @Test void missingDuplicateFractionalAndOutOfRangeIndicesAreRejected() {
        for (String index : List.of("-1","1","0.5","\"0\""))
            assertThrows(RuntimeException.class,() -> response("{\"data\":[{\"index\":"+index+",\"embedding\":[1,2]}]}",List.of("a")));
        assertThrows(RuntimeException.class,() -> response("{\"data\":[{\"embedding\":[1,2]}]}",List.of("a")));
        assertThrows(RuntimeException.class,() -> response("{\"data\":[{\"index\":0,\"embedding\":[1,2]},{\"index\":0,\"embedding\":[3,4]}]}",List.of("a","b")));
    }
    @Test void nullAndOverflowResponseElementsAreRejected() {
        for(String value:List.of("null","1e100","\"NaN\""))
            assertThrows(RuntimeException.class,() -> response("{\"data\":[{\"index\":0,\"embedding\":["+value+",2]}]}",List.of("a")));
    }
    @Test void orchestrationRejectsInvalidNumbersFromAnyProvider() {
        var model=mock(EmbeddingService.class); var service=new ChunkEmbeddingService(model);
        var items=List.of(new ChunkEmbeddingService.ChunkItem("a",0,"text",Map.of()));
        for(Float value:Arrays.asList(null,Float.NaN,Float.POSITIVE_INFINITY,Float.NEGATIVE_INFINITY)) {
            when(model.embedBatch(anyList(),anyString())).thenReturn(List.of(Arrays.asList(value,1f)));
            assertThrows(RuntimeException.class,() -> service.embedChunks(items,"test",2));
        }
    }
    @Test void batchesRespectCountAndUnicodeCharacterBudgetAndKeepOrder() {
        var registry=mock(EmbeddingModelRegistry.class); var client=mock(EmbeddingClient.class); var props=new AiModelProperties();
        props.setEmbeddingBatchSize(2); props.setEmbeddingBatchMaxChars(3);
        when(registry.resolve("test")).thenReturn(new EmbeddingModelRegistry.ResolvedModel(candidate(),client));
        when(client.embedBatch(anyList(),any())).thenAnswer(call -> ((List<String>)call.getArgument(0)).stream().map(t -> List.of((float)t.codePointCount(0,t.length()))).toList());
        var router=new RoutingEmbeddingService(registry,props);
        assertEquals(List.of(List.of(2f),List.of(1f),List.of(2f),List.of(1f)),router.embedBatch(List.of("ab","😀","cd","e"),"test"));
        verify(client).embedBatch(eq(List.of("ab","😀")),any());
        verify(client).embedBatch(eq(List.of("cd","e")),any());
    }
    @Test void oversizedSingleChunkFailsBeforeFirstBatchAndFailureDoesNotRetry() {
        var registry=mock(EmbeddingModelRegistry.class); var client=mock(EmbeddingClient.class); var props=new AiModelProperties();
        props.setEmbeddingBatchSize(1); props.setEmbeddingBatchMaxChars(3);
        when(registry.resolve("test")).thenReturn(new EmbeddingModelRegistry.ResolvedModel(candidate(),client));
        var router=new RoutingEmbeddingService(registry,props);
        assertThrows(RuntimeException.class,() -> router.embedBatch(List.of("a","long"),"test")); verifyNoInteractions(client);
        when(client.embedBatch(anyList(),any())).thenThrow(new IllegalStateException("offline"));
        assertThrows(RuntimeException.class,() -> router.embedBatch(List.of("a","b"),"test")); verify(client,times(1)).embedBatch(anyList(),any());
    }
    @Test void textBudgetSplitsBatchBeforeCountLimit() {
        var registry=mock(EmbeddingModelRegistry.class); var client=mock(EmbeddingClient.class); var props=new AiModelProperties();
        props.setEmbeddingBatchSize(32); props.setEmbeddingBatchMaxChars(3);
        when(registry.resolve("test")).thenReturn(new EmbeddingModelRegistry.ResolvedModel(candidate(),client));
        when(client.embedBatch(anyList(),any())).thenReturn(List.of(List.of(1f,2f)));
        var router=new RoutingEmbeddingService(registry,props); router.embedBatch(List.of("ab","cd"),"test");
        verify(client).embedBatch(eq(List.of("ab")),any()); verify(client).embedBatch(eq(List.of("cd")),any());
    }
    @Test void concurrentRequestsAreBoundedAndFailureReleasesPermit() throws Exception {
        var registry=mock(EmbeddingModelRegistry.class); var client=mock(EmbeddingClient.class); var props=new AiModelProperties(); props.setEmbeddingMaxConcurrent(1);
        when(registry.resolve("test")).thenReturn(new EmbeddingModelRegistry.ResolvedModel(candidate(),client));
        var entered=new java.util.concurrent.CountDownLatch(1); var secondEntered=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        when(client.embedBatch(eq(List.of("a")),any())).thenAnswer(call -> { entered.countDown(); assertTrue(release.await(3,java.util.concurrent.TimeUnit.SECONDS)); throw new IllegalStateException("failed"); });
        when(client.embedBatch(eq(List.of("b")),any())).thenAnswer(call -> { secondEntered.countDown(); return List.of(List.of(1f,2f)); });
        var router=new RoutingEmbeddingService(registry,props); var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first=pool.submit(() -> router.embedBatch(List.of("a"),"test")); assertTrue(entered.await(3,java.util.concurrent.TimeUnit.SECONDS));
            var second=pool.submit(() -> router.embedBatch(List.of("b"),"test"));
            assertFalse(secondEntered.await(150,java.util.concurrent.TimeUnit.MILLISECONDS)); release.countDown();
            assertThrows(java.util.concurrent.ExecutionException.class,() -> first.get(3,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(List.of(List.of(1f,2f)),second.get(3,java.util.concurrent.TimeUnit.SECONDS));
        } finally { release.countDown(); pool.shutdownNow(); }
    }

}
