package com.documind.kb.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.documind.doc.parser.*;
import com.documind.foundation.http.PublicFileHttpClient;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.util.*;

class DocumentAssetResolverTest {
    @Test
    void normalizedTableImagesBecomeBoundAssetsAndCodePayloadsRemainExamples() throws Exception {
        var bytes = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(
                new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB),
                "png",
                bytes);
        String payload =
                "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes.toByteArray());
        String code = "```md\n![example](data:image/png;base64,YWJj)\n```";
        String raw =
                "中文😀 <table><tr><td>图</td></tr><tr><td><img src='"
                        + payload
                        + "'></td></tr></table>\n"
                        + code;
        var source =
                new DocumentExtraction(
                        raw,
                        "enhanced",
                        Map.of(),
                        List.of(
                                new DocumentExtraction.SourceBlock(
                                        0, raw.codePointCount(0, raw.length()), Map.of("page", 1))),
                        List.of());
        var http = mock(PublicFileHttpClient.class);
        var normalized = new ExtractionNormalizer().normalize(source);
        var resolved =
                new DocumentAssetResolver(
                                http, new com.documind.repository.resource.ResourceProperties())
                        .resolve(normalized);
        assertEquals(1, resolved.assets().size());
        assertArrayEquals(bytes.toByteArray(), resolved.assets().get(0).data());
        var bound =
                new ResourceExtractionProcessor(
                                new DocumentAssetResolver(
                                        http,
                                        new com.documind.repository.resource.ResourceProperties()),
                                KnowledgeDocumentExtractionServiceTest.catalog())
                        .prepare(normalized, "kb:kb", false);
        assertFalse(bound.markdown().contains(payload));
        assertTrue(bound.markdown().contains(code));
        assertTrue(bound.markdown().contains("resource://"));
        assertEquals(
                bound.markdown().codePointCount(0, bound.markdown().length()),
                bound.sourceBlocks().get(0).end());
        verifyNoInteractions(http);
    }

    @Test
    void malformedInlineImageCannotPassThroughIntoChunking() {
        var resolver =
                new DocumentAssetResolver(
                        mock(PublicFileHttpClient.class),
                        new com.documind.repository.resource.ResourceProperties());
        var source =
                new DocumentExtraction(
                        "![broken](data:image/png;base64,not_base64)",
                        "simple",
                        Map.of(),
                        List.of(),
                        List.of());
        assertThrows(RuntimeException.class, () -> resolver.resolve(source));
    }

    @Test
    void oneImageReferenceCannotBindDifferentFiles() {
        var source =
                new DocumentExtraction(
                        "![x](images/a.png)",
                        "builtin",
                        Map.of(),
                        List.of(),
                        List.of(
                                new DocumentExtraction.Asset(
                                        "one", "images/a.png", "image/png", "", "", new byte[] {1}),
                                new DocumentExtraction.Asset(
                                        "two",
                                        "images/a.png",
                                        "image/png",
                                        "",
                                        "",
                                        new byte[] {2})));
        assertThrows(
                RuntimeException.class,
                () ->
                        new ResourceExtractionProcessor(
                                        new DocumentAssetResolver(
                                                mock(PublicFileHttpClient.class),
                                                new com.documind.repository.resource
                                                        .ResourceProperties()),
                                        KnowledgeDocumentExtractionServiceTest.catalog())
                                .prepare(source, "kb:kb", false));
    }

    @Test
    void temporaryDuplicateReferencesShareOneObjectWithinTheSameParse() {
        var source =
                new DocumentExtraction(
                        "![a](images/a.png) ![b](images/a.png)",
                        "builtin",
                        Map.of(),
                        List.of(),
                        List.of(
                                new DocumentExtraction.Asset(
                                        "a", "images/a.png", "image/png", "", "", new byte[] {1}),
                                new DocumentExtraction.Asset(
                                        "b", "images/a.png", "image/png", "", "", new byte[] {1})));
        var catalog = KnowledgeDocumentExtractionServiceTest.catalog();
        var result =
                new ResourceExtractionProcessor(
                                new DocumentAssetResolver(
                                        mock(PublicFileHttpClient.class),
                                        new com.documind.repository.resource.ResourceProperties()),
                                catalog)
                        .prepare(source, "temporary:a", true);
        assertEquals(1, result.assets().size());
        assertEquals(2, ImageReferences.scan(result.markdown()).size());
        verify(catalog, times(1))
                .storeBytes(anyString(), any(), anyString(), anyString(), anyString(), eq(false));
    }

    @Test
    void whitelistedHostIsSafelyDownloadedButNeverPublishedToObjectStorage() throws Exception {
        var png = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(
                new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB),
                "png",
                png);
        var properties = new com.documind.repository.resource.ResourceProperties();
        properties.setKeepImageHosts(List.of("images.example.org"));
        var http = mock(PublicFileHttpClient.class);
        var response = mock(com.documind.foundation.http.HttpClientHelper.HttpFetchStream.class);
        when(response.bodyStream()).thenReturn(new ByteArrayInputStream(png.toByteArray()));
        when(http.openStream(eq("https://images.example.org/a.png"), anyMap(), anyLong()))
                .thenReturn(response);
        var catalog = mock(com.documind.repository.resource.ResourceCatalog.class);
        var source =
                new DocumentExtraction(
                        "![a](https://images.example.org/a.png)",
                        "simple",
                        Map.of(),
                        List.of(),
                        List.of());
        var result =
                new ResourceExtractionProcessor(
                                new DocumentAssetResolver(http, properties), catalog)
                        .prepare(source, "kb:a", false);
        assertEquals(source.markdown(), result.markdown());
        assertNull(result.assets().get(0).data());
        verify(http).openStream(eq("https://images.example.org/a.png"), anyMap(), anyLong());
        verifyNoInteractions(catalog);
        assertFalse(properties.keepImageUrl("https://images.example.org.attacker.org/a.png"));
        assertFalse(properties.keepImageUrl("https://images.example.org@attacker.org/a.png"));
    }
}
