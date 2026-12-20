package com.documind.repository.chat.client;

import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.repository.chat.*;
import com.documind.repository.embedding.config.AiModelProperties;
import com.google.gson.*;
import okhttp3.*;
import okio.BufferedSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class OpenAiCompatibleChatAdapter implements ChatProtocolAdapter {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private final OkHttpClient http;

    public OpenAiCompatibleChatAdapter(@Qualifier("steamingHttpClient") OkHttpClient http) {
        this.http = http;
    }

    @Override
    public String protocol() { return "openai-compatible"; }

    @Override
    public ChatClient.Call newCall(ChatRequest request, AiModelProperties.ChatModelCandidate model) {
        HttpUrl base = model.getUrl() == null ? null : HttpUrl.parse(model.getUrl());
        if (base == null || !base.username().isEmpty() || !base.password().isEmpty()
                || base.query() != null || base.fragment() != null)
            throw new ClientException("Chat url 必须是无凭据、查询参数和片段的 HTTP/HTTPS API 基础地址");
        if (model.getModel() == null || model.getModel().isBlank()) throw new ClientException("请配置 Chat 模型名称");
        if (!"max_tokens".equals(model.getMaxTokensField()) && !"max_completion_tokens".equals(model.getMaxTokensField()))
            throw new ClientException("Chat max-tokens-field 仅支持 max_tokens 或 max_completion_tokens");
        for (int seconds : new int[]{model.getConnectTimeoutSeconds(), model.getReadTimeoutSeconds(), model.getCallTimeoutSeconds()})
            if (seconds < 1 || seconds > 3600) throw new ClientException("Chat 超时必须在 1～3600 秒之间");
        if (model.getMaxEventBytes() < 1024 || model.getMaxEventBytes() > 1_048_576
                || model.getMaxResponseBytes() < model.getMaxEventBytes() || model.getMaxResponseBytes() > 67_108_864)
            throw new ClientException("Chat 流大小限制配置无效");
        String key = model.getApiKey();
        if (key != null && !key.isEmpty() && key.chars().anyMatch(c -> c < 33 || c > 126))
            throw new ClientException("Chat API Key 包含非法字符");

        var body = new JsonObject();
        body.addProperty("model", model.getModel());
        body.addProperty("stream", true);
        body.addProperty(model.getMaxTokensField(), request.maxOutputTokens());
        if (request.temperature() != null) {
            body.addProperty("temperature", request.temperature());
        }
        if (request.reasoningEffort() != null && !request.reasoningEffort().isBlank()) {
            body.addProperty("reasoning_effort", request.reasoningEffort().strip());
        }
        var messages = new JsonArray();
        for (var message : request.messages()) {
            var item = new JsonObject();
            item.addProperty("role", message.role().name().toLowerCase(Locale.ROOT));
            if(message.imageUrls().isEmpty())item.addProperty("content",message.content());
            else {
                if(!model.isSupportsImages())throw new ClientException("所选模型未配置图片能力");
                var parts=new JsonArray();var textPart=new JsonObject();textPart.addProperty("type","text");textPart.addProperty("text",message.content());parts.add(textPart);
                for(String image:message.imageUrls()) {
                    if(!image.startsWith("data:image/") && !image.startsWith("https://") && !image.startsWith("http://"))throw new ClientException("视觉图片必须先解析为可访问的资源");
                    var part=new JsonObject();part.addProperty("type","image_url");var url=new JsonObject();url.addProperty("url",image);part.add("image_url",url);parts.add(part);
                }
                item.add("content",parts);
            }
            messages.add(item);
        }
        body.add("messages", messages);
        var endpoint = base.newBuilder();
        if (!base.encodedPath().endsWith("/")) endpoint.addPathSegment("");
        endpoint.addPathSegments("chat/completions");
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        var requestBody = new RequestBody() {
            @Override public MediaType contentType() { return JSON; }
            @Override public long contentLength() { return payload.length; }
            // 503/Retry-After 等 follow-up 不受 retryOnConnectionFailure 控制。
            @Override public boolean isOneShot() { return true; }
            @Override public void writeTo(okio.BufferedSink sink) throws IOException { sink.write(payload); }
        };
        var builder = new Request.Builder().url(endpoint.build())
                .header("Accept", "text/event-stream").post(requestBody);
        if (key != null && !key.isEmpty()) builder.header("Authorization", "Bearer " + key);
        var client = http.newBuilder().retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false)
                .connectTimeout(Duration.ofSeconds(model.getConnectTimeoutSeconds()))
                .readTimeout(Duration.ofSeconds(model.getReadTimeoutSeconds()))
                .callTimeout(Duration.ofSeconds(model.getCallTimeoutSeconds())).build();
        return new StreamingCall(client.newCall(builder.build()), model.getMaxEventBytes(), model.getMaxResponseBytes());
    }

    private static final class StreamingCall implements ChatClient.Call {
        private final okhttp3.Call call;
        private final int maxEventBytes;
        private final long maxResponseBytes;
        private final AtomicBoolean executed = new AtomicBoolean();
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private boolean finished;
        private boolean hasText;

        private StreamingCall(okhttp3.Call call, int maxEventBytes, long maxResponseBytes) {
            this.call = call;
            this.maxEventBytes = maxEventBytes;
            this.maxResponseBytes = maxResponseBytes;
        }

        @Override
        public void execute(ChatClient.DeltaListener listener) {
            Objects.requireNonNull(listener);
            if (!executed.compareAndSet(false, true)) throw new IllegalStateException("模型调用只能执行一次");
            requireActive();
            try (Response response = call.execute()) {
                requireActive();
                if (!response.isSuccessful()) throw new ServiceException("Chat 模型请求失败：HTTP " + response.code());
                ResponseBody body = response.body();
                MediaType type = body == null ? null : body.contentType();
                if (type == null || !"text".equals(type.type()) || !"event-stream".equals(type.subtype()))
                    throw new ServiceException("Chat 响应不是 SSE 流，请检查协议和 API 基础地址");
                read(body.source(), listener);
                requireActive();
            } catch (IOException e) {
                requireActive();
                // 底层异常可能包含流片段或请求地址，不向外携带原文。
                throw new ServiceException("Chat 连接、读取超时或流异常中断");
            }
        }

        @Override
        public void cancel() {
            cancelled.set(true);
            call.cancel();
        }

        private void requireActive() {
            if (cancelled.get()) throw new CancellationException("模型调用已取消");
            // OkHttp 总超时也会取消连接，不能把它归类为用户主动停止。
            if (call.isCanceled()) throw new ServiceException("Chat 总调用超时");
        }

        private void read(BufferedSource source, ChatClient.DeltaListener listener) throws IOException {
            var event = new StringBuilder();
            long eventBytes = 0, responseBytes = 0;
            while (!source.exhausted()) {
                requireActive();
                String line = source.readUtf8LineStrict(maxEventBytes);
                responseBytes += line.getBytes(StandardCharsets.UTF_8).length + 2L;
                if (responseBytes > maxResponseBytes) throw new ServiceException("Chat 流超过大小限制");
                if (line.isEmpty()) {
                    if (!event.isEmpty()) {
                        String data = event.substring(0, event.length() - 1);
                        if ("[DONE]".equals(data)) {
                            if (!finished || !hasText) throw new ServiceException("Chat 流未正常完成或未返回正文");
                            return;
                        }
                        consume(data, listener);
                        event.setLength(0);
                        eventBytes = 0;
                    }
                } else if (line.startsWith("data:")) {
                    String value = line.substring(5);
                    if (value.startsWith(" ")) value = value.substring(1);
                    eventBytes += value.getBytes(StandardCharsets.UTF_8).length + 1L;
                    if (eventBytes > maxEventBytes) throw new ServiceException("Chat 事件超过大小限制");
                    event.append(value).append('\n');
                }
            }
            throw new ServiceException("Chat 流缺少完成标志");
        }

        private void consume(String data, ChatClient.DeltaListener listener) {
            final JsonObject event;
            try {
                JsonElement parsed = JsonParser.parseString(data);
                if (!parsed.isJsonObject()) throw new JsonParseException("event");
                event = parsed.getAsJsonObject();
            } catch (JsonParseException | IllegalStateException e) {
                throw new ServiceException("Chat 流包含无效 JSON 事件");
            }
            if (event.has("error")) throw new ServiceException("Chat 服务返回错误事件");
            JsonElement choices = event.get("choices");
            if (choices == null || !choices.isJsonArray()) throw new ServiceException("Chat 事件缺少 choices 数组");
            JsonArray array = choices.getAsJsonArray();
            if (array.isEmpty()) return;
            if (array.size() != 1 || !array.get(0).isJsonObject()) throw new ServiceException("Chat 仅支持单个文本回答");
            JsonObject choice = array.get(0).getAsJsonObject();
            JsonElement index = choice.get("index");
            if (index == null || !index.isJsonPrimitive() || !index.getAsJsonPrimitive().isNumber()
                    || !"0".equals(index.getAsString()))
                throw new ServiceException("Chat 回答序号无效");
            JsonElement value = choice.get("delta");
            if (value == null || !value.isJsonObject()) throw new ServiceException("Chat 事件缺少 delta 对象");
            JsonObject delta = value.getAsJsonObject();
            JsonElement tools = delta.get("tool_calls");
            if (tools != null && !tools.isJsonNull() && (!tools.isJsonArray() || !tools.getAsJsonArray().isEmpty()))
                throw new ServiceException("Chat 返回了尚不支持的工具调用");
            JsonElement function = delta.get("function_call");
            if (function != null && !function.isJsonNull()) throw new ServiceException("Chat 返回了尚不支持的函数调用");
            JsonElement refusal = delta.get("refusal");
            if (refusal != null && !refusal.isJsonNull()
                    && (!refusal.isJsonPrimitive() || !refusal.getAsJsonPrimitive().isString() || !refusal.getAsString().isEmpty()))
                throw new ServiceException("Chat 服务拒绝生成文本回答");
            JsonElement content = delta.get("content");
            if (content != null && !content.isJsonNull()) {
                if (!content.isJsonPrimitive() || !content.getAsJsonPrimitive().isString())
                    throw new ServiceException("Chat 正文增量类型无效");
                String text = content.getAsString();
                if (!text.isEmpty()) {
                    if (finished) throw new ServiceException("Chat 完成事件后仍有正文");
                    requireActive();
                    listener.onDelta(text);
                    hasText |= !text.isBlank();
                }
            }
            JsonElement reason = choice.get("finish_reason");
            if (reason != null && !reason.isJsonNull()) {
                if (!reason.isJsonPrimitive() || !reason.getAsJsonPrimitive().isString())
                    throw new ServiceException("Chat 结束原因格式无效");
                if ("length".equals(reason.getAsString())) throw new ServiceException("Chat 回答达到输出上限，内容被截断");
                if (!"stop".equals(reason.getAsString())) throw new ServiceException("Chat 未正常结束文本生成");
                finished = true;
            }
        }
    }
}
