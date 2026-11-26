package com.bot.jone.status;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 状态面板渲染：模板 + 实时数据 -> HTML -> 本地无头 Chromium 截图 -> PNG 字节。
 *
 * 截图策略（V2，只截毛玻璃卡片本身）：
 *   1) 先以「大窗口 + 原始布局」渲染一次并 --dump-dom，读出 .dashboard 卡片的自然宽高
 *      （窗口只影响居中位置，不影响卡片自身尺寸，故量得的是真实内容尺寸）。
 *   2) 再以「窗口尺寸 = 卡片宽高 + 2*PAD」渲染一次，同时注入覆盖样式把卡片钉到左上角、
 *      去掉 body 的 flex 居中。这样一次 --screenshot 得到的就是「卡片 + PAD 留白」，
 *      无需 ImageIO 按坐标裁剪（老方案在 proot headless 下因 DSF/坐标错位导致
 *      截到上面、底部被切）。
 *   data 的 key 与 resources/status/status-template.html 里的 {{占位符}} 一一对应，
 *   由 CommandHandler 组装（SystemStatusCollector 本机指标 + OneBot get_version_info 版本号）。
 */
@Slf4j
@Service
public class StatusImageRenderer {

    private static final String TEMPLATE_RESOURCE = "/status/status-template.html";
    private static final String BG_RESOURCE = "/status/status-bg.png";
    private static final long PROC_TIMEOUT_SEC = 90;   // 单次 chromium 进程超时

    /** 量尺寸用的临时大窗口（远大于卡片，避免换行影响宽度测量） */
    private static final int MEASURE_WIDTH = 1600;
    private static final int MEASURE_HEIGHT = 2400;

    /** 注入到 HTML 的测量脚本：load 后把 .dashboard 卡片的视口尺寸写到 <html data-rect="w,h"> */
    private static final String MEASURE_SCRIPT =
            "<script>window.addEventListener('load',function(){var el=document.querySelector('.dashboard');"
                    + "if(el){var r=el.getBoundingClientRect();"
                    + "document.documentElement.setAttribute('data-rect',Math.round(r.width)"
                    + "+','+Math.round(r.height));}});</script>";

    /** 从 --dump-dom 输出中解析 data-rect（仅宽高） */
    private static final Pattern DATA_RECT = Pattern.compile("data-rect=\"(\\d+),(\\d+)\"");

    /** 卡片四周留的边距(px)，用于在窗口里给卡片留一点呼吸空间、保留圆角 */
    private static final int CROP_PAD = 12;

    /** 渲染通关卡时注入的覆盖样式：去掉 body 居中、把卡片钉到左上角 */
    private static final String RENDER_OVERRIDE_STYLE =
            "<style id=\"jone-render-override\">"
                    + "html,body{margin:0!important;padding:0!important;width:auto!important;"
                    + "height:auto!important;min-height:0!important;display:block!important;"
                    + "background:#ffffff!important;}"
                    + "body{min-height:0!important;}"
                    + ".dashboard{margin:" + CROP_PAD + "px!important;}"
                    + "</style>";

    /** 头像下载失败时的占位：模板原版的 SVG 图标（浅色描边） */
    private static final String FALLBACK_AVATAR_SVG =
            "<svg viewBox=\"0 0 24 24\" width=\"28\" height=\"28\" fill=\"none\" "
                    + "stroke=\"rgba(0,0,0,0.35)\" stroke-width=\"1.5\" "
                    + "stroke-linecap=\"round\" stroke-linejoin=\"round\">"
                    + "<rect x=\"3\" y=\"3\" width=\"18\" height=\"18\" rx=\"2\" ry=\"2\"></rect>"
                    + "<circle cx=\"8.5\" cy=\"8.5\" r=\"1.5\"></circle>"
                    + "<polyline points=\"21 15 16 10 5 21\"></polyline></svg>";

    private final StatusConfig config;

    /** 串行化渲染，避免并发 chromium 相互干扰 */
    private final Object lock = new Object();

    /** 模板缓存：只读一次 classpath */
    private volatile String templateCache;

    /** 背景图 base64 缓存：只编码一次 */
    private volatile String bgBase64Cache;

    public StatusImageRenderer(StatusConfig config) {
        this.config = config;
    }

