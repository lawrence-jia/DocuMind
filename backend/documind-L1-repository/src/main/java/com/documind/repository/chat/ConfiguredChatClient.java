package com.documind.repository.chat;

import com.documind.foundation.exceptions.ClientException;
import com.documind.repository.embedding.config.AiModelProperties;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
public class ConfiguredChatClient implements ChatClient {
    private final AiModelProperties properties;
    private final Map<String, ChatProtocolAdapter> adapters;

    public ConfiguredChatClient(AiModelProperties properties, List<ChatProtocolAdapter> adapters) {
        this.properties = properties;
        this.adapters = adapters.stream().collect(Collectors.toUnmodifiableMap(
                ChatProtocolAdapter::protocol, Function.identity()));
    }

    @Override
    public Call newCall(ChatRequest request) {
        var matches = properties.getChat().getCandidates().stream()
                .filter(model -> request.modelId().equals(model.getId())).toList();
        if (matches.size() != 1) throw new ClientException("Chat 模型不存在或 ID 配置重复");
        var model = matches.get(0);
        if (!Boolean.TRUE.equals(model.getEnabled())) throw new ClientException("Chat 模型未启用");
        String protocol = model.getProtocol();
        var adapter = protocol == null ? null : adapters.get(protocol.strip().toLowerCase(Locale.ROOT));
        if (adapter == null) throw new ClientException("未配置支持的 Chat 协议适配器");
        return adapter.newCall(request, model);
    }
}
