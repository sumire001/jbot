package com.bot.jone.config;

import com.bot.jone.ai.AiConfig;
import com.bot.jone.ai.VisionConfig;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 模型配置列表管理器。
 *
 * 文本 / 视觉 / 向量三类模型各自维护一组配置，同一类最多只能启用一个。
 * 配置列表持久化到 ./config/application.yml 的 bot.model-profiles.*；
 * 当前启用的配置会同步写入 bot.ai.* / bot.vision.* / bot.embedding.* 并热更新内存，
 * 保证旧配置与旧链路完全兼容。
 */
@Slf4j
@Component
public class ModelProfileManager {

    private static final String PREFIX = "bot.model-profiles";
    private static final List<String> TYPES = Arrays.asList("text", "vision", "embedding");

    @Autowired
    private AiConfig aiConfig;

    @Autowired
    private VisionConfig visionConfig;

    @Autowired
    private EmbeddingConfig embeddingConfig;

    @Autowired
    private ConfigHotReloadManager hotReloadManager;

    private final Map<String, List<Profile>> store = new LinkedHashMap<>();

    @PostConstruct
    public synchronized void init() {
        for (String type : TYPES) store.put(type, new ArrayList<>());

        Object saved = YamlFileUpdater.read(PREFIX);
        if (saved instanceof Map) {
            Map<?, ?> root = (Map<?, ?>) saved;
            for (String type : TYPES) {
                Object list = root.get(type);
                if (list instanceof List) {
                    for (Object item : (List<?>) list) {
                        if (item instanceof Map) {
                            store.get(type).add(fromMap((Map<?, ?>) item, type));
                        }
                    }
                }
            }
        }

        boolean changed = false;
        for (String type : TYPES) {
            if (store.get(type).isEmpty()) {
                store.get(type).add(seedFromCurrentConfig(type));
                changed = true;
            }
            changed |= normalize(type);
        }
        if (changed) persist();
        applyActiveAll();
        log.info("[模型配置] 已加载: text={}, vision={}, embedding={}",
                store.get("text").size(), store.get("vision").size(), store.get("embedding").size());
    }

