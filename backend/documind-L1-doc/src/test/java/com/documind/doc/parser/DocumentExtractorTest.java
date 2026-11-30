package com.documind.doc.parser;

import static org.junit.jupiter.api.Assertions.*;

import com.documind.doc.parser.grpc.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;

import io.grpc.*;
import io.grpc.stub.StreamObserver;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;

class DocumentExtractorTest {
    final ObjectMapper json = new ObjectMapper();

    DocumentExtractor extractor(DocumentParsingProperties props, DocumentParserEngine... engines) {
        return new DocumentExtractor(
                new ParserEngineRegistry(List.of(engines)),
                props,
                json,
                new ExtractionNormalizer());
    }

    @Test
    void textRoutesInJavaAndHashesOriginalBytesWithUnicodeAnchors() {
        var props = new DocumentParsingProperties();
        var parser = extractor(props, new SimpleParserEngine(json, props));
        byte[] bytes = "中文😀\r\nhello".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try {
            var result = parser.extract(new ByteArrayInputStream(bytes), "fake.pdf", "auto", "{}");
            assertEquals("simple", result.engine());
            assertEquals("中文😀\nhello", result.markdown());
            assertEquals(ExtractionResults.sha256(bytes), result.metadata().get("source_sha256"));
            assertEquals(4, result.sourceBlocks().get(0).end());
            assertThrows(RuntimeException.class, () -> parser.normalizeEngine("tika"));
            assertThrows(
                    RuntimeException.class,
                    () -> parser.normalizeConfig("{\"service_url\":\"http://private\"}"));
        } finally {
            parser.shutdown();
        }
    }

