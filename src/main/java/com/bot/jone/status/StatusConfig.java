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
     * 可选：NapCat WebUI 后端地址（含端口）。默认同机的 127.0.0.1:6099
     * （J-One 与 NapCat/QQ 部署在同一台 termux，localhost 即可）。
     * QQ 版本不在 OneBot 11 WS 协议里，只能从 NapCat WebUI 后端的
     * GET /api/base/QQVersion 取（注意是 /api/base/ 前缀）。
     */
    private String napcatWebuiUrl = "http://127.0.0.1:6099";

    /**
     * NapCat WebUI 的原始 token（WebUI 面板 URL 里的 ?token= 值 / 配置里的明文 token，
     * 形如 4cde7ccc1220），不是浏览器请求头里那串 base64 签名凭证。
     * 拉取 QQ 版本时会先用它 POST /api/auth/login 换取临时签名凭证（SHA256(token+".napcat")
     * -> hash），再用该凭证 Bearer 调 /api/base/QQVersion。留空则不拉取，降级到 qq-version / unknown。
     */
    private String napcatWebuiToken = "";

    /** 兜底：拉取失败 / 未配置 WebUI / WebUI 返回 unknown 时显示的 QQ 版本；可手动填真实版本号，默认 unknown。 */
    private String qqVersion = "unknown";
}
