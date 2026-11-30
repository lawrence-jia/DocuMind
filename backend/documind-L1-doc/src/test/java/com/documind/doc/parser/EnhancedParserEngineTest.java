package com.documind.doc.parser;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.documind.foundation.http.PublicFileHttpClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;

class EnhancedParserEngineTest {
    final ObjectMapper json = new ObjectMapper();
    final String markdown = "中文😀 invoice 12345";

    Object legacy() {
        return Map.of(
                "md_content",
                markdown,
                "content_list",
                List.of(
                        Map.of(
                                "text",
                                markdown,
                                "page_idx",
                                1,
                                "bbox",
                                List.of(0, 0, 1000, 1000))));
    }

    Object pages() {
        return Map.of(
                "errorCode",
                0,
                "result",
                Map.of(
                        "layoutParsingResults",
                        List.of(
                                Map.of(
                                        "markdown",
                                        Map.of("text", markdown, "images", Map.of()),
                                        "prunedResult",
                                        Map.of(
                                                "width",
                                                100,
                                                "height",
                                                200,
                                                "parsing_res_list",
                                                List.of(
                                                        Map.of(
                                                                "block_content",
                                                                markdown,
                                                                "block_bbox",
                                                                List.of(0, 0, 100, 200))))))));
    }

    @Test
    void allExternalProtocolsProduceTheSameExtractionContract() throws Exception {
        for (String provider :
                List.of(
                        "mineru",
                        "mineru_cloud",
                        "paddleocr_vl",
                        "paddleocr_vl_cloud",
                        "mineru_v1")) {
            var uploads = new AtomicInteger();
            var requests = new AtomicInteger();
            var uploadHeader = new java.util.concurrent.atomic.AtomicReference<String>();
            var zipBytes = new ByteArrayOutputStream();
            try (var zip = new ZipOutputStream(zipBytes)) {
                zip.putNextEntry(new ZipEntry("doc/full.md"));
                zip.write(markdown.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry("doc/doc_content_list.json"));
                zip.write(json.writeValueAsBytes(((Map<?, ?>) legacy()).get("content_list")));
                zip.closeEntry();
            }
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext(
                    "/",
                    exchange -> {
                        try {
                            requests.incrementAndGet();
                            String path = exchange.getRequestURI().getPath();
                            Object response;
                            byte[] raw = null;
                            if (path.equals("/put")) {
                                uploads.incrementAndGet();
                                uploadHeader.set(
                                        exchange.getRequestHeaders().getFirst("X-Upload-Fixture"));
                                exchange.getRequestBody().readAllBytes();
                                response = Map.of("ok", true);
                            } else if (path.equals("/file_parse"))
                                response = Map.of("results", Map.of("doc", legacy()));
                            else if (path.equals("/layout-parsing")) response = pages();
                            else if (path.equals("/file-urls/batch"))
                                response =
                                        Map.of(
                                                "code",
                                                0,
                                                "data",
                                                Map.of(
                                                        "batch_id",
                                                        "b1",
                                                        "file_urls",
                                                        List.of(endpoint + "/put")));
                            else if (path.equals("/extract-results/batch/b1"))
                                response =
                                        Map.of(
                                                "code",
                                                0,
                                                "data",
                                                Map.of(
                                                        "extract_result",
                                                        List.of(
                                                                Map.of(
                                                                        "state",
                                                                        "done",
                                                                        "full_zip_url",
                                                                        endpoint + "/artifact"))));
                            else if (path.equals("/artifact")) {
                                response = null;
                                raw = zipBytes.toByteArray();
                            } else if (path.equals("/jobs"))
                                response = Map.of("data", Map.of("jobId", "j1"));
                            else if (path.equals("/jobs/j1"))
                                response =
                                        Map.of(
                                                "data",
                                                Map.of(
                                                        "state",
                                                        "done",
                                                        "resultUrl",
                                                        Map.of(
                                                                "jsonUrl",
                                                                endpoint + "/result.jsonl")));
                            else if (path.equals("/result.jsonl")) response = pages();
                            else if (path.equals("/v1/uploads"))
                                response =
                                        Map.of(
                                                "id",
                                                "u1",
                                                "status",
                                                "pending",
                                                "upload_url",
                                                endpoint + "/put",
                                                "upload_method",
                                                "PUT",
                                                "upload_headers",
                                                Map.of("X-Upload-Fixture", "signed"));
                            else if (path.equals("/v1/uploads/u1/complete"))
                                response =
                                        Map.of("status", "completed", "file", Map.of("id", "f1"));
                            else if (path.equals("/v1/parse/jobs"))
                                response = Map.of("job_id", "v1");
                            else if (path.equals("/v1/parse/jobs/v1"))
                                response =
                                        Map.of(
                                                "status",
                                                "completed",
                                                "files",
                                                List.of(
                                                        Map.of(
                                                                "status",
                                                                "completed",
                                                                "output_files",
                                                                Map.of(
                                                                        "zip",
                                                                        Map.of(
                                                                                "file_id",
                                                                                "zip1")))));
                            else if (path.equals("/v1/files/zip1/content")) {
                                response = null;
                                raw = zipBytes.toByteArray();
                            } else throw new IOException("Unexpected path " + path);
                            byte[] bytes = raw != null ? raw : json.writeValueAsBytes(response);
                            exchange.sendResponseHeaders(200, bytes.length);
                            exchange.getResponseBody().write(bytes);
                        } finally {
                            exchange.close();
                        }
                    });
            server.start();
            try {
                var properties = new DocumentParsingProperties();
                var config = properties.getEnhanced();
                config.setProvider(provider.equals("mineru_v1") ? "mineru" : provider);
                config.setEndpoint(
                        endpoint + (provider.equals("paddleocr_vl_cloud") ? "/jobs" : ""));
                config.setApiKey("test-only-key");
                if (provider.equals("mineru_v1")) config.setProtocol("v1");
                var engine =
                        new EnhancedParserEngine(
                                properties, json, mock(PublicFileHttpClient.class));
                var result =
                        engine.parse(
                                new ByteArrayInputStream("%PDF-fixture".getBytes()),
                                "doc.pdf",
                                "pdf",
                                Map.of("ocr_mode", "auto"));
                assertEquals("enhanced", result.engine(), provider);
                assertEquals(markdown, result.markdown(), provider);
                assertFalse(result.sourceBlocks().isEmpty(), provider);
                assertTrue(
                        result.sourceBlocks().stream()
                                .anyMatch(b -> b.locator().containsKey("bbox")),
                        provider);
                assertTrue(requests.get() > 0);
                if (provider.equals("mineru_cloud") || provider.equals("mineru_v1"))
                    assertEquals(1, uploads.get());
                if (provider.equals("mineru_v1")) assertEquals("signed", uploadHeader.get());
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void configuredButFailingProviderDoesNotFallBackToAnotherEngine() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/layout-parsing",
                exchange -> {
                    byte[] body = "{\"errorCode\":500,\"errorMsg\":\"fixture failure\"}".getBytes();
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        try {
            var props = new DocumentParsingProperties();
            props.getEnhanced().setEndpoint("http://127.0.0.1:" + server.getAddress().getPort());
            props.getEnhanced().setProvider("paddleocr_vl");
            var engine = new EnhancedParserEngine(props, json, mock(PublicFileHttpClient.class));
            assertThrows(
                    Exception.class,
                    () ->
                            engine.parse(
                                    new ByteArrayInputStream(new byte[] {1}),
                                    "a.pdf",
                                    "pdf",
                                    Map.of()));
        } finally {
            server.stop(0);
        }
    }
}
