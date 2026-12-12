package com.documind.kb.web;
import com.documind.doc.chunk.blockaware.DocumentChunkingService;
import com.documind.doc.parser.DocumentExtraction;
import com.documind.kb.controller.KnowledgeDocumentController;
import com.documind.kb.controller.vo.KnowledgeDocumentVO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentScheduleExecMapper;
import com.documind.kb.service.KnowledgeDocumentService;
import com.documind.kb.service.impl.KnowledgeDocumentExtractionService;
import com.documind.repository.storage.FileStorageService;
import com.documind.doc.parser.DocumentExtractor;
import com.documind.kb.schedule.KnowledgeLogSanitizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class KnowledgeFileResponseTest {
    @Test void originalBytesAndEncodedFilenameArePreserved() throws Exception {
        var documents=mock(KnowledgeDocumentService.class);var files=mock(FileStorageService.class);
        var view=new KnowledgeDocumentVO();view.setDocName("中文 文档.pdf");view.setFileType("pdf");view.setFileUrl("key");
        when(documents.get("doc")).thenReturn(view);byte[] content={1,2,3,4};when(files.openStream("key")).thenReturn(new ByteArrayInputStream(content));
        var controller=new KnowledgeDocumentController(documents,files,mock(DocumentExtractor.class),mock(KnowledgeDocumentScheduleExecMapper.class),mock(KnowledgeDocumentMapper.class),mock(KnowledgeDocumentExtractionService.class),mock(DocumentChunkingService.class));
        var response=new MockHttpServletResponse();controller.file("doc",response);
        assertArrayEquals(content,response.getContentAsByteArray());assertEquals("application/pdf",response.getContentType());
        assertTrue(response.getHeader("Content-Disposition").contains("filename*=UTF-8''"));
    }
    @Test void credentialSummariesAreRedactedAndBounded() {
        for(String message:java.util.List.of("\"token\":\"secret\"","token=secret","Authorization: Bearer secret","https://user:secret@example.test/file?key=secret","password=secret"))
            assertFalse(KnowledgeLogSanitizer.sanitize(message).contains("secret"));
        assertEquals(1000,KnowledgeLogSanitizer.sanitize("x".repeat(2000)).length());
    }
    MockHttpServletResponse sourceResponse(String type) throws Exception {
        var documents=mock(KnowledgeDocumentService.class); var files=mock(FileStorageService.class);
        var view=new KnowledgeDocumentVO(); view.setDocName("source."+type); view.setFileType(type); view.setFileUrl("key");
        when(documents.get("doc")).thenReturn(view);
        when(files.openStream("key")).thenReturn(new ByteArrayInputStream("<script>window.auditMarker=1</script>".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var controller=new KnowledgeDocumentController(documents,files,mock(DocumentExtractor.class),mock(KnowledgeDocumentScheduleExecMapper.class),mock(KnowledgeDocumentMapper.class),mock(KnowledgeDocumentExtractionService.class),mock(DocumentChunkingService.class));
        var response=new MockHttpServletResponse(); controller.file("doc",response); return response;
    }
    @Test void htmlSvgAndUnknownFormatsCannotRenderWithApplicationOriginPrivileges() throws Exception {
        for(String type:java.util.List.of("html","htm","svg","xml","unknown")) {
            var response=sourceResponse(type);
            assertTrue(response.getHeader("Content-Disposition").startsWith("attachment;"),type);
            assertEquals("nosniff",response.getHeader("X-Content-Type-Options"));
            assertEquals("sandbox; default-src 'none'; base-uri 'none'; form-action 'none'",response.getHeader("Content-Security-Policy"));
            assertEquals("private, no-store",response.getHeader("Cache-Control"));
            assertTrue(response.getContentAsString().contains("auditMarker"),"下载保留原字节，不靠篡改源文件内容规避脚本");
        }
    }
    @Test void pdfAndRasterImagesRetainInlineResponsesWithIsolationHeaders() throws Exception {
        for(String type:java.util.List.of("pdf","png","jpg","jpeg")) {
            var response=sourceResponse(type);
            assertTrue(response.getHeader("Content-Disposition").startsWith("inline;"));
            assertEquals("nosniff",response.getHeader("X-Content-Type-Options"));
            assertTrue(response.getHeader("Content-Security-Policy").startsWith("sandbox;"));
        }
    }

    @Test void chunkPreviewUsesTheInjectedChunkingService() {
        var documents = mock(KnowledgeDocumentMapper.class);
        var extractions = mock(KnowledgeDocumentExtractionService.class);
        var chunking = spy(new DocumentChunkingService(new ObjectMapper()));
        var controller = new KnowledgeDocumentController(mock(KnowledgeDocumentService.class),
                mock(FileStorageService.class), mock(DocumentExtractor.class),
                mock(KnowledgeDocumentScheduleExecMapper.class), documents, extractions, chunking);
        var document = KnowledgeDocumentDO.builder().id("doc").chunkStrategy("auto").chunkConfig("{}").build();
        var extraction = new DocumentExtraction("abcd。efgh。ijkl", "simple", Map.of(), List.of(), List.of());
        when(documents.selectById("doc")).thenReturn(document);
        when(extractions.extract(document, false)).thenReturn(new KnowledgeDocumentExtractionService.View("id", extraction));

        String config = "{\"chunkSize\":5,\"overlapSize\":0}";
        var result = controller.chunkPreview("doc", new KnowledgeDocumentController.ChunkPreviewRequest("recursive", config)).getData();

        verify(chunking).resolve("recursive", config);
        verify(chunking).splitDocument(same(extraction), any());
        assertEquals(List.of("abcd。", "efgh。", "ijkl"),
                result.children().stream().map(KnowledgeDocumentController.PreviewSlice::content).toList());
    }

}
