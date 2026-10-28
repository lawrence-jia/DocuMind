package com.documind.kb.web;
import com.documind.foundation.context.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.redisson.api.*;
import org.springframework.mock.web.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
class KnowledgeWebBoundaryTest {
    final RedissonClient redis=mock(RedissonClient.class);
    final RPermitExpirableSemaphore permits=mock(RPermitExpirableSemaphore.class);
    KnowledgeUploadFilter filter;
    @BeforeEach void setup() {
        when(redis.getPermitExpirableSemaphore(anyString())).thenReturn(permits); when(permits.getPermits()).thenReturn(4);
        filter=new KnowledgeUploadFilter(redis,new KnowledgeUploadProperties(),new ObjectMapper());
    }
    @AfterEach void close() { filter.shutdown(); UserContext.clear(); }
    MockHttpServletRequest upload() { return new MockHttpServletRequest("POST","/knowledge-base/kb/docs/upload"); }
    @Test void saturatedUploadIsRejectedBeforeBodyOrChainIsRead() throws Exception {
        var request=upload(); var response=new MockHttpServletResponse();
        filter.doFilter(request,response,(req,res)->fail("must reject before multipart"));
        assertEquals(429,response.getStatus()); assertEquals("3",response.getHeader("Retry-After"));
        verify(permits,never()).tryRelease(anyString());
    }
    @Test void successAndExceptionReleaseTheExactPermit() throws Exception {
        when(permits.tryAcquire(0,120,TimeUnit.SECONDS)).thenReturn("lease");
        filter.doFilter(upload(),new MockHttpServletResponse(),(req,res)->{});
        assertThrows(jakarta.servlet.ServletException.class,() -> filter.doFilter(upload(),new MockHttpServletResponse(),(req,res)->{ throw new jakarta.servlet.ServletException("multipart failed"); }));
        verify(permits,times(2)).tryRelease("lease");
    }
    @Test void infrastructureFailureDoesNotFallBackToUnlimitedUploads() throws Exception {
        when(permits.getPermits()).thenThrow(new IllegalStateException("offline"));
        var response=new MockHttpServletResponse(); filter.doFilter(upload(),response,(req,res)->fail()); assertEquals(503,response.getStatus());
    }
    @Test void contextPathAndEncodedUploadPathCannotBypassAdmission() throws Exception {
        var request=new MockHttpServletRequest("POST","/api/knowledge-base/kb/docs/%75pload;test=x"); request.setContextPath("/api");
        var response=new MockHttpServletResponse(); filter.doFilter(request,response,(req,res)->fail()); assertEquals(429,response.getStatus());
    }
    @Test void ordinaryRequestsDoNotAcquireUploadPermits() throws Exception {
        filter.doFilter(new MockHttpServletRequest("GET","/knowledge-base"),new MockHttpServletResponse(),(req,res)->{}); verifyNoInteractions(permits);
    }
    @RestController static class Endpoints {
        @RequestMapping({"/knowledge-base","/knowledge-base/{*path}"}) String kb(){ return "ok"; }
        @GetMapping("/chat") String chat(){return "ok";}
    }
    @Test void managementSourceFilesAndLogsRequireAdminButChatIsUnaffected() throws Exception {
        class Registry extends InterceptorRegistry { Object[] interceptors(){return getInterceptors().toArray();} }
        var registry=new Registry(); new KnowledgeAccessConfiguration(new ObjectMapper()).addInterceptors(registry);
        var mapped=registry.interceptors();
        var mvc=MockMvcBuilders.standaloneSetup(new Endpoints()).addInterceptors(Arrays.copyOf(mapped,mapped.length,org.springframework.web.servlet.HandlerInterceptor[].class)).build();
        UserContext.set(LoginUser.builder().role("user").build());
        for(String path:List.of("/knowledge-base","/knowledge-base/docs/other/file","/knowledge-base/docs/other/chunks","/knowledge-base/docs/other/chunk-logs","/knowledge-base/docs/search")) mvc.perform(get(path)).andExpect(status().isForbidden());
        mvc.perform(delete("/knowledge-base/other")).andExpect(status().isForbidden());
        mvc.perform(get("/chat")).andExpect(status().isOk());
        UserContext.set(LoginUser.builder().role("admin").build()); mvc.perform(get("/knowledge-base/docs/other/file")).andExpect(status().isOk());
    }
}
