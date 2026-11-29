package com.documind.identity.config;

import cn.dev33.satoken.interceptor.SaInterceptor;
import cn.dev33.satoken.stp.StpUtil;
import com.documind.identity.interceptor.UserContextInterceptor;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.rmi.registry.Registry;

/**
 * Sa-Token Web 配置
 *
 * <p>实现 {@link WebMvcConfigurer}，向 Spring MVC 注册 sa-token 登录拦截器，
 * 对所有进入 Controller 的请求进行登录态校验（{@link StpUtil#checkLogin()}）。
 *
 * <p>同时通过 {@code addInterceptors} 的 {@code excludePathPatterns}
 * 把「不需要登录」的端点排除掉：{@code /auth/**}（登录/登出）和 {@code /error}（框架错误页）。
 *
 * <p>关键注解：
 * <ul>
 *   <li>{@link Configuration @Configuration}：标注为 Spring 配置类，
 *       内部 {@code @Bean} 会被注册到容器；本类没有显式 {@code @Bean}，
 *       是通过实现 {@link WebMvcConfigurer} 接口把配置「注入」到 MVC 流程中。</li>
 *   <li>{@link WebMvcConfigurer}：Spring MVC 的扩展点，
 *       实现该接口的方法可拦截器、CORS、静态资源等。</li>
 *   <li>{@link InterceptorRegistry}：拦截器注册器，
 *       {@code addInterceptor} 添加拦截器，{@code addPathPatterns} 指定作用路径，
 *       {@code excludePathPatterns} 指定放行路径。</li>
 *   <li>{@link RequestContextHolder}：Spring 提供的「线程绑定请求上下文」工具，
 *       在非 Controller 上下文（如拦截器）中获取当前请求对象。</li>
 *   <li>{@link ServletRequestAttributes}：请求属性封装，提供 {@code getRequest()} 获取 servlet 请求对象。</li>
 *   <li>{@link DispatcherType}：Servlet 规范定义的请求调度类型枚举
 *       （{@code REQUEST/FORWARD/INCLUDE/ASYNC/ERROR}）。</li>
 * </ul>
 */
@Configuration
@RequiredArgsConstructor
public class SaTokenConfig implements WebMvcConfigurer {


    private final UserContextInterceptor userContextInterceptor;
    /**
     * 注册 sa-token 登录拦截器
     *
     * <p>拦截所有路径（{@code "/**"}），但放行 {@code /auth/**}（登录、登出）和 {@code /error}（错误页）。
     * 拦截逻辑内做了三件事：
     * <ol>
     *   <li>放行「异步分发」请求：项目用 SSE 流式返回 LLM 回答，
     *       异步阶段会再次进入拦截器，登录态已在校验主流程通过，这里直接 return 避免重复拦截。</li>
     *   <li>放行「OPTIONS 预检」请求：浏览器跨域访问非简单请求时会先发 OPTIONS 探活，
     *       该请求不带登录态，如果走正常登录校验会被误判为未登录拦截，
     *       导致整个跨域请求发不出去。</li>
     *   <li>其他请求统一调用 {@link StpUtil#checkLogin()} 校验登录态，
     *       未登录则抛 {@code NotLoginException}，由 {@code GlobalExceptionHandler} 统一转为响应。</li>
     * </ol>
     *
     * @param registry 拦截器注册器
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new SaInterceptor(handler -> {
            // ServletRequestAttributes 是 Spring 对 HTTP 请求及其相关属性的封装对象
            //handler 是 SaHolder，不是 HttpServletRequest，目的是为了兼容多个框架
            // getRequest() 返回当前请求对象，getResponse() 返回响应对象
            ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attrs != null) {
                HttpServletRequest request = attrs.getRequest();
                // request.getDispatcherType() 返回当前请求的阶段：
                //   REQUEST = 普通请求；FORWARD = 转发；INCLUDE = 包含；ASYNC = 异步分发
                if (request.getDispatcherType() == DispatcherType.ASYNC) {
                    // 异步放行：项目使用 SSE，必须以异步方式流式返回 LLM 回答
                    return;
                }
                // request.getMethod() 返回请求方法：OPTIONS、GET、POST 等
                if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
                    // CORS 预检放行：跨域是浏览器同源策略导致的「不同源（协议/域名/端口不同）请求被拦截」问题，
                    // 前后端分离项目必须解决；解决方式是后端通过 CORS 配置明确声明「允许哪些源跨域访问」。
                    // 本项目两处配合：
                    //   1) WebConfig 的 addCorsMappings 配置允许所有来源、方法、头（含 Authorization）
                    //   2) 本拦截器对 OPTIONS 预检请求直接放行——预检请求不带登录态，
                    //      如果不放行会被误判为未登录拦截，导致浏览器的整个跨域请求发不出去
                    return;
                }
            }
            StpUtil.checkLogin();
        })).addPathPatterns("/**")
                .excludePathPatterns("/auth/**", "/error", "/health/live", "/r/*");

        registry.addInterceptor(userContextInterceptor)
                .addPathPatterns("/**")
                .excludePathPatterns("/auth/**", "/error", "/health/live", "/r/*");
    }


}

