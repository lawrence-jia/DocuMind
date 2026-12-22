package com.documind.app.system;

import com.documind.foundation.exceptions.ClientException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Bind overrides before Spring creates clients, scheduled tasks, and configuration properties. */
@Component
public final class RuntimeSettings implements BeanFactoryPostProcessor, EnvironmentAware {
    private record Snapshot(String revision, Map<String, JsonNode> overrides) {}
    public record Item(String key, String section, String group, String label, String kind, Double min, Double max,
                       List<String> choices, Object value, Object active, Object base, boolean overridden, boolean pending) {}
    public record View(String revision, boolean managed, boolean applying, boolean rolledBack, List<Item> items) {}
    private final ObjectMapper json = new ObjectMapper();
    private ConfigurableEnvironment env;
    private SettingCatalog catalog;
    private Path dir;
    private boolean managed;
    private Snapshot active;

    @Override
    public void setEnvironment(Environment environment) {
        this.env = (ConfigurableEnvironment) environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        catalog = new SettingCatalog(env);
        String location = env.getProperty("documind.settings-dir", "");
        if (!location.isBlank()) dir = Path.of(location).toAbsolutePath().normalize();
        managed = dir != null && env.getProperty("documind.managed", Boolean.class, false);
        active = read("active.json", new Snapshot("initial", Map.of()));
        if (!active.overrides().isEmpty()) {
            var props = new MapPropertySource("documind-admin", catalog.properties(active.overrides()));
            env.getPropertySources().addFirst(props);
        }
    }

    private boolean exists(String name) { return dir != null && Files.exists(dir.resolve(name)); }

    private Snapshot read(String name, Snapshot fallback) {
        if (!exists(name)) return fallback;
        try {
            var snapshot = json.readValue(dir.resolve(name).toFile(), Snapshot.class);
            var overrides = new java.util.LinkedHashMap<>(snapshot.overrides());
            // A legacy global OPEN override must never opt any library into general answers.
            overrides.remove("rag.chat.adaptiveAllowKnowledge");
            overrides.remove("rag.chat.groundingMode");
            overrides.remove("rag.chat.fallbackStrategy");
            overrides.keySet().removeIf(key -> !catalog.fields.containsKey(key) && (key.equals("rag.chat.adaptiveEnabled")
                    || key.startsWith("rag.chat.skipL1") || key.startsWith("rag.chat.minimalAgent")
                    || key.startsWith("rag.chat.agentic")));
            return new Snapshot(snapshot.revision(), overrides);
        } catch (IOException e) {
            throw new IllegalStateException("系统配置文件不可用，请检查 " + name);
        }
    }

    private void write(String name, byte[] bytes) throws IOException {
        Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path temp = Files.createTempFile(dir, ".settings-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.write(temp, bytes);
            Files.move(temp, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public synchronized View view() {
        Snapshot draft = read("pending.json", active);
        var values = catalog.resolve(draft.overrides());
        var running = catalog.resolve(active.overrides());
        List<Item> items = catalog.fields.values().stream().map(f -> {
            String key = f.key();
            boolean pending = !Objects.equals(draft.overrides().get(key), active.overrides().get(key));
            return new Item(key, f.section(), f.group(), f.label(), f.kind(), f.min(), f.max(), f.choices(),
                    f.display(values.get(key)), f.display(running.get(key)), f.display(f.base()),
                    draft.overrides().containsKey(key), pending);
        }).toList();
        return new View(draft.revision(), managed, exists("apply.request"), exists("rolled-back"), items);
    }

    private Snapshot current(String revision) {
        if (!managed) throw new ClientException("请通过部署脚本启动配置管理");
        if (exists("apply.request")) throw new ClientException("正在应用配置，请稍后重试");
        Snapshot draft = read("pending.json", active);
        if (!draft.revision().equals(revision)) throw new ClientException("配置已更新，请刷新后重新编辑");
        return draft;
    }

    public synchronized View save(String revision, Map<String, JsonNode> changes) throws IOException {
        var draft = current(revision);
        if (changes == null || changes.isEmpty()) throw new ClientException("未提供修改项");
        var next = new LinkedHashMap<>(draft.overrides());
        changes.forEach((key, node) -> {
            var field = catalog.fields.get(key);
            if (field == null || "readonly".equals(field.kind())) throw new ClientException("不支持修改该配置");
            if (node == null || node.isNull()) next.remove(key);
            else next.put(key, node);
        });
        catalog.validateDestinationChange(draft.overrides(), next);
        if (next.equals(active.overrides())) Files.deleteIfExists(dir.resolve("pending.json"));
        else write("pending.json", json.writeValueAsBytes(new Snapshot(UUID.randomUUID().toString(), next)));
        Files.deleteIfExists(dir.resolve("rolled-back"));
        return view();
    }

    public synchronized View discard(String revision) throws IOException {
        current(revision);
        Files.deleteIfExists(dir.resolve("pending.json"));
        Files.deleteIfExists(dir.resolve("rolled-back"));
        return view();
    }

    public synchronized View apply(String revision) throws IOException {
        var draft = current(revision);
        if (!exists("pending.json") || active.overrides().equals(draft.overrides()))
            throw new ClientException("没有待应用的修改");
        catalog.resolve(draft.overrides());
        Files.deleteIfExists(dir.resolve("rolled-back"));
        write("apply.request", json.writeValueAsBytes(revision));
        return view();
    }
}
