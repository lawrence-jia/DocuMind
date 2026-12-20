package com.documind.foundation.config;


import okhttp3.OkHttpClient;
import okhttp3.Dispatcher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.time.Duration;
/**
 *
 streamingHttpClient（默认 @Primary）：
    定位：用于大模型 SSE 流式生成、长连接通信。
    特点：连接超时 30s，readTimeout 和 callTimeout 设为 0（不限时），
    避免大模型流式输出过程中断开。
 syncHttpClient（命名 Bean）：
 定位：用于常规同步网络请求与远程资源拉取。
 特点：连接超时 10s，读写超时 30s，整体调用超时 45s。
 应用场景：注入到HttpClientHelper、MinerU 文档解析以及 You.com 搜索插件中使用。
 */
@Configuration
public class HttpClientConfig {

    /**
     * OkHttp defaults to five in-flight requests per host. That silently throttles the
     * retrieval pipeline when several user queries concurrently call the same embedding,
     * reranker, or chat endpoint. The application already bounds work with its own resource
     * limiters, so the transport pool only needs enough headroom for those bounded callers.
     */
    private static Dispatcher dispatcher() {
        var dispatcher = new Dispatcher();
        dispatcher.setMaxRequests(32);
        dispatcher.setMaxRequestsPerHost(16);
        return dispatcher;
    }

    /**
     * 流式 HTTP 客户端（Primary）
     */
    @Bean
    @Primary
    public OkHttpClient steamingHttpClient(){
        return new OkHttpClient.Builder()
                .dispatcher(dispatcher())
                .connectTimeout(Duration.ofSeconds(30))
                .writeTimeout(Duration.ofSeconds(60))
                .readTimeout(Duration.ZERO)
                .callTimeout(Duration.ZERO)
                .retryOnConnectionFailure(true)
                .build();
    }

    /**
     * 同步 HTTP 客户端
     */
    @Bean
    public OkHttpClient syncHttpClient() {
        return new OkHttpClient.Builder()
                .dispatcher(dispatcher())
                .connectTimeout(Duration.ofSeconds(10))
                .writeTimeout(Duration.ofSeconds(30))
                .readTimeout(Duration.ofSeconds(30))
                .callTimeout(Duration.ofSeconds(45))
                .retryOnConnectionFailure(true)
                .build();
    }
}
