package com.documind.rag.attachment;

import com.documind.repository.chat.ChatClient;
import com.documind.repository.rerank.ResourceLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static com.documind.rag.attachment.AttachmentEvidence.citedAttachments;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AttachmentEvidenceTest {
    private final ObjectMapper json = new ObjectMapper();

    private String prepare(List<String> names, String description) throws Exception {
        var files = mock(ChatAttachmentService.class);
        var model = mock(ChatClient.class);
        var call = mock(ChatClient.Call.class);
        when(files.visionModel()).thenReturn("vision");
        when(files.withImages(anyList(), any())).thenAnswer(c -> c.getArgument(0));
        when(model.newCall(any())).thenReturn(call);
        doAnswer(c -> {
            c.<ChatClient.DeltaListener>getArgument(0).onDelta(description);
            return null;
        }).when(call).execute(any());
        var refs = names.stream().map(name -> "private://" + name).toList();
        var raw = new ChatAttachmentService.Context("""
                [{"file":"notes.txt","content":"unrelated","resource":"private://doc"}]
                """, refs, names);
        var prepared = new AttachmentEvidence(files, model, new ResourceLimiter(2, 2, 2, 2, 2, 1000, false))
                .prepare(raw, new AtomicReference<>(), () -> {});
        verify(model).newCall(any());
        assertTrue(prepared.imageRefs().isEmpty());
        assertTrue(prepared.imageNames().isEmpty());
        assertFalse(prepared.text().contains("private://"));
        return prepared.text();
    }

    @Test void onlyRealImageEvidenceCanBeReferredToByAnAlias() throws Exception {
        var files = prepare(List.of("chart.png"), "latency 12 ms");
        for (String phrase : List.of("图片附件", "上传的图片", "图中显示", "Image Attachment", "the uploaded image")) {
            var selected = citedAttachments(phrase + " 12 ms", files);
            assertEquals(1, selected.size());
            var image = json.readTree(selected.get(0));
            assertEquals("chart.png", image.path("file").asText());
            assertEquals("latency 12 ms", image.path("content").asText());
            assertFalse(image.path("cited_as").asText().isBlank());
        }
        assertTrue(citedAttachments("Another image.png", files).isEmpty());
        assertTrue(citedAttachments("The image attachment shows 12 ms.",
                """
                [{"file":"manual.png","content":"ordinary document"}]
                """).isEmpty());
    }

    @Test void oneBatchBindsOnlyTheNamedImagesWhenTheDescriptionsAlign() throws Exception {
        var files = prepare(List.of("chart.png", "old-chart.png"), "[\"early\", \"late\"]");
        assertTrue(citedAttachments("The image attachment shows 12 ms.", files).isEmpty());
        assertTrue(citedAttachments("图中显示 12 ms。", files).isEmpty());
        var selected = citedAttachments("See old-chart.png", files);
        assertEquals(1, selected.size());
        assertEquals("late", json.readTree(selected.get(0)).path("content").asText());
        assertEquals(2, citedAttachments("chart.png, old-chart.png", files).size());
    }

    @Test void duplicateImageNamesCannotIdentifyOneMemberOfTheBatch() throws Exception {
        var files = prepare(List.of("chart.png", "chart.png"), "[\"early\", \"late\"]");
        assertTrue(citedAttachments("See chart.png", files).isEmpty());
        assertEquals(1, citedAttachments("这些图片显示两次测量。", files).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"combined description", "[\"only one\"]", "[\"ok\",null]", "[\"a\",\"b\"] extra"})
    void ambiguousVisionOutputCannotBeAttributedToAnIndividualImage(String response) throws Exception {
        var files = prepare(List.of("first.png", "second.png"), response);
        assertTrue(citedAttachments("See first.png", files).isEmpty());
        assertTrue(citedAttachments("图中显示 12 ms。", files).isEmpty());
        assertEquals(1, citedAttachments("The uploaded images show 12 ms.", files).size());
    }
}
