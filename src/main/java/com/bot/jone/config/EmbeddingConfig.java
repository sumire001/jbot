package com.bot.jone.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 向量模型（Embedding）API 配置，前缀 bot.embedding。
 *
 * 与本地 ONNX 模型（bot.models / EmbeddingService）互不冲突：
 * 这里配置的是 OpenAI 兼容的 /embeddings 远程接口，供 WebUI 的模型配置列表使用。
 */
@Data
@Component
@ConfigurationProperties(prefix = "bot.embedding")
public class EmbeddingConfig {

    /** 是否启用当前向量模型配置 */
    private boolean enabled = false;

    private String apiKey;
    /** OpenAI 兼容 base 地址；调用方按需拼 /embeddings，统一与文本/视觉填写习惯 */
    private String apiUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
    private String model = "text-embedding-v3";

    /** 向量维度；0 表示使用模型默认值 */
    private int dimensions = 1024;

    private int timeoutSeconds = 60;

    public int getTimeoutMillis() {
        return timeoutSeconds * 1000;
    }
}
