package com.bot.jone.mc;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 采集并解析 /mc info 的静态信息。
 * <p>
 * 设计要点：
 *  - 静态信息（版本 / mods / JDK / 存档大小）几乎不变，按 infoCacheSeconds 做内存缓存，
 *    避免每次 /mc info 都进 proot 容器跑一遍 shell（单次 2~3s）。
 *  - 解析与采集分离：parse() 为纯函数，便于单测；collect() 失败时不清空已有缓存。
 */
@Component
@Slf4j
public class McInfoCollector {

    private final McShellExecutor shell;
    private final McConfig cfg;

    private final AtomicReference<McInfo> cache = new AtomicReference<>();
    private volatile long cachedAt;

    public McInfoCollector(McShellExecutor shell, McConfig cfg) {
        this.shell = shell;
        this.cfg = cfg;
    }

    /** 读取（命中缓存则返回缓存，否则采集并缓存） */
    public McInfo collect() {
        long now = System.currentTimeMillis();
        McInfo c = cache.get();
        if (c != null && now - cachedAt < (long) cfg.getInfoCacheSeconds() * 1000L) {
            return c;
        }
        McInfo info = parse(shell.collectInfo());
        if (info != null) {
            cache.set(info);
            cachedAt = now;
        }
        return info;
    }

    /** 强制重新采集（绕过缓存），采集失败返回 null 且不更新缓存 */
    public McInfo refresh() {
        McInfo info = parse(shell.collectInfo());
        if (info != null) {
            cache.set(info);
            cachedAt = System.currentTimeMillis();
        }
        return info;
    }

    // ---------------------------------------------------------------- 解析

    /**
     * 把 collectInfo() 的分段原始输出解析为 McInfo。纯函数，便于单测。
     * 任一分段缺失都不会整体失败，对应字段保持默认值 "-"。
     */
    public McInfo parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        McInfo info = new McInfo();

        String ver = McShellExecutor.section(raw, "===VERSION===", "===LOADER===");
        String loader = McShellExecutor.section(raw, "===LOADER===", "===MCVER===");
        String mcver = McShellExecutor.section(raw, "===MCVER===", "===MODS===");
        String mods = McShellExecutor.section(raw, "===MODS===", "===JDK===");
        String jdk = McShellExecutor.section(raw, "===JDK===", "===UPTIME===");
        String uptime = McShellExecutor.section(raw, "===UPTIME===", "===DISK===");
        String disk = McShellExecutor.section(raw, "===DISK===", "===WORLD===");
        String world = McShellExecutor.section(raw, "===WORLD===", "===BACKUP===");
        String backup = McShellExecutor.section(raw, "===BACKUP===", "===BACKUPCOUNT===");
        String backupCount = McShellExecutor.section(raw, "===BACKUPCOUNT===", null);