    public synchronized Map<String, Object> getAll() {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String type : TYPES) {
            List<Map<String, Object>> list = new ArrayList<>();
            for (Profile p : store.get(type)) list.add(toMap(p));
            result.put(type, list);
        }
        return result;
    }

    public synchronized Map<String, Object> save(String type, Map<String, Object> body) {
        checkType(type);
        if (body == null) throw new IllegalArgumentException("配置不能为空");

        String id = str(body.get("id"));
        Profile incoming = fromMap(body, type);
        List<Profile> list = store.get(type);

        Profile existing = find(list, id);
        if (existing != null) {
            incoming.setId(existing.getId());
            int idx = list.indexOf(existing);
            list.set(idx, incoming);
        } else {
            incoming.setId(newId(type));
            list.add(incoming);
        }

        normalize(type);
        persist();
        applyActive(type);
        log.info("[模型配置] 保存 {}: {} ({})", type, incoming.getName(), incoming.getModel());
        return toMap(find(list, incoming.getId()));
    }

    public synchronized void delete(String type, String id) {
        checkType(type);
        List<Profile> list = store.get(type);
        Profile target = find(list, id);
        if (target == null) throw new IllegalArgumentException("未找到该配置");
        list.remove(target);
        persist();
        applyActive(type);
        log.info("[模型配置] 删除 {}: {}", type, target.getName());
    }

    public synchronized Map<String, Object> enable(String type, String id) {
        checkType(type);
        List<Profile> list = store.get(type);
        Profile target = find(list, id);
        if (target == null) throw new IllegalArgumentException("未找到该配置");
        for (Profile p : list) p.setEnabled(p == target);
        persist();
        applyActive(type);
        log.info("[模型配置] 启用 {}: {}", type, target.getName());
        return toMap(target);
    }

    /* ===================== 内部逻辑 ===================== */

    private void checkType(String type) {
        if (!TYPES.contains(type)) throw new IllegalArgumentException("不支持的模型类型: " + type);
    }

    private Profile find(List<Profile> list, String id) {
        if (id == null || id.isEmpty()) return null;
        for (Profile p : list) {
            if (id.equals(p.getId())) return p;
        }
        return null;
    }

    private String newId(String type) {
        return type + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    /** 统一补齐默认值、ID/名称，并保证同类最多一个启用 */
    private boolean normalize(String type) {
        List<Profile> list = store.get(type);
        boolean changed = false;
        boolean hasEnabled = false;
        for (Profile p : list) {
            if (p.getId() == null || p.getId().trim().isEmpty()) {
                p.setId(newId(type));
                changed = true;
            }
            if (p.getName() == null || p.getName().trim().isEmpty()) {
                p.setName((p.getModel() == null || p.getModel().trim().isEmpty()) ? "未命名模型" : p.getModel());
                changed = true;
            }
            if (p.getApiUrl() == null) { p.setApiUrl(""); changed = true; }
            if (p.getApiKey() == null) { p.setApiKey(""); changed = true; }
            if (p.getModel() == null) { p.setModel(""); changed = true; }
            if (p.getMaxTokens() <= 0) { p.setMaxTokens(1024); changed = true; }
            if (p.getTemperature() < 0 || p.getTemperature() > 2) { p.setTemperature(0.7); changed = true; }
            if (p.getTimeoutSeconds() <= 0) { p.setTimeoutSeconds(60); changed = true; }
            if (p.getHistoryMaxContext() <= 0) { p.setHistoryMaxContext(10); changed = true; }
            if (p.getMaxImages() <= 0) { p.setMaxImages(3); changed = true; }
            if (p.getDimensions() <= 0) { p.setDimensions(1024); changed = true; }
            if (p.isEnabled()) {
                if (hasEnabled) { p.setEnabled(false); changed = true; }
                else hasEnabled = true;
            }
        }
        return changed;
    }

    private Profile seedFromCurrentConfig(String type) {
        Profile p = new Profile();
        p.setId(type + "-default");
        if ("text".equals(type)) {
            p.setName(aiConfig.getModel() == null || aiConfig.getModel().isEmpty() ? "默认文本模型" : aiConfig.getModel());
            p.setEnabled(aiConfig.isEnabled());
            p.setApiKey(aiConfig.getApiKey());
            p.setApiUrl(aiConfig.getApiUrl());
            p.setModel(aiConfig.getModel());
            p.setMaxTokens(aiConfig.getMaxTokens());
            p.setTemperature(aiConfig.getTemperature());
            p.setTimeoutSeconds(aiConfig.getTimeoutSeconds());
            p.setHistoryMaxContext(aiConfig.getHistoryMaxContext());
        } else if ("vision".equals(type)) {
            p.setName(visionConfig.getModel() == null || visionConfig.getModel().isEmpty() ? "默认视觉模型" : visionConfig.getModel());
            p.setEnabled(visionConfig.isEnabled());
            p.setApiKey(visionConfig.getApiKey());
            p.setApiUrl(visionConfig.getApiUrl());
            p.setModel(visionConfig.getModel());
            p.setMaxTokens(visionConfig.getMaxTokens());
            p.setTemperature(visionConfig.getTemperature());
            p.setTimeoutSeconds(visionConfig.getTimeoutSeconds());
            p.setMaxImages(visionConfig.getMaxImages());
        } else {
            p.setName(embeddingConfig.getModel() == null || embeddingConfig.getModel().isEmpty() ? "默认向量模型" : embeddingConfig.getModel());
            p.setEnabled(embeddingConfig.isEnabled());
            p.setApiKey(embeddingConfig.getApiKey());
            p.setApiUrl(embeddingConfig.getApiUrl());
            p.setModel(embeddingConfig.getModel());
            p.setDimensions(embeddingConfig.getDimensions());
            p.setTimeoutSeconds(embeddingConfig.getTimeoutSeconds());
        }
        return p;
    }

    private void persist() {
        Map<String, Object> entries = new LinkedHashMap<>();
        for (String type : TYPES) {
            List<Map<String, Object>> list = new ArrayList<>();
            for (Profile p : store.get(type)) list.add(toMap(p));
            entries.put(PREFIX + "." + type, list);
        }
        YamlFileUpdater.updateAll(entries);
    }

    private void applyActiveAll() {
        for (String type : TYPES) applyActive(type);
    }

    private void applyActive(String type) {
        Profile p = null;
        for (Profile item : store.get(type)) {
            if (item.isEnabled()) { p = item; break; }
        }
        if (p == null) {
            // 没有启用项：关闭对应能力，但保留已有连接参数
            if ("text".equals(type)) {
                hotReloadManager.updateAiConfig(false, aiConfig.getApiKey(), aiConfig.getApiUrl(), aiConfig.getModel(),
                        aiConfig.getMaxTokens(), aiConfig.getTemperature(), aiConfig.getTimeoutSeconds(),
                        aiConfig.getHistoryMaxContext());
            } else if ("vision".equals(type)) {
                hotReloadManager.updateVisionConfig(false, visionConfig.getApiKey(), visionConfig.getApiUrl(),
                        visionConfig.getModel(), visionConfig.getMaxTokens(), visionConfig.getTemperature(),
                        visionConfig.getTimeoutSeconds(), visionConfig.getMaxImages());
            } else {
                hotReloadManager.updateEmbeddingConfig(false, embeddingConfig.getApiKey(), embeddingConfig.getApiUrl(),
                        embeddingConfig.getModel(), embeddingConfig.getDimensions(), embeddingConfig.getTimeoutSeconds());
            }
            return;
        }
        if ("text".equals(type)) {
            hotReloadManager.updateAiConfig(true, p.getApiKey(), p.getApiUrl(), p.getModel(),
                    p.getMaxTokens(), p.getTemperature(), p.getTimeoutSeconds(), p.getHistoryMaxContext(), true);
        } else if ("vision".equals(type)) {
            hotReloadManager.updateVisionConfig(true, p.getApiKey(), p.getApiUrl(), p.getModel(),
                    p.getMaxTokens(), p.getTemperature(), p.getTimeoutSeconds(), p.getMaxImages(), true);
        } else {
            hotReloadManager.updateEmbeddingConfig(true, p.getApiKey(), p.getApiUrl(), p.getModel(),
                    p.getDimensions(), p.getTimeoutSeconds(), true);
        }
    }

    private Profile fromMap(Map<?, ?> m, String type) {
        Profile p = new Profile();
        p.setId(str(m.get("id")));
        p.setName(str(m.get("name")));
        Object en = m.get("enabled");
        p.setEnabled(en instanceof Boolean ? (Boolean) en : (en != null && Boolean.parseBoolean(en.toString())));
        p.setApiKey(str(m.get("apiKey")));
        p.setApiUrl(str(m.get("apiUrl")));
        p.setModel(str(m.get("model")));
        p.setMaxTokens(intVal(m.get("maxTokens"), 1024));
        p.setTemperature(doubleVal(m.get("temperature"), 0.7));
        p.setTimeoutSeconds(intVal(m.get("timeoutSeconds"), 60));
        p.setHistoryMaxContext(intVal(m.get("historyMaxContext"), 10));
        p.setMaxImages(intVal(m.get("maxImages"), 3));
        p.setDimensions(intVal(m.get("dimensions"), 1024));
        return p;
    }

    private Map<String, Object> toMap(Profile p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.getId());
        m.put("name", p.getName());
        m.put("enabled", p.isEnabled());
        m.put("apiKey", p.getApiKey());
        m.put("apiUrl", p.getApiUrl());
        m.put("model", p.getModel());
        m.put("maxTokens", p.getMaxTokens());
        m.put("temperature", p.getTemperature());
        m.put("timeoutSeconds", p.getTimeoutSeconds());
        m.put("historyMaxContext", p.getHistoryMaxContext());
        m.put("maxImages", p.getMaxImages());
        m.put("dimensions", p.getDimensions());
        return m;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static int intVal(Object o, int def) {
        if (o == null) return def;
        try { return Integer.parseInt(String.valueOf(o).trim()); }
        catch (Exception e) { return def; }
    }

    private static double doubleVal(Object o, double def) {
        if (o == null) return def;
        try { return Double.parseDouble(String.valueOf(o).trim()); }
        catch (Exception e) { return def; }
    }

    @Data
    public static class Profile {
        private String id;
        private String name;
        private boolean enabled;
        private String apiKey = "";
        private String apiUrl = "";
        private String model = "";
        private int maxTokens = 1024;
        private double temperature = 0.7;
        private int timeoutSeconds = 60;
        private int historyMaxContext = 10;
        private int maxImages = 3;
        private int dimensions = 1024;
    }
}
