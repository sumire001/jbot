package com.bot.jone.status;

import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 状态面板数据采集：实时读取部署 J-One 的本机（Termux/Linux）系统指标。
 *
 * 数据源（全部走操作系统接口，失败降级为 "unknown"/"N/A"，绝不返回假数据）：
 *   - /proc/cpuinfo            CPU 型号 / 内核数（型号缺失时按 ARM implementer+part 解码）
 *   - /sys/.../cpuinfo_max_freq CPU 最大主频
 *   - /proc/stat               系统整体 CPU 使用率（双采样；Termux proot 下常被禁，此时降级）
 *   - /proc/self/stat          bot 进程(J-One/JVM) CPU 占用：utime+stime 双采样（OS 接口，最稳）
 *   - /proc/meminfo            内存总量 / 可用量
 *   - /proc/sys/kernel/osrelease 内核版本
 *
 * 说明：Termux(Android) 的 proot 沙箱会禁掉 /proc/stat、/proc/uptime、/proc/loadavg，
 * 且其他进程的 /proc/<pid>/stat 不可见，因此「系统整体 CPU 使用率」在该环境拿不到，
 * 会显示 N/A；但「bot 进程 CPU」用的是本进程的 /proc/self/stat，始终可用。
 */
@Component
public class SystemStatusCollector {

    /** 采集间隔(ms)：/proc/stat 与 /proc/self/stat 双采样窗口 */
    private static final long SAMPLE_INTERVAL_MS = 250;

    /** Linux/Android 的 USER_HZ（clock ticks per second），绝大多数情况为 100 */
    private static final double CLK_TCK = 100.0;

    /** 兜底值：任何采集失败都用它 */
    private static final String UNKNOWN = "unknown";

    /**
     * 采集一次快照，key 与模板占位符一致：
     * CPU_MODEL / CPU_FREQ / CPU_CORES / JVM_CPU(=bot 进程) / CPU_USAGE(系统) / MEM_* / SYSTEM_VERSION
     */
    public Map<String, String> collect() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("CPU_MODEL", cpuModel());
        m.put("CPU_FREQ", cpuFreq());
        m.put("CPU_CORES", cpuCores());
        m.put("CPU_USAGE", cpuUsage());          // 系统整体（环境受限时 N/A）
        m.put("JVM_CPU", botCpu());              // bot 进程（J-One/JVM）占用，OS 接口

        long[] mem = meminfoKb();   // [0]=total, [1]=available
        if (mem[0] > 0) {
            long used = Math.max(0, mem[0] - mem[1]);
            double pct = used * 100.0 / mem[0];
            m.put("MEM_TOTAL", String.format("%.2f MB", mem[0] / 1024.0));
            m.put("MEM_USED", String.format("%.2f MB", used / 1024.0));
            m.put("MEM_PCT", String.format("%.0f%%", pct));
            m.put("MEM_RING", String.format(
                    "conic-gradient(#c2703d 0%% %.1f%%, rgba(0,0,0,0.08) %.1f%% 100%%)", pct, pct));
        } else {
            m.put("MEM_TOTAL", UNKNOWN);
            m.put("MEM_USED", UNKNOWN);
            m.put("MEM_PCT", UNKNOWN);
            m.put("MEM_RING", "conic-gradient(#c2703d 0% 0%, rgba(0,0,0,0.08) 0% 100%)");
        }