    @Test
    void grpcStreamsUploadAndPreservesNativeResultAssetsAndSourceRanges() throws Exception {
        var captured = new ByteArrayOutputStream();
        var server =
                ServerBuilder.forPort(0)
                        .addService(
                                new DocReaderGrpc.DocReaderImplBase() {
                                    public StreamObserver<UploadFrame> readUpload(
                                            StreamObserver<ReadStreamResponse> response) {
                                        return new StreamObserver<>() {
                                            public void onNext(UploadFrame frame) {
                                                if (frame.hasHeader())
                                                    assertEquals(
                                                            "pdf", frame.getHeader().getFileType());
                                                else
                                                    try {
                                                        captured.write(
                                                                frame.getData().toByteArray());
                                                    } catch (IOException e) {
                                                        throw new RuntimeException(e);
                                                    }
                                            }

                                            public void onError(Throwable error) {}

                                            public void onCompleted() {
                                                response.onNext(
                                                        ReadStreamResponse.newBuilder()
                                                                .setMeta(
                                                                        ReadStreamMeta.newBuilder()
                                                                                .setMarkdownContent(
                                                                                        "中文😀 ![scan](images/page.png)")
                                                                                .setImageCount(1)
                                                                                .addSourceBlocks(
                                                                                        SourceBlock
                                                                                                .newBuilder()
                                                                                                .setStart(
                                                                                                        0)
                                                                                                .setEnd(
                                                                                                        3)
                                                                                                .setLocatorJson(
                                                                                                        "{\"type\":\"pdf\",\"page\":1}")))
                                                                .build());
                                                response.onNext(
                                                        ReadStreamResponse.newBuilder()
                                                                .setImage(
                                                                        ImageRef.newBuilder()
                                                                                .setOriginalRef(
                                                                                        "images/page.png")
                                                                                .setMimeType(
                                                                                        "image/png")
                                                                                .setImageData(
                                                                                        ByteString
                                                                                                .copyFrom(
                                                                                                        new byte
                                                                                                                [] {
                                                                                                            1,
                                                                                                            2,
                                                                                                            3
                                                                                                        })))
                                                                .build());
                                                response.onCompleted();
                                            }
                                        };
                                    }
                                })
                        .build()
                        .start();
        var props = new DocumentParsingProperties();
        props.setAddress("127.0.0.1:" + server.getPort());
        var builtin = new BuiltinParserEngine(props, json);
        var parser = extractor(props, builtin);
        byte[] bytes = new byte[180_000];
        new Random(1).nextBytes(bytes);
        System.arraycopy("%PDF-1.7\n".getBytes(), 0, bytes, 0, 9);
        try {
            var result = parser.extract(new ByteArrayInputStream(bytes), "fake.txt", "auto", "{}");
            assertArrayEquals(bytes, captured.toByteArray());
            assertEquals("builtin", result.engine());
            assertEquals(3, result.sourceBlocks().get(0).end());
            assertArrayEquals(new byte[] {1, 2, 3}, result.assets().get(0).data());
        } finally {
            parser.shutdown();
            builtin.close();
            server.shutdownNow();
            server.awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void routingRulesAndExplicitChoicesAreDeterministic() {
        var props = new DocumentParsingProperties();
        props.setAddress("unused:50051");
        props.getRules().put("txt", "builtin");
        var builtin =
                new DocumentParserEngine() {
                    public String name() {
                        return "builtin";
                    }

                    public Set<String> formats() {
                        return Set.of("txt");
                    }

                    public Map<String, Object> capability() {
                        return Map.of();
                    }

                    public DocumentExtraction parse(
                            InputStream i, String n, String f, Map<String, String> o) {
                        return null;
                    }
                };
        var parser = extractor(props, new SimpleParserEngine(json, props), builtin);
        try {
            assertEquals("builtin", parser.resolveEngine("txt", "auto"));
            assertEquals("simple", parser.resolveEngine("txt", "simple"));
            assertThrows(RuntimeException.class, () -> parser.resolveEngine("pdf", "simple"));
            assertThrows(
                    IllegalStateException.class,
                    () -> new ParserEngineRegistry(List.of(builtin, builtin)));
        } finally {
            parser.shutdown();
        }
    }

    @Test
    void outputAndInputLimitsFailInsteadOfPublishingPartialResults() {
        var props = new DocumentParsingProperties();
        props.setMaxChars(8);
        var parser = extractor(props, new SimpleParserEngine(json, props));
        try {
            assertThrows(
                    RuntimeException.class,
                    () ->
                            parser.extract(
                                    new ByteArrayInputStream("too long to publish".getBytes()),
                                    "a.txt",
                                    "auto",
                                    "{}"));
        } finally {
            parser.shutdown();
        }
        props.setMaxChars(100);
        props.setMaxFileBytes(8);
        var bounded = extractor(props, new SimpleParserEngine(json, props));
        try {
            assertThrows(
                    RuntimeException.class,
                    () ->
                            bounded.extract(
                                    new ByteArrayInputStream("too long input".getBytes()),
                                    "a.txt",
                                    "auto",
                                    "{}"));
        } finally {
            bounded.shutdown();
        }
    }

    @Test
    void extractionDeadlineCancelsTheRemoteGrpcCall() throws Exception {
        var cancelled = new CountDownLatch(1);
        var server =
                ServerBuilder.forPort(0)
                        .addService(
                                new DocReaderGrpc.DocReaderImplBase() {
                                    public StreamObserver<UploadFrame> readUpload(
                                            StreamObserver<ReadStreamResponse> response) {
                                        Context.current()
                                                .addListener(
                                                        context -> cancelled.countDown(),
                                                        Runnable::run);
                                        return new StreamObserver<>() {
                                            public void onNext(UploadFrame frame) {}

                                            public void onError(Throwable e) {}

                                            public void onCompleted() {}
                                        };
                                    }
                                })
                        .build()
                        .start();
        var props = new DocumentParsingProperties();
        props.setAddress("127.0.0.1:" + server.getPort());
        props.setServiceTimeoutSeconds(1);
        var builtin = new BuiltinParserEngine(props, json);
        var parser = extractor(props, builtin);
        try {
            assertThrows(
                    RuntimeException.class,
                    () ->
                            parser.extract(
                                    new ByteArrayInputStream("%PDF-1.7 fixture".getBytes()),
                                    "slow.pdf",
                                    "builtin",
                                    "{}"));
            assertTrue(cancelled.await(3, TimeUnit.SECONDS));
        } finally {
            parser.shutdown();
            builtin.close();
            server.shutdownNow();
            server.awaitTermination(3, TimeUnit.SECONDS);
        }
    }
}