        parseVersion(info, ver, loader, mcver);
        parseMods(info, mods);
        info.setJdkActual(jdkMajor(jdk));
        info.setJdkRequired(requiredJdk(info.getMcVersion()));
        info.setUptime(blankToDash(firstLine(uptime)));
        info.setDisk(blankToDash(disk));
        info.setWorldSize(blankToDash(world));
        info.setLastBackup(backup == null || backup.isBlank() ? "-" : backup.trim());
        info.setBackupCount(toInt(backupCount, 0));
        return info;
    }

    private void parseVersion(McInfo info, String ver, String loader, String mcver) {
        if (ver != null && !ver.isBlank()) {
            String v = ver.trim();
            String[] parts = v.split("-");
            String head = parts[0].toLowerCase();
            if (head.startsWith("forge")) {
                info.setLoaderType("Forge");
                if (parts.length >= 3) {            // forge-1.20.1-47.2.0
                    info.setMcVersion(parts[1]);
                    info.setLoaderVersion(parts[2]);
                } else if (parts.length == 2) {
                    info.setLoaderVersion(parts[1]);
                }
            } else if (head.startsWith("neoforge")) {
                info.setLoaderType("NeoForge");
                // neoforge-20.4.80-beta 或 neoforge-1.20.1-47.1.0：整体为 neoforge 版本，MC 取自 MCVER
                info.setLoaderVersion(v.substring(v.indexOf('-') + 1));
            } else if (head.startsWith("fabric")) {
                info.setLoaderType("Fabric");
                String lv = v.substring(v.indexOf('-') + 1);
                if (lv.startsWith("loader-")) {     // fabric-loader-0.15.11
                    lv = lv.substring("loader-".length());
                }
                info.setLoaderVersion(lv);
            }
        }
        if ("Unknown".equals(info.getLoaderType()) && loader != null && !loader.isBlank()) {
            String l = loader.trim().toUpperCase();
            info.setLoaderType(l.charAt(0) + l.substring(1).toLowerCase());
        }
        if ("-".equals(info.getMcVersion()) && mcver != null && !mcver.isBlank()) {
            String m = firstVersion(mcver);
            if (m != null) {
                info.setMcVersion(m);
            }
        }
    }

    private void parseMods(McInfo info, String mods) {
        if (mods == null || mods.isBlank()) {
            return;
        }
        String[] lines = mods.split("\\r?\\n");
        int idx = 0;
        // 第一行是数量（可能带空白）
        if (lines.length > 0) {
            info.setModCount(toInt(lines[0], 0));
            idx = 1;
        }
        List<String> sample = new ArrayList<>();
        for (; idx < lines.length; idx++) {
            String s = lines[idx].trim();
            if (!s.isEmpty()) {
                sample.add(s);
            }
        }
        info.setModSample(sample);
    }

    // ---------------------------------------------------------------- 纯工具（可单测）

    /** 由 MC 版本推导所需 JDK。1.16 及更早→Java 8；1.17~1.20.4→Java 17；1.20.5/1.21+→Java 21。MC 版本恒为三段式 x.y.z */
    public static String requiredJdk(String mcVersion) {
        if (mcVersion == null || !mcVersion.matches("\\d+\\.\\d+\\.\\d+")) {
            return "-";
        }
        String[] p = mcVersion.split("\\.");
        int maj = Integer.parseInt(p[0]);
        int min = Integer.parseInt(p[1]);
        if (maj == 1) {
            if (min <= 16) {
                return "Java 8";
            }
            if (min <= 20) {
                if (min == 20 && p.length >= 3 && Integer.parseInt(p[2]) >= 5) {
                    return "Java 21";
                }
                return "Java 17";
            }
            return "Java 21";
        }
        return "Java 21";
    }

    /** 从 `java -version` 首行提取 JDK 大版本，如 "Java 17" */
    public static String jdkMajor(String line) {
        if (line == null || line.isBlank()) {
            return "-";
        }
        Matcher m = Pattern.compile("version \"(\\d+)(\\.(\\d+))?").matcher(line);
        if (m.find()) {
            String g1 = m.group(1);
            if ("1".equals(g1)) {                 // 1.8.0_412 风格
                return "Java " + (m.group(3) != null ? m.group(3) : "8");
            }
            return "Java " + g1;
        }
        return "-";
    }

    private static String firstVersion(String s) {
        Matcher m = Pattern.compile("\\d+\\.\\d+(\\.\\d+)?").matcher(s);
        return m.find() ? m.group() : null;
    }

    private static String blankToDash(String s) {
        return (s == null || s.isBlank()) ? "-" : s.trim();
    }

    /** 取第一行（去内部换行，防止 uptime 段多行导致重复） */
    private static String firstLine(String s) {
        if (s == null) {
            return null;
        }
        int n = s.indexOf('\n');
        return n >= 0 ? s.substring(0, n) : s;
    }

    private static int toInt(String s, int dflt) {
        if (s == null) {
            return dflt;
        }
        String digits = s.replaceAll("\\D+", "");
        return digits.isEmpty() ? dflt : Integer.parseInt(digits);
    }
}