        m.put("SYSTEM_VERSION", systemVersion());
        return m;
    }

    /** CPU 型号：优先读 model name/hardware 等；缺失时按 ARM implementer+part 解码；再缺失用架构名 */
    private String cpuModel() {
        String model = null;
        try {
            for (String line : Files.readAllLines(Path.of("/proc/cpuinfo"))) {
                String l = line.toLowerCase();
                if (l.startsWith("model name") || l.startsWith("hardware")
                        || l.startsWith("cpu model") || l.startsWith("chipname")
                        || l.startsWith("processor")) {
                    int i = line.indexOf(':');
                    if (i >= 0) {
                        String v = line.substring(i + 1).trim();
                        if (!v.isEmpty()) { model = v; break; }
                    }
                }
            }
        } catch (Exception ignore) {
        }
        if (model != null && !"aarch64".equals(model) && !model.toLowerCase().startsWith("aarch64")) {
            return model;
        }
        // ARM 解码：implementer + part
        try {
            String impl = null, part = null;
            for (String line : Files.readAllLines(Path.of("/proc/cpuinfo"))) {
                String t = line.trim().toLowerCase();
                if (t.startsWith("cpu implementer")) impl = afterColon(line);
                else if (t.startsWith("cpu part")) part = afterColon(line);
            }
            String decoded = decodeArm(impl, part);
            if (decoded != null) return decoded;
        } catch (Exception ignore) {
        }
        String arch = System.getProperty("os.arch");
        return (arch != null && !arch.isEmpty()) ? arch : UNKNOWN;
    }

    /** CPU 主频：cpuinfo_max_freq（kHz）→ GHz；缺文件再试 cpuinfo_cur_freq */
    private String cpuFreq() {
        for (String f : new String[]{"cpuinfo_max_freq", "cpuinfo_cur_freq"}) {
            try {
                String s = Files.readString(
                        Path.of("/sys/devices/system/cpu/cpu0/cpufreq/" + f)).trim();
                long khz = Long.parseLong(s);
                if (khz > 0) {
                    return String.format("%.2fGHz", khz / 1_000_000.0);
                }
            } catch (Exception ignore) {
            }
        }
        return UNKNOWN;
    }

    /** 内核数：/proc/cpuinfo 的 processor 行数，失败退 Runtime.availableProcessors() */
    private String cpuCores() {
        try {
            int n = 0;
            for (String line : Files.readAllLines(Path.of("/proc/cpuinfo"))) {
                if (line.toLowerCase().startsWith("processor")) n++;
            }
            if (n > 0) return String.valueOf(n);
        } catch (Exception ignore) {
        }
        return String.valueOf(Runtime.getRuntime().availableProcessors());
    }

    /**
     * 系统整体 CPU 使用率：Termux proot 下 /proc/stat 被禁，故多级降级。
     * 1) /proc/stat 双采样；2) JVM getSystemCpuLoad；3) 系统负载均值；4) N/A。
     */
    private String cpuUsage() {
        // 1) /proc/stat（普通 Linux / 开发机；Termux 下常 Permission denied）
        try {
            long[] a = procStatCpuTimes();
            if (a != null) {
                Thread.sleep(SAMPLE_INTERVAL_MS);
                long[] b = procStatCpuTimes();
                if (b != null) {
                    long dTotal = (b[0] + b[1]) - (a[0] + a[1]);
                    long dIdle = b[1] - a[1];
                    if (dTotal > 0) {
                        return String.format("%.2f%%", (dTotal - dIdle) * 100.0 / dTotal);
                    }
                }
            }
        } catch (Exception ignore) {
        }
        // 2) JVM 接口（Termux 上多返回 -1，作兜底）
        try {
            com.sun.management.OperatingSystemMXBean os =
                    ManagementFactory.getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class);
            double s = os.getSystemCpuLoad();
            if (s >= 0) return String.format("%.2f%%", s * 100);
        } catch (Exception ignore) {
        }
        // 3) 系统负载均值（部分环境可读）
        try {
            double l = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
            if (l >= 0) return String.format("负载 %.2f", l);
        } catch (Exception ignore) {
        }
        return "N/A";
    }

    /**
     * bot 进程（J-One / JVM）CPU 占用：直接读 /proc/self/stat 的 utime+stime 双采样，
     * 纯操作系统接口，不依赖 JVM 的 getProcessCpuLoad（Termux 上后者返回 -1）。
     * 返回占「整机 CPU 总能力」的百分比（多核可超过 100%，与 top 语义一致），读取失败降级 unknown。
     */
    private String botCpu() {
        try {
            long[] a = procSelfCpuTimes();
            if (a == null) return UNKNOWN;
            Thread.sleep(SAMPLE_INTERVAL_MS);
            long[] b = procSelfCpuTimes();
            if (b == null) return UNKNOWN;
            long dTicks = (b[0] + b[1]) - (a[0] + a[1]);   // utime+stime 增量
            if (dTicks < 0) return UNKNOWN;
            double elapsedSec = SAMPLE_INTERVAL_MS / 1000.0;
            double pct = dTicks * 100.0 / (CLK_TCK * elapsedSec);
            if (pct < 0) return UNKNOWN;
            return String.format("%.2f%%", pct);
        } catch (Exception e) {
            return UNKNOWN;
        }
    }

    /** 读 /proc/stat 首行：返回 {busy, idle(含 iowait)}，单位 jiffies */
    private long[] procStatCpuTimes() {
        try {
            String line = Files.readAllLines(Path.of("/proc/stat")).get(0);
            if (!line.startsWith("cpu ")) return null;
            String[] parts = line.trim().split("\\s+");
            // parts: cpu user nice system idle iowait irq softirq steal ...
            long user = Long.parseLong(parts[1]);
            long nice = Long.parseLong(parts[2]);
            long system = Long.parseLong(parts[3]);
            long idle = Long.parseLong(parts[4]);
            long iowait = parts.length > 5 ? Long.parseLong(parts[5]) : 0;
            long busy = user + nice + system;
            return new long[]{busy, idle + iowait};
        } catch (Exception e) {
            return null;
        }
    }

    /** 读 /proc/self/stat：返回 {utime, stime}（字段 14/15，1-indexed，跳过 (comm)） */
    private long[] procSelfCpuTimes() {
        try {
            String line = Files.readString(Path.of("/proc/self/stat"));
            int close = line.lastIndexOf(')');
            if (close < 0) return null;
            String[] t = line.substring(close + 1).trim().split("\\s+");
            // ')' 之后：state(3) ppid(4) pgrp(5) session(6) tty(7) tpgid(8) flags(9)
            //          minflt(10) cminflt(11) majflt(12) cmajflt(13) utime(14) stime(15)
            if (t.length <= 12) return null;
            return new long[]{Long.parseLong(t[11]), Long.parseLong(t[12])};
        } catch (Exception e) {
            return null;
        }
    }

    /** /proc/meminfo：返回 {MemTotal, MemAvailable}（KB）；失败返回 {0, 0} */
    private long[] meminfoKb() {
        long total = 0, avail = 0;
        try {
            for (String line : Files.readAllLines(Path.of("/proc/meminfo"))) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 2) continue;
                switch (parts[0]) {
                    case "MemTotal:" -> total = Long.parseLong(parts[1]);
                    case "MemAvailable:" -> avail = Long.parseLong(parts[1]);
                    default -> { }
                }
                if (total > 0 && avail > 0) break;
            }
        } catch (Exception ignore) {
        }
        return new long[]{total, avail};
    }

    /** 系统版本：os.name + os.arch + 内核版本（/proc/sys/kernel/osrelease） */
    private String systemVersion() {
        String kernel = "";
        try {
            kernel = Files.readString(Path.of("/proc/sys/kernel/osrelease"),
                    StandardCharsets.UTF_8).trim();
        } catch (Exception ignore) {
        }
        String base = System.getProperty("os.name", UNKNOWN) + " "
                + System.getProperty("os.arch", "");
        return kernel.isEmpty() ? base : base + " " + kernel;
    }

    // ========== ARM 型号解码辅助 ==========

    private static String afterColon(String line) {
        int i = line.indexOf(':');
        return i < 0 ? null : line.substring(i + 1).trim();
    }

    private static final Map<String, String> ARM_IMPL = Map.of(
            "0x41", "ARM", "0x51", "Qualcomm", "0x48", "HiSilicon",
            "0x4e", "Nvidia", "0x61", "Apple", "0xc0", "Ampere");
    private static final Map<String, String> ARM_PART = Map.of(
            "0xd03", "Cortex-A53", "0xd05", "Cortex-A55", "0xd0b", "Cortex-A76",
            "0xd41", "Cortex-A78", "0xd47", "Cortex-A710", "0xd4d", "Cortex-A715",
            "0xd46", "Cortex-A510", "0xd80", "Cortex-A720", "0xd00", "Cortex-A520");

    private static String decodeArm(String impl, String part) {
        String implName = (impl != null) ? ARM_IMPL.get(impl) : null;
        String partName = (part != null) ? ARM_PART.get(part) : null;
        if (partName != null) return (implName != null ? implName + " " : "") + partName;
        if (implName != null) return implName + " CPU";
        return null;
    }
}
