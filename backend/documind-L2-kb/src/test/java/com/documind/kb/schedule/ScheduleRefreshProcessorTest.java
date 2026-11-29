package com.documind.kb.schedule;

import com.documind.kb.dao.entity.*;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.service.KnowledgeDocumentService;
import com.documind.kb.service.impl.KnowledgeDocumentTaskService;
import com.documind.kb.mq.event.KnowledgeDocumentChunkEvent;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.storage.dto.StoredFileDTO;
import com.documind.repository.storage.fetcher.RemoteFileFetcher;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import java.nio.file.*;
import java.util.Date;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = org.mockito.quality.Strictness.LENIENT)
class ScheduleRefreshProcessorTest {
    @Mock KnowledgeBaseMapper kbMapper;
    @Mock KnowledgeDocumentService documentService;
    @Mock FileStorageService files;
    @Mock RemoteFileFetcher remote;
    @Mock ScheduleLockManager locks;
    @Mock ScheduleStateManager states;
    @Mock KnowledgeDocumentTaskService tasks;
    @Mock KnowledgeFileCleanupJob cleanup;
    @Mock com.documind.doc.parser.DocumentExtractor documentParser;
    @InjectMocks ScheduleRefreshProcessor processor;
    final ScheduleLockLease lease = new ScheduleLockLease("schedule", "token");
    ScheduleStateManager.Started started;
    StoredFileDTO candidate;
    Path temp;

    @BeforeEach void setup() throws Exception {
        when(documentParser.detectSupportedType(any(), any(), any())).thenReturn("text/plain");
        var document = KnowledgeDocumentDO.builder().id("doc").kbId("kb").docName("old.txt")
                .sourceLocation("https://example.test/file").build();
        var schedule = KnowledgeDocumentScheduleDO.builder().id("schedule").cronExpr("0 */5 * * * *").build();
        var exec = KnowledgeDocumentScheduleExecDO.builder().id("exec").docId("doc").startTime(new Date())
                .deadline(new Date(System.currentTimeMillis()+60_000)).build();
        started = new ScheduleStateManager.Started(document,schedule,exec);
        when(states.begin(lease)).thenReturn(started);
        when(locks.startHeartbeat(eq(lease), any(Date.class))).thenReturn(mock(ScheduleLockManager.ScheduleLockHeartbeat.class));
        temp = Files.createTempFile("kb1011-", ".txt"); Files.writeString(temp,"new text");
        when(remote.fetchIfChanged(anyString(),isNull(),isNull(),isNull(),anyString()))
                .thenReturn(RemoteFileFetcher.RemoteFetchResult.changed(temp,8,"text/plain","new.txt","hash","etag",null));
        when(kbMapper.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").collectionName("space").build());
        when(states.stage(eq(lease),eq("exec"),eq("space"),any())).thenReturn("space/refresh-exec");
        candidate = StoredFileDTO.builder().url("space/refresh-exec").originalFilename("new.txt").size(8L).build();
        when(files.uploadAtKey(anyString(),any(),eq(8L),eq("new.txt"),eq("text/plain"))).thenReturn(candidate);
        when(tasks.prepare(same(document),eq("system"))).thenReturn(KnowledgeDocumentChunkEvent.builder().docId("doc").taskVersion(1L).build());
    }
    @AfterEach void cleanTemp() throws Exception { Files.deleteIfExists(temp); }
    @Test void publicationIsTheOnlySuccessWrite() {
        when(documentService.executeRefresh(any(),same(candidate))).thenReturn(true);
        processor.process(lease);
        verify(tasks).accept(argThat(e -> "exec".equals(e.getTaskId())),eq(lease));
        verify(states,never()).markFailedIfOwned(any(),any(),anyString());
        verify(cleanup).request("doc"); verify(locks).release(lease);
        verify(files,never()).deleteByUrl(any());
    }
    @Test void modelFailureEndsExecutionAndSchedulesCleanup() {
        processor.process(lease);
        verify(states).markFailedIfOwned(eq(lease),any(),contains("失败"));
        verify(cleanup).request("doc");
    }
    @Test void downloadFailureIsRecordedBeforeAnyTaskExists() {
        when(remote.fetchIfChanged(anyString(),isNull(),isNull(),isNull(),anyString())).thenThrow(new IllegalStateException("HTTP failed"));
        processor.process(lease);
        verify(states).markFailedIfOwned(eq(lease),any(),eq("HTTP failed"));
        verifyNoInteractions(tasks,files); verify(cleanup).request("doc");
    }
    @Test void candidateIsRegisteredBeforeUploadEvenIfUploadFails() {
        when(files.uploadAtKey(anyString(),any(),anyLong(),anyString(),anyString())).thenThrow(new IllegalStateException("PUT failed"));
        processor.process(lease);
        var order=inOrder(states,files,cleanup);
        order.verify(states).stage(eq(lease),eq("exec"),eq("space"),any());
        order.verify(files).uploadAtKey(eq("space/refresh-exec"),any(),eq(8L),eq("new.txt"),eq("text/plain"));
        order.verify(states).markFailedIfOwned(eq(lease),any(),eq("PUT failed"));
        order.verify(cleanup).request("doc"); verifyNoInteractions(tasks);
    }
    @Test void lostLeasePreventsUploading() {
        when(states.stage(any(),anyString(),anyString(),any())).thenThrow(new IllegalStateException("lost lease"));
        processor.process(lease); verifyNoInteractions(files,tasks); verify(cleanup).request("doc");
    }
    @Test void unchangedSourceDoesNotUploadOrEmbed() {
        when(remote.fetchIfChanged(anyString(),isNull(),isNull(),isNull(),anyString()))
                .thenReturn(RemoteFileFetcher.RemoteFetchResult.skipped("HTTP 304","etag",null,null));
        processor.process(lease);
        verify(states).markSkippedIfOwned(eq(lease),any(),any(RemoteFileFetcher.RemoteFetchResult.class));
        verifyNoInteractions(files,tasks,documentService);
    }
    @Test void expiredLocalDownloadIsInterruptedAndEnded() throws Exception {
        started.execution().setDeadline(new Date(0));
        var entered=new CountDownLatch(1);
        when(remote.fetchIfChanged(anyString(),isNull(),isNull(),isNull(),anyString())).thenAnswer(call -> {
            entered.countDown(); new CountDownLatch(1).await(); return null;
        });
        var executor=Executors.newSingleThreadExecutor();
        try {
            var future=executor.submit(() -> processor.process(lease));
            assertTrue(entered.await(5,TimeUnit.SECONDS)); processor.interruptExpired(); future.get(5,TimeUnit.SECONDS);
            verify(states).markFailedIfOwned(eq(lease),any(),nullable(String.class)); verify(cleanup).request("doc");
        } finally { executor.shutdownNow(); }
    }
}