    /**
     * 渲染状态面板。
     * @param data 占位符 -> 值（缺哪个占位符就保留原文，便于肉眼发现问题）
     * @return PNG 字节；失败抛 IllegalStateException（由 CommandHandler 转成提示文本）
     */
    public byte[] render(Map<String, String> data) {
        synchronized (lock) {
            Path dir;
            try {
                dir = Path.of(config.getRenderTempDir()).toAbsolutePath();
                Files.createDirectories(dir);
            } catch (Exception e) {
                throw new IllegalStateException("渲染临时目录创建失败: " + config.getRenderTempDir(), e);
            }
            String tag = System.currentTimeMillis() + "-" + Thread.currentThread().getId();
            Path htmlMeasure = dir.resolve("status_" + tag + "_m.html");
            Path htmlRender = dir.resolve("status_" + tag + "_r.html");
            Path pngFile = dir.resolve("status_" + tag + ".png");
            Path profDir = dir.resolve("prof_" + tag);
            try {
                // 头像只在 render() 里处理一次：fillTemplate 会被调用两次
                // （量尺寸一次 + 真正截图一次），若用 data.remove 取出会在第一次被删掉，
                // 导致截图那次只剩下兜底 SVG 占位图、真实头像永不出现。
                String avatarB64 = data.remove("AVATAR_B64");
                data.put("AVATAR_TAG", (avatarB64 != null && !avatarB64.isBlank())
                        ? "<img class=\"profile-avatar-img\" alt=\"avatar\" "
                          + "src=\"data:image/png;base64," + avatarB64 + "\">"
                        : FALLBACK_AVATAR_SVG);

                // 1) 量卡片自然尺寸
                Files.writeString(htmlMeasure, fillTemplate(data, false), StandardCharsets.UTF_8);
                int[] size = measureSize(htmlMeasure, profDir);
                int w, h;
                if (size != null) {
                    w = size[0];
                    h = size[1];
                } else {
                    // 兜底：量不到就用配置窗口估算，仍能出图（可能略裁，但不会错位/居中bug）
                    log.warn("[Status] 未能量出卡片尺寸，按配置窗口降级渲染");
                    w = 920;
                    h = config.getRenderHeight();
                }

                // 2) 按真实尺寸设窗口 + 钉左上角，一次截图即只含卡片
                Files.writeString(htmlRender, fillTemplate(data, true), StandardCharsets.UTF_8);
                int winW = w + CROP_PAD * 2;
                int winH = h + CROP_PAD * 2;
                boolean ok = screenshot(htmlRender, pngFile, profDir, winW, winH);
                if (!ok || !Files.exists(pngFile) || Files.size(pngFile) == 0) {
                    throw new IllegalStateException("本地 Chromium 截图失败（proot/chromium 未就绪？）");
                }
                byte[] bytes = Files.readAllBytes(pngFile);
                log.info("[Status] 状态面板渲染成功 卡片{}x{} 输出 {} bytes", w, h, bytes.length);
                return bytes;
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("状态面板渲染异常: " + e.getMessage(), e);
            } finally {
                deleteQuietly(htmlMeasure);
                deleteQuietly(htmlRender);
                deleteQuietly(pngFile);
                deleteTree(profDir);
            }
        }
    }

    /** 模板填充：逐个替换 {{KEY}} 占位符；data 缺失的占位符保留原文。
     *  头像由 render() 预处理成 AVATAR_TAG 注入 data，这里只做普通占位符替换。 */
    private String fillTemplate(Map<String, String> data, boolean renderPass) {
        String html = template();
        // 背景图：直接以 base64 data URI 内嵌，彻底消除 file:// 相对路径依赖
        html = html.replace("{{BG_IMAGE}}", "data:image/png;base64," + bgBase64());
        for (Map.Entry<String, String> e : data.entrySet()) {
            if (e.getValue() != null) {
                html = html.replace("{{" + e.getKey() + "}}", e.getValue());
            }
        }
        if (renderPass) {
            // 渲染通关卡：注入覆盖样式，把卡片钉到左上角、去掉 body 居中
            int idx = html.toLowerCase().lastIndexOf("</head>");
            if (idx >= 0) {
                html = html.substring(0, idx) + RENDER_OVERRIDE_STYLE + html.substring(idx);
            } else {
                html = RENDER_OVERRIDE_STYLE + html;
            }
        } else {
            // 量尺寸阶段：注入测量脚本（写入 .dashboard 宽高）
            int idx = html.toLowerCase().lastIndexOf("</body>");
            if (idx >= 0) {
                html = html.substring(0, idx) + MEASURE_SCRIPT + html.substring(idx);
            } else {
                html = html + MEASURE_SCRIPT;
            }
        }
        return html;
    }

