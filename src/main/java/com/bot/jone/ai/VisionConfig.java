package com.bot.jone.ai;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 视觉模型配置（前缀 bot.vision）。
 *
 * 与 {@link AiConfig} 完全独立：聊天继续用原来的文本模型（如 deepseek-flash），
 * 识图时单独走这里配置的视觉模型（如 qwen-vl-max）。两套配置字段保持一致，
 * 前端在「AI 模型配置」页用文本/视觉切换分别编辑。
 */
@Data
@Component
@ConfigurationProperties(prefix = "bot.vision")
public class VisionConfig {

    /** 是否启用识图。关闭时带图消息仍走文本模型，图片仅作占位符。 */
    private boolean enabled = false;

    private String apiKey;
    private String apiUrl;
    private String model;

    /** OpenAI 兼容聊天补全路径，拼接在 api-url 之后 */
    private String chatPath = "/chat/completions";
    private String authHeader = "Authorization";
    private String authScheme = "Bearer";

    private int maxTokens = 1024;
    private double temperature = 0.7;
    private int timeoutSeconds = 60;

    /** 单次识图最多送入模型的图片数（多图转发防刷屏、防超 token） */
    private int maxImages = 3;

    public int getTimeoutMillis() {
        return timeoutSeconds * 1000;
    }
}
