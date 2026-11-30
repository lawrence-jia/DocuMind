package com.documind.kb.web;

import com.documind.foundation.context.UserContext;
import com.documind.foundation.dto.Results;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.*;
import org.springframework.web.servlet.HandlerInterceptor;
import jakarta.servlet.http.*;

/** 当前采用共享知识库：HTTP 管理、源文件、日志统一仅管理员可见；问答内部检索不受影响。 */
@Configuration
@RequiredArgsConstructor
public class KnowledgeAccessConfiguration implements WebMvcConfigurer {
    private final ObjectMapper json;
    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
                if ("OPTIONS".equals(request.getMethod()) || "admin".equals(UserContext.getRole())) return true;
                response.setStatus(403); response.setContentType("application/json;charset=UTF-8");
                json.writeValue(response.getWriter(), Results.failure("403", "仅管理员可访问知识库管理、原文件及处理日志"));
                return false;
            }
        }).addPathPatterns("/knowledge-base", "/knowledge-base/**").order(100);
    }
}