    /** 第一段：量出 .dashboard 卡片在自然布局下的宽高（大窗口，避免换行） */
    private int[] measureSize(Path htmlFile, Path profDir) throws Exception {
        List<String> cmd = commandPrefix();
        cmd.add("--headless");
        cmd.add("--no-sandbox");
        cmd.add("--disable-gpu");
        cmd.add("--disable-dev-shm-usage");
        cmd.add("--user-data-dir=" + profDir.toAbsolutePath());
        cmd.add("--hide-scrollbars");
        cmd.add("--force-device-scale-factor=1");
        cmd.add("--dump-dom");
        cmd.add("--window-size=" + MEASURE_WIDTH + "," + MEASURE_HEIGHT);
        cmd.add("file://" + htmlFile.toAbsolutePath());
        String out = runCapture(cmd);
        Matcher m = DATA_RECT.matcher(out);
        if (m.find()) {
            try {
                return new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))};
            } catch (NumberFormatException ignore) {
                return null;
            }
        }
        return null;
    }

    /** 一次性截图：窗口尺寸 = 卡片真实尺寸 + 2*PAD，配合 RENDER_OVERRIDE_STYLE 只截卡片 */
    private boolean screenshot(Path htmlFile, Path pngFile, Path profDir, int winW, int winH) throws Exception {
        List<String> cmd = commandPrefix();
        cmd.add("--headless");
        cmd.add("--no-sandbox");
        cmd.add("--disable-gpu");
        cmd.add("--disable-dev-shm-usage");
        cmd.add("--user-data-dir=" + profDir.toAbsolutePath());
        cmd.add("--hide-scrollbars");
        cmd.add("--force-device-scale-factor=1");
        cmd.add("--screenshot=" + pngFile.toAbsolutePath());
        cmd.add("--window-size=" + winW + "," + winH);
        cmd.add("file://" + htmlFile.toAbsolutePath());
        String out = runCapture(cmd);
        boolean exists = Files.exists(pngFile) && Files.size(pngFile) > 0;
        if (!exists) {
            log.warn("[Status] chromium 截图无输出: {}", tail(out, 300));
        }
        return exists;
    }

    private String template() {
        String t = templateCache;
        if (t == null) {
            try (InputStream is = getClass().getResourceAsStream(TEMPLATE_RESOURCE)) {
                if (is == null) {
                    throw new IllegalStateException("找不到模板资源 " + TEMPLATE_RESOURCE);
                }
                t = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                templateCache = t;
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("读取状态模板失败: " + e.getMessage(), e);
            }
        }
        return t;
    }

    /** 读取 classpath 背景图为 base64（只编码一次，缓存复用） */
    private String bgBase64() {
        String b = bgBase64Cache;
        if (b == null) {
            synchronized (lock) {
                b = bgBase64Cache;
                if (b == null) {
                    // 必须与 template() 用同一加载器：getClass().getResourceAsStream，
                    // 不能用 ClassPathResource（默认 AppClassLoader 看不到 fat jar 内 BOOT-INF/classes）。
                    try (InputStream is = getClass().getResourceAsStream(BG_RESOURCE)) {
                        if (is == null) {
                            throw new IllegalStateException("找不到背景图资源 " + BG_RESOURCE);
                        }
                        b = Base64.getEncoder().encodeToString(is.readAllBytes());
                        bgBase64Cache = b;
                    } catch (IllegalStateException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new IllegalStateException("读取状态背景图失败: " + e.getMessage(), e);
                    }
                }
            }
        }
        return b;
    }

    /** 组装 chromium 命令前缀：proot 包装（Android/Termux）或裸 chromium（普通 Linux） */
    private List<String> commandPrefix() {
        List<String> cmd = new ArrayList<>();
        String proot = config.getRenderProotBin();
        if (proot != null && !proot.isBlank() && Files.isExecutable(Path.of(proot))) {
            cmd.add(proot);
            cmd.add("login");
            cmd.add(config.getRenderContainer());
            cmd.add("--");
        }
        cmd.add("chromium");
        return cmd;
    }

    /** 执行命令并回收 stdout（过滤掉容器里 dbus/udev 的无害噪音） */
    private String runCapture(List<String> cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.contains("dbus") && !line.contains("udev") && !line.contains("object_proxy")) {
                    sb.append(line).append('\n');
                }
            }
        }
        boolean done = p.waitFor(PROC_TIMEOUT_SEC, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            throw new IllegalStateException("Chromium 渲染超时");
        }
        return sb.toString();
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (Exception ignore) {
        }
    }

    private static void deleteTree(Path dir) {
        try {
            if (!Files.exists(dir)) return;
            Files.walk(dir)
                    .sorted((a, b) -> b.getNameCount() - a.getNameCount())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ignore) {
                        }
                    });
        } catch (Exception ignore) {
        }
    }

    private static String tail(String s, int n) {
        return s.length() <= n ? s : s.substring(s.length() - n);
    }
}
