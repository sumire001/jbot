package com.bot.jone.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 画廊命令配置：渲染统一复用 B30 的本地 Chromium 截图（SekaiImageRenderer），不再依赖外部 API。
 * 对应 config/application.yml 的 bot.gallery 段。
 *
 * 注意：全部为 ASCII 键名，不会被 Spring 的 @ConfigurationProperties 绑定器丢弃。
 */
@Data
@Component
@ConfigurationProperties("bot.gallery")
public class GalleryConfig {

    /** 是否启用画廊命令 */
    private boolean enabled = true;

    /** 每页列数 */
    private int cols = 6;

    /** 每页行数（每页张数 = cols * rows） */
    private int rows = 7;

    /** 渲染视口宽度（像素），对应 demo 的 897 */
    private int width = 897;

    /** 设备像素比（hcti device_scale）：1=严格页宽，2=视网膜清晰但文件更大 */
    private int scale = 1;

    /** 内嵌前把图片最长边缩放到此值（像素），0=不缩放。控制 base64 体积 */
    private int thumbDim = 360;
}
