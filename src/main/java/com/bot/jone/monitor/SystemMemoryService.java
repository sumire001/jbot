package com.bot.jone.monitor;

import com.sun.management.OperatingSystemMXBean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 系统内存采集：物理内存总量 + 本应用占用（RSS）。
 * 优先读取 OS 真实数据（/proc 或 OperatingSystemMXBean），只有全部失败时才回退到 JVM 上限。
 */
@Service
@Slf4j
public class SystemMemoryService {

    private static final long KB = 1024L;
    private static final long MB = 1024L * 1024L;

    /** 可选：手动指定物理内存总量（MB），0 表示自动检测 */
    @Value("${bot.memory.total-mb:0}")
    private long configuredTotalMb;

    /** 返回 {physicalTotalMB, appUsedMB, percent, source} */
    public Map<String, Object> memory() {
        long rssKb = readSelfRssKb();
        boolean hasRss = rssKb > 0;
        long appMb = hasRss ? rssKb / KB : jvmFootprintMb();

        long totalMb = 0;
        String source = "";

        // 1) 配置覆盖：自动检测在特殊环境下不准时可用它兜底
        if (configuredTotalMb > 0) {
            totalMb = configuredTotalMb;
            source = "config";
        }

        // 2) Linux /proc/meminfo（Termux、常见服务器）
        if (totalMb <= 0) {
            long kb = readProcMemTotalKb();
            if (kb > 0) {
                totalMb = kb / KB;
                source = "proc";
            }
        }

        // 3) JDK 跨平台物理内存接口（Windows 本地开发走这里）
        if (totalMb <= 0) {
            long bytes = readMxBeanTotalPhysical();
            if (bytes > 0) {
                totalMb = bytes / MB;
                source = "os-bean";
            }
        }

        // 4) 最后兜底：JVM 堆上限（只在没有任何 OS 数据时使用）
        if (totalMb <= 0) {
            totalMb = Runtime.getRuntime().maxMemory() / MB;
            source = "jvm";
        }

        // 物理内存不可能小于本进程占用，出现异常值则丢弃重新检测
        if (totalMb > 0 && appMb > totalMb && !"config".equals(source)) {
            totalMb = readMxBeanTotalPhysical() / MB;
            source = totalMb > 0 ? "os-bean" : "jvm";
        }
        if (totalMb <= 0) {
            totalMb = appMb;
            source = "jvm";
        }

        double percent = Math.min(100.0, appMb * 100.0 / totalMb);

        Map<String, Object> map = new HashMap<>();
        map.put("physicalTotalMB", totalMb);
        map.put("appUsedMB", appMb);
        map.put("percent", Math.round(percent * 10) / 10.0);
        map.put("source", hasRss ? source : source + "+jvm-rss");
        return map;
    }

    /** /proc/meminfo MemTotal（KB），失败返回 0 */
    private long readProcMemTotalKb() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/meminfo"), StandardCharsets.UTF_8)) {
                if (line.startsWith("MemTotal:")) {
                    String[] parts = line.trim().split("\\s+");
                    return Long.parseLong(parts[1]);
                }
            }
        } catch (Exception e) {
            log.debug("读取 /proc/meminfo 失败: {}", e.toString());
        }
        return 0;
    }

    /** /proc/self/status VmRSS（KB），失败返回 0 */
    private long readSelfRssKb() {
        try {
            List<String> lines = Files.readAllLines(Path.of("/proc/self/status"), StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line.startsWith("VmRSS:")) {
                    String[] parts = line.trim().split("\\s+");
                    return Long.parseLong(parts[1]);
                }
            }
        } catch (Exception e) {
            log.debug("读取 /proc/self/status 失败: {}", e.toString());
        }
        return 0;
    }

    /** JDK 提供的物理内存总量（字节），不支持时返回 0 */
    private long readMxBeanTotalPhysical() {
        try {
            java.lang.management.OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
            if (bean instanceof OperatingSystemMXBean osBean) {
                return osBean.getTotalPhysicalMemorySize();
            }
        } catch (Exception e) {
            log.debug("OperatingSystemMXBean 读取物理内存失败: {}", e.toString());
        }
        return 0;
    }

    /** JVM 兜底占用：已用堆内存 */
    private long jvmFootprintMb() {
        Runtime rt = Runtime.getRuntime();
        return (rt.totalMemory() - rt.freeMemory()) / MB;
    }
}
