package com.documind.rag;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import com.documind.doc.parser.BuiltinParserEngine;
import com.documind.foundation.context.*;
import com.documind.foundation.exceptions.GlobalExceptionHandler;
import com.documind.identity.dao.entity.UserDO;
import com.documind.identity.dao.mapper.UserMapper;
import com.documind.kb.dao.entity.*;
import com.documind.kb.dao.mapper.*;
import com.documind.rag.controller.DocumentSourceController;
import com.documind.repository.storage.FileStorageService;

import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;

import java.io.*;

class DocumentSourceControllerTest {
    final KnowledgeDocumentMapper documents = mock(KnowledgeDocumentMapper.class);
    final KnowledgeBaseMapper bases = mock(KnowledgeBaseMapper.class);
    final UserMapper users = mock(UserMapper.class);
    final FileStorageService storage = mock(FileStorageService.class);
    final BuiltinParserEngine builtin = mock(BuiltinParserEngine.class);
    final KnowledgeDocumentDO document =
            KnowledgeDocumentDO.builder()
                    .id("doc")
                    .kbId("kb")
                    .enabled(1)
                    .fileType("pdf")
                    .fileUrl("source")
                    .docName("scan.pdf")
                    .fileHash("a".repeat(64))
                    .build();
    MockMvc mvc;

    @BeforeEach
    void setup() {
        UserContext.set(LoginUser.builder().userId("u").username("user").build());
        when(users.selectById("u")).thenReturn(UserDO.builder().id("u").role("user").build());
        when(documents.selectById("doc")).thenReturn(document);
        when(bases.selectById("kb"))
                .thenReturn(KnowledgeBaseDO.builder().id("kb").initStatus("ready").build());
        mvc =
                standaloneSetup(
                                new DocumentSourceController(
                                        documents,
                                        bases,
                                        users,
                                        storage,
                                        builtin,
                                        mock(DocumentImageTaskMapper.class)))
                        .setControllerAdvice(new GlobalExceptionHandler())
                        .build();
    }

    @AfterEach
    void clean() {
        UserContext.clear();
    }

    @Test
    void pageRenderingRequiresCurrentHashAndReturnsPrivatePassiveBytes() throws Exception {
        byte[] image = {(byte) 0xff, (byte) 0xd8, 1};
        when(storage.openStream("source")).thenReturn(new ByteArrayInputStream(new byte[] {1}));
        when(builtin.renderPage(any(), eq("scan.pdf"), eq(2))).thenReturn(image);
        var response =
                mvc.perform(get("/sources/docs/doc/pages/2").param("hash", "a".repeat(64)))
                        .andReturn()
                        .getResponse();
        assertArrayEquals(image, response.getContentAsByteArray());
        assertEquals("image/jpeg", response.getContentType());
        assertEquals("private, no-store", response.getHeader("Cache-Control"));
        assertTrue(response.getHeader("Content-Security-Policy").contains("sandbox"));
    }

    @Test
    void staleHashHiddenDocumentAndDeletedUserCannotOpenSourceBytes() throws Exception {
        mvc.perform(get("/sources/docs/doc/pages/2").param("hash", "b".repeat(64)));
        document.setEnabled(0);
        mvc.perform(get("/sources/docs/doc/pages/2").param("hash", "a".repeat(64)));
        document.setEnabled(1);
        when(users.selectById("u")).thenReturn(null);
        mvc.perform(get("/sources/docs/doc/pages/2").param("hash", "a".repeat(64)));
        verifyNoInteractions(storage, builtin);
    }

    @Test
    void refreshDuringRenderingCannotDisplayOldCoordinatesOnNewSource() throws Exception {
        when(storage.openStream("source")).thenReturn(new ByteArrayInputStream(new byte[] {1}));
        when(builtin.renderPage(any(), anyString(), anyInt()))
                .thenAnswer(
                        call -> {
                            document.setFileHash("b".repeat(64));
                            return new byte[] {1};
                        });
        var response =
                mvc.perform(get("/sources/docs/doc/pages/2").param("hash", "a".repeat(64)))
                        .andReturn()
                        .getResponse();
        assertNotEquals("image/jpeg", response.getContentType());
        assertTrue(response.getContentAsString().contains("原件版本已变化"));
    }
}
