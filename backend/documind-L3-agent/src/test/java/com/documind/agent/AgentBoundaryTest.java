package com.documind.agent;

import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.service.AgentChat;
import com.documind.repository.chat.ChatClient;
import com.documind.repository.rerank.ResourceLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.client.KeelClient;
import com.keel.hook.ExecutionContext;
import com.keel.protocol.*;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentBoundaryTest {
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final AgentChat.Turn turn = AgentHooksTest.turn();

    @Test @SuppressWarnings("unchecked")
    void callbacksRequireTheSameTaskAgentSessionUserAndRun() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String,String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var store = new AgentStore(mock(org.jooq.DSLContext.class), redis, json, "agent");
        var task = new AgentTask(turn, "session");
        task.run = "run";
        when(values.get("documind:agent:agent:task:task")).thenReturn(json.writeValueAsString(task));
        var ctx = ExecutionContext.newBuilder().setRequestId("task").setAgentId("agent")
                .setSessionId("session").setUserId("user").setRunId("run").build();
        assertEquals(turn, store.forHook(ctx, false).turn);
        assertThrows(IllegalStateException.class, () -> store.forHook(ctx, true));
        for (var altered : List.of(ctx.toBuilder().setUserId("peer"), ctx.toBuilder().setSessionId("other"),
                ctx.toBuilder().setAgentId("other"), ctx.toBuilder().setRunId("other")))
            assertThrows(IllegalStateException.class, () -> store.forHook(altered.build(), false));
        assertThrows(CancellationException.class, () -> store.forHook(ctx.toBuilder().setRequestId("other").build(), false));
    }

    @Test void unverifiedKeelResultsNeverReachSseAndAlwaysReleaseTheTask() {
        var store = mock(AgentStore.class);
        var sdk = mock(KeelClient.class);
        var input = mock(AgentAttachments.class);
        when(input.prepare(eq(turn), any(), any())).thenReturn(turn);
        when(store.session(eq(turn), any())).thenReturn("ses");
        when(store.load("task")).thenReturn(new AgentTask(turn, "ses"));
        var result = RunResult.newBuilder().setStatus(RunStatus.SUCCESS).setAnswer("no hooks").setRunId("run");
        when(sdk.query("user", "agent", "ses", "latency", "task")).thenReturn(
                List.of(QueryEvent.newBuilder().setType("finish").setResult(result).build()).iterator());
        var call = new KeelAgentChat(sdk, store, "agent", json, input).open(turn);
        assertThrows(IllegalStateException.class, () -> call.execute(s -> {}));
        verify(store).close("task");
    }

    @Test void stopBeforeAdmissionDoesNotAllocateASession() {
        var sdk = mock(KeelClient.class);
        var call = new KeelAgentChat(sdk, mock(AgentStore.class), "agent", json, mock(AgentAttachments.class)).open(turn);
        call.cancel();
        assertThrows(CancellationException.class, () -> call.execute(s -> {}));
        verifyNoInteractions(sdk);
    }

    @Test void acceptedEventTracksCancellableRunIdWithoutOverwritingTerminalResult() {
        var store = mock(AgentStore.class);
        var sdk = mock(KeelClient.class);
        var input = mock(AgentAttachments.class);
        when(input.prepare(eq(turn), any(), any())).thenReturn(turn);
        when(store.session(eq(turn), any())).thenReturn("ses");
        var saved = new AgentTask(turn, "ses");
        saved.run = "run-1";
        saved.approved = cn.hutool.crypto.digest.DigestUtil.sha256Hex("verified answer [来源1]");
        when(store.load("task")).thenReturn(saved);
        var accepted = QueryEvent.newBuilder().setType("accepted")
                .setResult(RunResult.newBuilder().setRunId("run-1").build()).build();
        var meta = QueryEvent.newBuilder().setType("meta")
                .setResult(RunResult.newBuilder().setRunId("run-1").setTraceId("t1").build()).build();
        var finish = QueryEvent.newBuilder().setType("finish")
                .setResult(RunResult.newBuilder().setRunId("run-1").setStatus(RunStatus.SUCCESS)
                        .setAnswer("verified answer [来源1]").build()).build();
        when(sdk.query("user", "agent", "ses", "latency", "task"))
                .thenReturn(List.of(accepted, meta, finish).iterator());
        var reply = new KeelAgentChat(sdk, store, "agent", json, input).open(turn).execute(s -> {});
        assertEquals("run-1", reply.runId());
        assertEquals("verified answer [来源1]", reply.answer());
        verify(sdk, never()).cancel(anyString());
    }

    @Test void streamDropAfterAcceptedCancelsQueuedRun() {
        var store = mock(AgentStore.class);
        var sdk = mock(KeelClient.class);
        var input = mock(AgentAttachments.class);
        when(input.prepare(eq(turn), any(), any())).thenReturn(turn);
        when(store.session(eq(turn), any())).thenReturn("ses");
        var accepted = QueryEvent.newBuilder().setType("accepted")
                .setResult(RunResult.newBuilder().setRunId("run-queued").build()).build();
        when(sdk.query("user", "agent", "ses", "latency", "task"))
                .thenReturn(List.of(accepted).iterator());
        var call = new KeelAgentChat(sdk, store, "agent", json, input).open(turn);
        assertThrows(IllegalStateException.class, () -> call.execute(s -> {}));
        verify(sdk, timeout(2000)).cancel("run-queued");
        verify(store).close("task");
    }

    @Test void attachmentsAreConvertedToBoundedTextBeforeLeavingDocuMind() throws Exception {
        var files = mock(ChatAttachmentService.class);
        var model = mock(ChatClient.class);
        when(files.visionModel()).thenReturn("vision");
        when(files.withImages(anyList(), any())).thenAnswer(c -> c.getArgument(0));
        var call = mock(ChatClient.Call.class);
        when(model.newCall(any())).thenReturn(call);
        doAnswer(c -> {
            c.<ChatClient.DeltaListener>getArgument(0).onDelta("latency chart");
            return null;
        }).when(call).execute(any());
        var prepare = new AgentAttachments(files, model, new ResourceLimiter(2,2,2,2,2,1000,false), json);
        var original = new ChatAttachmentService.Context("""
                [{"file":"Manual","content":"200 ms","resource":"private-ref","truncated":"true"}]
                """, List.of("s3://private"));
        var withImages = new AgentChat.Turn("task","conv","user","latency",List.of("kb"),
                original,turn.deadline());
        var clean = prepare.prepare(withImages, new AtomicReference<>(), () -> {});
        assertTrue(clean.attachments().imageRefs().isEmpty());
        assertFalse(json.writeValueAsString(clean).contains("private"));
        var parts = json.readTree(clean.attachments().text());
        assertEquals("200 ms", parts.get(0).path("content").asText());
        assertTrue(parts.get(0).path("truncated").asBoolean());
        assertEquals("latency chart", parts.get(1).path("content").asText());
        verify(call).cancel();
    }
}
