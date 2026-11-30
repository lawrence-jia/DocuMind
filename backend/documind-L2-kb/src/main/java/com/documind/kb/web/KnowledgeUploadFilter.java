package com.documind.kb.web;

import com.documind.foundation.dto.Results;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonClient;
import org.redisson.api.RPermitExpirableSemaphore;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.concurrent.*;

/** Servlet 过滤器先于 multipart 解析；所有实例使用同一个带租期的 Redis 信号量。 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class KnowledgeUploadFilter extends OncePerRequestFilter {
    private final RPermitExpirableSemaphore permits;
    private final KnowledgeUploadProperties properties;
    private final ObjectMapper json;
    private final ScheduledExecutorService renewals = Executors.newSingleThreadScheduledExecutor(r -> {
        var thread = new Thread(r,"kb-upload-permit"); thread.setDaemon(true); return thread;
    });
    public KnowledgeUploadFilter(RedissonClient redis, KnowledgeUploadProperties properties, ObjectMapper json) {
        this.permits=redis.getPermitExpirableSemaphore("documind:kb:upload:permits");
        this.properties=properties; this.json=json;
    }
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        String path=org.springframework.web.util.UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        return !"POST".equals(request.getMethod()) || !path.matches("/knowledge-base/[^/]+/docs/upload");
    }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain) throws ServletException,IOException {
        String permit;
        try {
            permits.trySetPermits(properties.getMaxConcurrent());
            if (permits.getPermits()!=properties.getMaxConcurrent()) throw new IllegalStateException("上传并发配置与 Redis 不一致");
            permit=permits.tryAcquire(0,properties.getLeaseSeconds(),TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); reject(response,503,"上传请求已取消"); return;
        } catch (Exception e) { log.warn("无法取得上传许可",e); reject(response,503,"上传限流服务不可用"); return; }
        if (permit==null) { response.setHeader("Retry-After","3"); reject(response,429,"同时上传的请求过多，请稍后重试"); return; }
        ScheduledFuture<?> renewal=null;
        try {
            renewal=renewals.scheduleWithFixedDelay(() -> {
                try { if (!permits.updateLeaseTime(permit,properties.getLeaseSeconds(),TimeUnit.SECONDS)) log.warn("上传许可已失效"); }
                catch(Exception e) { log.warn("上传许可续期失败",e); }
            },properties.getLeaseSeconds()/3,properties.getLeaseSeconds()/3,TimeUnit.SECONDS);
            chain.doFilter(request,response);
        } finally {
            if(renewal!=null) renewal.cancel(false);
            try { permits.tryRelease(permit); } catch(Exception e) { log.warn("上传许可释放失败，等待租期回收",e); }
        }
    }
    private void reject(HttpServletResponse response,int status,String message) throws IOException {
        response.setStatus(status); response.setContentType("application/json;charset=UTF-8");
        json.writeValue(response.getWriter(),Results.failure(Integer.toString(status),message));
    }
    @PreDestroy public void shutdown() { renewals.shutdownNow(); }
}
