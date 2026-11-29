package com.documind.kb.multimodal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.documind.doc.parser.DocumentExtractor;
import com.documind.foundation.http.PublicFileHttpClient;
import com.documind.repository.chat.ConfiguredChatClient;
import com.documind.repository.chat.client.OpenAiCompatibleChatAdapter;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.resource.ResourceCatalog;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class ImageRecognitionTest {
    @Test
    void
            ocrAndCaptionUseSeparateSystemOwnedPromptsAndProviderImagePartsOutsideDatabaseTransactions()
                    throws Exception {
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var json = new ObjectMapper();
        var requests = new ArrayList<com.fasterxml.jackson.databind.JsonNode>();
        var count = new AtomicInteger();
        http.createContext(
                "/v1/chat/completions",
                exchange -> {
                    assertFalse(
                            org.springframework.transaction.support
                                    .TransactionSynchronizationManager.isActualTransactionActive());
                    var body = json.readTree(exchange.getRequestBody());
                    requests.add(body);
                    String answer =
                            count.getAndIncrement() == 0
                                    ? "INVOICE TOTAL 12345"
                                    : "一张金额为 12345 的发票。";
                    byte[] response =
                            ("data: "
                                            + json.writeValueAsString(
                                                    Map.of(
                                                            "choices",
                                                            List.of(
                                                                    Map.of(
                                                                            "index",
                                                                            0,
                                                                            "delta",
                                                                            Map.of(
                                                                                    "content",
                                                                                    answer),
                                                                            "finish_reason",
                                                                            "stop"))))
                                            + "\n\ndata: [DONE]\n\n")
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                    exchange.close();
                });
        http.start();
        var client = new okhttp3.OkHttpClient();
        try {
            var models = new AiModelProperties();
            var candidate = new AiModelProperties.ChatModelCandidate();
            candidate.setId("image-model");
            candidate.setModel("real-model");
            candidate.setProtocol("openai-compatible");
            candidate.setUrl("http://127.0.0.1:" + http.getAddress().getPort() + "/v1");
            candidate.setSupportsImages(true);
            models.getChat().setDefaultModel("image-model");
            models.getChat().setCandidates(List.of(candidate));
            var chat =
                    new ConfiguredChatClient(
                            models, List.of(new OpenAiCompatibleChatAdapter(client)));
            var catalog = mock(ResourceCatalog.class);
            var image = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(
                    new java.awt.image.BufferedImage(
                            3, 3, java.awt.image.BufferedImage.TYPE_INT_RGB),
                    "png",
                    image);
            when(catalog.bytes("resource://AAAAAAAAAAAAAAAAAAAAAA", 16 * 1024 * 1024L))
                    .thenReturn(image.toByteArray());
            var reader =
                    new ImageRecognition(
                            catalog,
                            mock(PublicFileHttpClient.class),
                            mock(DocumentExtractor.class),
                            chat,
                            models,
                            new ImageEnrichmentProperties(),
                            json);
            var task = new ImageTask();
            task.setImageRef("resource://AAAAAAAAAAAAAAAAAAAAAA");
            task.setSourceType("embedded_image");
            task.setSourceLocators("[]");
            var result = reader.recognize(task);
            assertEquals("INVOICE TOTAL 12345", result.ocr());
            assertTrue(result.caption().contains("发票"));
            assertEquals(2, requests.size());
            var ocr = requests.get(0).get("messages").get(0).get("content");
            var caption = requests.get(1).get("messages").get(0).get("content");
            assertTrue(
                    ocr.get(0)
                            .get("text")
                            .asText()
                            .contains("Transcribe only text visibly present"));
            assertTrue(caption.get(0).get("text").asText().contains("concise description"));
            assertTrue(
                    ocr.get(1)
                            .get("image_url")
                            .get("url")
                            .asText()
                            .startsWith("data:image/png;base64,"));
            assertFalse(requests.toString().contains("resource://"));
            assertEquals("success", result.details().get("caption_status"));
            task.setOcrEnabled(false);
            task.setCachedOcr("disabled OCR must not be reused");
            var captionOnly = reader.recognize(task);
            assertEquals("", captionOnly.ocr());
            assertEquals("disabled", captionOnly.details().get("ocr_status"));
            assertEquals(3, requests.size());
            assertTrue(
                    requests.get(2)
                            .get("messages")
                            .get(0)
                            .get("content")
                            .get(0)
                            .get("text")
                            .asText()
                            .contains("concise description"));
        } finally {
            http.stop(0);
            client.dispatcher().executorService().shutdownNow();
            client.connectionPool().evictAll();
        }
    }
}
