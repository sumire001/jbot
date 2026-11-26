package com.bot.jone.logs;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 日志文件读取：尾部的历史行 + 按字节偏移读取增量。
 * 日志路径优先级：系统属性 bot.log.file > 环境变量 LOG_FILE > 工作目录 log。
 */
@Service
@Slf4j
public class LogTailService {

    private static final int MAX_LINES = 1000;          // 最多保留历史行
    private static final long MAX_BYTES = 4L * 1024 * 1024; // 尾部扫描上限 4MB

    /** 当前日志文件 */
    public Path logPath() {
        String custom = System.getProperty("bot.log.file");
        if (custom == null || custom.isBlank()) custom = System.getenv("LOG_FILE");
        Path p = (custom == null || custom.isBlank())
                ? Paths.get(System.getProperty("user.dir"), "log")
                : Paths.get(custom);
        if (!p.isAbsolute()) p = Paths.get(System.getProperty("user.dir")).resolve(p);
        return p;
    }

    /**
     * 读取尾部历史。
     * 返回 {lines:[...], offset:下次续读的字节位置, file:文件名, exists:bool}
     */
    public Map<String, Object> tail() {
        Path path = logPath();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("file", path.getFileName() == null ? path.toString() : path.getFileName().toString());
        if (!Files.exists(path)) {
            result.put("exists", false);
            result.put("lines", List.of("（日志文件尚未生成：'log'）"));
            result.put("offset", 0L);
            return result;
        }
        try {
            long size = Files.size(path);
            long start = Math.max(0, size - MAX_BYTES);
            byte[] bytes = start == 0 ? Files.readAllBytes(path) : readRange(path, start, size - start);
            String text = new String(bytes, StandardCharsets.UTF_8);
            String[] all = text.split("\\R", -1);
            // 尾部截断可能让第一行不完整，丢弃
            List<String> lines = new ArrayList<>();
            int from = Math.max(0, all.length - MAX_LINES);
            for (int i = from; i < all.length; i++) {
                String line = all[i];
                if (line.isEmpty() && i == all.length - 1) continue; // 文件末尾换行产生的空串
                lines.add(line);
            }
            result.put("exists", true);
            result.put("lines", lines);
            result.put("offset", size);
        } catch (IOException e) {
            log.warn("[日志] 读取失败 {}", e.getMessage());
            result.put("exists", false);
            result.put("lines", List.of("（读取日志失败：" + e.getMessage() + "）"));
            result.put("offset", 0L);
        }
        return result;
    }

    /**
     * 从 offset 起读取新增的完整行。
     * 返回 {lines:[...], offset:新的续读位置}；只推进到最后一个换行符，避免半行。
     */
    public Map<String, Object> since(long offset) {
        Path path = logPath();
        Map<String, Object> result = new LinkedHashMap<>();
        List<String> lines = new ArrayList<>();
        long newOffset = Math.max(0, offset);
        try {
            if (!Files.exists(path)) {
                result.put("lines", lines);
                result.put("offset", newOffset);
                return result;
            }
            long size = Files.size(path);
            if (size < newOffset) newOffset = 0; // 日志被轮转/清空，从头读
            if (size > newOffset) {
                byte[] bytes = readRange(path, newOffset, size - newOffset);
                String text = new String(bytes, StandardCharsets.UTF_8);
                int lastNewline = text.lastIndexOf('\n');
                if (lastNewline >= 0) {
                    String complete = text.substring(0, lastNewline);
                    Collections.addAll(lines, complete.split("\\R", -1));
                    newOffset += (text.substring(0, lastNewline + 1)).getBytes(StandardCharsets.UTF_8).length;
                }
            }
        } catch (IOException e) {
            log.debug("[日志] 增量读取失败 {}", e.getMessage());
        }
        result.put("lines", lines);
        result.put("offset", newOffset);
        return result;
    }

    private byte[] readRange(Path path, long pos, long len) throws IOException {
        try (var in = Files.newInputStream(path)) {
            long skipped = 0;
            while (skipped < pos) {
                long n = in.skip(pos - skipped);
                if (n <= 0) break;
                skipped += n;
            }
            byte[] buf = new byte[(int) Math.min(len, MAX_BYTES)];
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n < 0) break;
                read += n;
            }
            if (read == buf.length) return buf;
            byte[] exact = new byte[read];
            System.arraycopy(buf, 0, exact, 0, read);
            return exact;
        }
    }
}
