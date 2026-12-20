package com.documind.repository.chat;

import com.documind.foundation.exceptions.ServiceException;
import com.documind.repository.chat.client.OpenAiCompatibleChatAdapter;
import com.documind.repository.embedding.config.AiModelProperties.ChatModelCandidate;
import com.google.gson.*;
import com.sun.net.httpserver.*;
import okhttp3.*;
import org.junit.jupiter.api.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class OpenAiCompatibleChatAdapterTest {
    HttpServer server;
    ExecutorService serverWorkers, callers;
    OkHttpClient http;
    OpenAiCompatibleChatAdapter adapter;
    ChatModelCandidate model;
    volatile HttpHandler handler;
    final AtomicInteger requests = new AtomicInteger();
    final Queue<CountDownLatch> gates = new ConcurrentLinkedQueue<>();

    @BeforeEach void setup() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverWorkers = Executors.newCachedThreadPool();
        callers = Executors.newSingleThreadExecutor();
        server.setExecutor(serverWorkers);
        handler = exchange -> respond(exchange, 200, "text/event-stream", completeStream());
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            try { handler.handle(exchange); }
            finally { exchange.close(); }
        });
        server.start();
        http = new OkHttpClient();
        adapter = new OpenAiCompatibleChatAdapter(http);
        model = new ChatModelCandidate();
        model.setId("alias");
        model.setProtocol("openai-compatible");
        model.setModel("actual-model");
        model.setUrl(origin() + "/v1");
        model.setApiKey("test-only-key");
    }

    @AfterEach void cleanup() throws InterruptedException {
        gates.forEach(CountDownLatch::countDown);
        callers.shutdownNow();
        server.stop(0);
        serverWorkers.shutdownNow();
        http.connectionPool().evictAll();
        http.dispatcher().executorService().shutdownNow();
        assertTrue(callers.awaitTermination(5, TimeUnit.SECONDS));
        assertTrue(serverWorkers.awaitTermination(5, TimeUnit.SECONDS));
    }

    String origin() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
    ChatRequest request() {
        return new ChatRequest("alias", List.of(
                new ChatMessage(ChatMessage.Role.SYSTEM, "只根据证据回答"),
                new ChatMessage(ChatMessage.Role.USER, "问题😀"),
                new ChatMessage(ChatMessage.Role.ASSISTANT, "之前的回答")), 123);
    }
    ChatClient.Call call() { return adapter.newCall(request(), model); }
    CountDownLatch gate() {
        var latch = new CountDownLatch(1);
        gates.add(latch);
        return latch;
    }
    void await(CountDownLatch gate) throws IOException {
        try {
            if (!gate.await(10, TimeUnit.SECONDS)) throw new IOException("test gate timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("test interrupted");
        }
    }
    void respond(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); }
    }
    void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
    String event(String data) { return "data: " + data + "\n\n"; }
    String chunk(String content, String finish) {
        var delta = new JsonObject();
        if (content != null) delta.addProperty("content", content);
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("delta", delta);
        if (finish == null) choice.add("finish_reason", JsonNull.INSTANCE);
        else choice.addProperty("finish_reason", finish);
        var choices = new JsonArray();
        choices.add(choice);
        var result = new JsonObject();
        result.add("choices", choices);
        return event(result.toString());
    }
    String done() { return event("[DONE]"); }
    String completeStream() { return chunk("你好", null) + chunk("😀", "stop") + done(); }
    String execute() {
        var answer = new StringBuilder();
        call().execute(answer::append);
        return answer.toString();
    }
    void serve(String stream) { handler = exchange -> respond(exchange, 200, "text/event-stream", stream); }
    void assertSanitized(Throwable error) {
        assertFalse(error.toString().contains("test-only-key"));
        assertFalse(error.toString().contains("private-provider-detail"));
        assertNull(error.getCause());
    }

    @Test void configuredRequestUsesBasePathBearerRealModelAndLowercaseRoles() {
        var path = new AtomicReference<String>();
        var authorization = new AtomicReference<String>();
        var accept = new AtomicReference<String>();
        var method = new AtomicReference<String>();
        var body = new AtomicReference<JsonObject>();
        handler = exchange -> {
            path.set(exchange.getRequestURI().getPath());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            accept.set(exchange.getRequestHeaders().getFirst("Accept"));
            method.set(exchange.getRequestMethod());
            body.set(JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject());
            respond(exchange, 200, "text/event-stream; charset=utf-8", completeStream());
        };
        var call = call();
        assertEquals(0, requests.get(), "newCall 不应发起网络请求");
        var answer = new StringBuilder();
        call.execute(answer::append);
        assertEquals("你好😀", answer.toString());
        assertEquals("/v1/chat/completions", path.get());
        assertEquals("POST", method.get());
        assertEquals("Bearer test-only-key", authorization.get());
        assertEquals("text/event-stream", accept.get());
        assertEquals("actual-model", body.get().get("model").getAsString());
        assertTrue(body.get().get("stream").getAsBoolean());
        assertEquals(123, body.get().get("max_tokens").getAsInt());
        assertFalse(body.get().has("apiKey"));
        assertFalse(body.get().has("reasoning_effort"));
        var messages = body.get().getAsJsonArray("messages");
        assertEquals(List.of("system", "user", "assistant"), messages.asList().stream()
                .map(item -> item.getAsJsonObject().get("role").getAsString()).toList());
        assertEquals("问题😀", messages.get(1).getAsJsonObject().get("content").getAsString());
    }

    @Test void visionImagesBecomeOpenAiContentPartsOnlyAtTheProviderBoundary() {
        model.setSupportsImages(true);
        var body = new AtomicReference<JsonObject>();
        handler = exchange -> {
            body.set(JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject());
            respond(exchange,200,"text/event-stream",completeStream());
        };
        var request=new ChatRequest("alias",List.of(new ChatMessage(ChatMessage.Role.USER,"分析图片",List.of("data:image/png;base64,AQID"))),123);
        adapter.newCall(request,model).execute(delta -> {});
        var parts=body.get().getAsJsonArray("messages").get(0).getAsJsonObject().getAsJsonArray("content");
        assertEquals("分析图片",parts.get(0).getAsJsonObject().get("text").getAsString());
        assertEquals("data:image/png;base64,AQID",parts.get(1).getAsJsonObject().getAsJsonObject("image_url").get("url").getAsString());
        assertFalse(body.get().toString().contains("resource://"));
        model.setSupportsImages(false);
        assertThrows(RuntimeException.class,()->adapter.newCall(request,model).execute(delta -> {}));
        model.setSupportsImages(true);
        var unresolved=new ChatRequest("alias",List.of(new ChatMessage(ChatMessage.Role.USER,"分析",List.of("resource://AAAAAAAAAAAAAAAAAAAAAA"))),123);
        assertThrows(RuntimeException.class,()->adapter.newCall(unresolved,model).execute(delta -> {}));
        assertEquals(1,requests.get());
    }

    @Test void trailingSlashAndCustomPrefixArePreservedAndAlternativeTokenFieldWorks() {
        model.setUrl(origin() + "/gateway/v1/");
        model.setMaxTokensField("max_completion_tokens");
        var body = new AtomicReference<JsonObject>();
        var path = new AtomicReference<String>();
        handler = exchange -> {
            path.set(exchange.getRequestURI().getPath());
            body.set(JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject());
            respond(exchange, 200, "text/event-stream", completeStream());
        };
        assertEquals("你好😀", execute());
        assertEquals("/gateway/v1/chat/completions", path.get());
        assertEquals(123, body.get().get("max_completion_tokens").getAsInt());
        assertFalse(body.get().has("max_tokens"));
    }

    @Test void reasoningEffortIsOptInPerRequest() {
        var body = new AtomicReference<JsonObject>();
        handler = exchange -> {
            body.set(JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject());
            respond(exchange, 200, "text/event-stream", completeStream());
        };
        var finalAnswer = new ChatRequest("alias", request().messages(), 123, 0.0, "none");
        adapter.newCall(finalAnswer, model).execute(delta -> {});
        assertEquals("none", body.get().get("reasoning_effort").getAsString());
        assertFalse(body.get().has("tools"));
    }

    @Test void optionalKeyDoesNotSendAuthorizationHeader() {
        model.setApiKey("");
        var authorization = new AtomicReference<String>();
        handler = exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, 200, "text/event-stream", completeStream());
        };
        assertEquals("你好😀", execute());
        assertNull(authorization.get());
    }

    @Test void deltasArriveBeforeTheModelFinishes() throws Exception {
        var release = gate();
        var received = new CountDownLatch(1);
        handler = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                write(out, chunk("第一段", null));
                await(release);
                write(out, chunk("最后一段", "stop") + done());
            }
        };
        var answer = new StringBuilder();
        var future = callers.submit(() -> call().execute(text -> {
            answer.append(text);
            received.countDown();
        }));
        assertTrue(received.await(3, TimeUnit.SECONDS));
        assertFalse(future.isDone());
        release.countDown();
        future.get(3, TimeUnit.SECONDS);
        assertEquals("第一段最后一段", answer.toString());
    }

    @Test void crlfMultilineDataCommentsAndUsageOnlyChunkAreSupported() {
        serve(": keepalive\r\nevent: message\r\nid: ignored\r\n"
                + "data: {\"choices\":[\r\n"
                + "data: {\"index\":0,\"delta\":{\"content\":\"汉😀\"},\"finish_reason\":\"stop\"}]}\r\n\r\n"
                + "data: {\"choices\":[],\"usage\":{\"completion_tokens\":2}}\r\n\r\n"
                + "data: [DONE]\r\n\r\n");
        assertEquals("汉😀", execute());
    }

    @Test void cancellationBeforeExecutionNeverReachesTheServer() {
        var call = call();
        call.cancel();
        call.cancel();
        assertThrows(CancellationException.class, () -> call.execute(text -> fail("不应输出")));
        assertEquals(0, requests.get());
        assertThrows(IllegalStateException.class, () -> call.execute(text -> { }));
    }

    @Test void cancellationInterruptsAnActiveBlockingRead() throws Exception {
        var release = gate();
        var received = new CountDownLatch(1);
        handler = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                write(out, chunk("部分回答", null));
                await(release);
            }
        };
        var call = call();
        var future = callers.submit(() -> call.execute(text -> received.countDown()));
        assertTrue(received.await(3, TimeUnit.SECONDS));
        call.cancel();
        call.cancel();
        var error = assertThrows(ExecutionException.class, () -> future.get(3, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, error.getCause());
        assertEquals(1, requests.get());
    }

    @Test void callCannotExecuteTwiceAndCancellationAfterCompletionIsHarmless() {
        var call = call();
        call.execute(text -> { });
        assertThrows(IllegalStateException.class, () -> call.execute(text -> { }));
        call.cancel();
        call.cancel();
        assertEquals(1, requests.get());
    }

    @Test void readTimeoutIsAnOperationalFailureRatherThanCancellation() {
        model.setReadTimeoutSeconds(1);
        model.setCallTimeoutSeconds(10);
        stallAfterHeaders();
        assertSanitized(assertThrows(ServiceException.class, this::execute));
        assertEquals(1, requests.get());
    }

    @Test void totalCallTimeoutIsAnOperationalFailureRatherThanUserCancellation() {
        model.setReadTimeoutSeconds(10);
        model.setCallTimeoutSeconds(1);
        stallAfterHeaders();
        assertSanitized(assertThrows(ServiceException.class, this::execute));
        assertEquals(1, requests.get());
    }

    void stallAfterHeaders() {
        var release = gate();
        handler = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                write(out, ": waiting\n\n");
                await(release);
            }
        };
    }

    @Test void httpFailuresDoNotRetryOrExposeProviderBodies() {
        for (int status : List.of(401, 429, 503)) {
            handler = exchange -> respond(exchange, status, "application/json", "private-provider-detail test-only-key");
            assertSanitized(assertThrows(ServiceException.class, this::execute));
        }
        assertEquals(3, requests.get());
    }

    @Test void retryAfterZeroCannotImplicitlyReplayGeneration() {
        var attempts = new AtomicInteger();
        handler = exchange -> {
            if (attempts.getAndIncrement() == 0) {
                exchange.getResponseHeaders().set("Retry-After", "0");
                respond(exchange, 503, "application/json", "{\"error\":\"temporary\"}");
            } else {
                respond(exchange, 200, "text/event-stream", completeStream());
            }
        };
        var failure = assertThrows(ServiceException.class, this::execute);
        assertTrue(failure.getMessage().contains("HTTP 503"));
        assertEquals(1, requests.get());
    }

    @Test void connectionFailureDoesNotRetryGeneration() {
        handler = HttpExchange::close;
        assertSanitized(assertThrows(ServiceException.class, this::execute));
        assertEquals(1, requests.get());
    }

    @Test void redirectsDoNotForwardTheRequestOrCredentials() {
        handler = exchange -> {
            exchange.getResponseHeaders().set("Location", origin() + "/another-provider");
            respond(exchange, 307, "text/plain", "private-provider-detail");
        };
        assertSanitized(assertThrows(ServiceException.class, this::execute));
        assertEquals(1, requests.get());
    }

    @Test void jsonOrHtmlResponseCannotPretendToBeAStream() {
        for (String type : List.of("application/json", "text/html")) {
            handler = exchange -> respond(exchange, 200, type, "private-provider-detail test-only-key");
            assertSanitized(assertThrows(ServiceException.class, this::execute));
        }
    }

    @Test void http200ErrorEventAndMalformedJsonAreSanitized() {
        for (String data : List.of("{\"error\":{\"message\":\"private-provider-detail test-only-key\"}}",
                "{not valid json private-provider-detail", "[]", "null")) {
            serve(event(data));
            assertSanitized(assertThrows(ServiceException.class, this::execute));
        }
    }

    @Test void prematureEofAndMissingCompletionMarkersAreFailures() {
        for (String stream : List.of(chunk("部分回答", null), chunk("回答", "stop"),
                chunk("回答", null) + done(), done())) {
            serve(stream);
            assertThrows(ServiceException.class, this::execute);
        }
    }

    @Test void truncatedOrFilteredOutputFailsButAlreadyDeliveredTextIsPreserved() {
        for (String reason : List.of("length", "content_filter", "tool_calls", "unknown")) {
            serve(chunk("部分回答", reason) + done());
            var partial = new StringBuilder();
            assertThrows(ServiceException.class, () -> call().execute(partial::append));
            assertEquals("部分回答", partial.toString());
        }
    }

    @Test void toolsRefusalsInvalidChoicesAndNonTextContentAreRejected() {
        for (String data : List.of(
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"id\":\"tool\"}]}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{\"refusal\":\"拒绝\"}}]}",
                "{\"choices\":[{\"index\":1,\"delta\":{\"content\":\"wrong\"}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{\"content\":[]}}]}",
                "{\"choices\":[{\"index\":0}]}", "{\"choices\":{}}")) {
            serve(event(data) + done());
            assertThrows(ServiceException.class, this::execute);
        }
    }

    @Test void emptyToolAndRefusalMetadataDoesNotInvalidateTextOnlyResponse() {
        serve(event("{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"正文\",\"tool_calls\":[],\"refusal\":\"\"},\"finish_reason\":\"stop\"}]}") + done());
        assertEquals("正文", execute());
    }

    @Test void emptyAnswersAndTextAfterFinishCannotBecomeSuccessfulAnswers() {
        for (String stream : List.of(chunk(null, "stop") + done(), chunk(" \t", "stop") + done(),
                chunk("回答", "stop") + chunk("迟到正文", null) + done())) {
            serve(stream);
            assertThrows(ServiceException.class, this::execute);
        }
    }

    @Test void oversizedSingleLineFailsWithoutLeakingItsContents() {
        model.setMaxEventBytes(1024);
        serve(event("private-provider-detail test-only-key" + "x".repeat(2048)));
        assertSanitized(assertThrows(ServiceException.class, this::execute));
    }

    @Test void cumulativeMultilineEventIsBoundedBeforeParsing() {
        model.setMaxEventBytes(1024);
        serve("data: " + "x".repeat(600) + "\ndata: " + "y".repeat(600) + "\n\n");
        var error = assertThrows(ServiceException.class, this::execute);
        assertTrue(error.getMessage().contains("事件超过"));
    }

    @Test void totalResponseLimitAlsoCountsCommentsAndMetadata() {
        model.setMaxEventBytes(1024);
        model.setMaxResponseBytes(1024);
        serve(": " + "x".repeat(700) + "\n: " + "y".repeat(700) + "\n\n");
        var error = assertThrows(ServiceException.class, this::execute);
        assertTrue(error.getMessage().contains("流超过"));
    }

    @Test void callbackFailurePropagatesUnchangedAndClosesTheResponse() {
        var closed = new AtomicInteger();
        var tracking = http.newBuilder().addInterceptor(chain -> {
            Response response = chain.proceed(chain.request());
            ResponseBody delegate = Objects.requireNonNull(response.body());
            return response.newBuilder().body(new ResponseBody() {
                @Override public MediaType contentType() { return delegate.contentType(); }
                @Override public long contentLength() { return delegate.contentLength(); }
                @Override public okio.BufferedSource source() { return delegate.source(); }
                @Override public void close() { closed.incrementAndGet(); delegate.close(); }
            }).build();
        }).build();
        var marker = new IllegalStateException("callback failed");
        var call = new OpenAiCompatibleChatAdapter(tracking).newCall(request(), model);
        assertSame(marker, assertThrows(IllegalStateException.class, () -> call.execute(text -> { throw marker; })));
        assertEquals(1, closed.get());
        assertEquals(1, requests.get());
    }
}
