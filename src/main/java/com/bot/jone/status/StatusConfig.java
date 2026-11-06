package com.bot.jone.status;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 状态面板（/状态 命令）渲染配置。
 * 截图链路与 SekaiImageRenderer 相同：HTML -> 本地无头 Chromium -> PNG。
 */
@Data
@Component
@ConfigurationProperties("bot.status")
public class StatusConfig {

    /** 截图窗口宽度(px)，模板面板 920 宽 + 左右留白（供裁剪保留阴影） */
    private int renderWidth = 1000;

    /** 截图窗口高度(px)，模板面板约 610 高 + 上下留白（供裁剪保留阴影） */
    private int renderHeight = 820;

    /**
     * proot-distro 二进制路径。部署在 Android/Termux 时经它调 Debian 容器内的 chromium；
     * 若在普通 Linux（chromium 直接在 PATH）运行，置空即可走裸 chromium。
     */
    private String renderProotBin = "/data/data/com.termux/files/usr/bin/proot-distro";

    /** proot 容器名（chromium 装在哪个 proot-distro 容器里），默认 debian */
    private String renderContainer = "debian";

    /** 渲染临时目录（HTML/PNG/profile），需在 Termux home 下以便容器读写，默认 ./data/status-render */
    private String renderTempDir = "./data/status-render";

    /**
     * 可选：NapCat WebUI 后端地址（含端口），如 http://127.0.0.1:6099。
     * 留空则不向 NapCat 拉取 QQ 版本（QQ 版本不在 OneBot 11 WS 协议里，只能从 NapCat WebUI
     * 后端的 GET /api/QQVersion 取）。J-One 与 NapCat 同机部署时填 localhost 即可。
     */
    private String napcatWebuiUrl = "";

    /** NapCat WebUI token（WebUI 面板 URL 里的 ?token= 参数）。拉取 QQ 版本时作为 query 参数附带。 */
    private String napcatWebuiToken = "";

    /** 兜底：拉取失败或未配置 WebUI 时显示的 QQ 版本；可手动填真实版本号，默认 unknown。 */
    private String qqVersion = "unknown";
}
