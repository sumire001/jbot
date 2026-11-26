package com.bot.jone.mc;

import java.util.regex.Pattern;

/**
 * 把 RCON / 日志输出转成适合 QQ 群阅读的短文本。
 * 绝不做原始日志 dump：去色码、去时间戳前缀、折叠空行、限长。
 */
public final class McText {

    /**
     * Minecraft 格式化码 §0-§9 / §a-§f / §k-§o / §r / §x（含大写形式）。
     * 全部枚举字符而非用 range：曾因 "k-O"（小写 k > 大写 O）导致 PatternSyntaxException，
     * 使本类静态初始化失败并抛 ExceptionInInitializerError，且被线程池静默吞掉。
     */
    private static final Pattern SECTION = Pattern.compile("§[0-9A-Fa-fKkLlMmNnOoRrXx]");
    /** 日志行首时间戳，如 [03:16:36] [Server thread/INFO] [minecraft/...]: */
    private static final Pattern LOG_PREFIX = Pattern.compile(
            "^\\[\\d{2}:\\d{2}:\\d{2}]\\s*(\\[[^]]*]\\s*)*");

    private McText() {
    }

    /** 去色码 + 去日志前缀 + 折叠空白，保留换行 */
    public static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        String s = SECTION.matcher(raw).replaceAll("");
        StringBuilder sb = new StringBuilder();
        for (String line : s.split("\\r?\\n")) {
            String t = LOG_PREFIX.matcher(line).replaceFirst("").trim();
            if (t.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(t);
        }
        return sb.toString().trim();
    }

    /** 单行化（用于把服务端回包压成一句提示） */
    public static String oneLine(String raw) {
        String s = clean(raw).replace('\n', ' ').replaceAll("\\s{2,}", " ").trim();
        return s;
    }

    /** 按字符截断，超出加省略号 */
    public static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        if (max <= 0 || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "…";
    }

    /** 异常摘要：只取异常类型 + 首行信息，不抛堆栈 */
    public static String brief(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String msg = t.getMessage();
        String name = t.getClass().getSimpleName();
        if (msg == null || msg.isBlank()) {
            return name;
        }
        return name + ": " + clip(oneLine(msg), 120);
    }

    /** 回包是否表示命令失败（用于 say / kick 结果判定） */
    public static boolean looksLikeFailure(String raw) {
        if (raw == null) {
            return false;
        }
        String s = oneLine(raw).toLowerCase();
        return s.contains("unknown or incomplete command")
                || s.contains("unknown command")
                || s.contains("no player was found")
                || s.contains("incorrect argument")
                || s.contains("command exception")
                || s.contains("usage:");
    }
}
