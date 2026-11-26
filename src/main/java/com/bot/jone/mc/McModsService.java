package com.bot.jone.mc;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * /mc mods 列表与分页：解析 McShellExecutor#listMods 的输出，供命令与同步接口共用。
 * 解析为纯函数，便于单测。
 */
@Service
@Slf4j
public class McModsService {

    private final McShellExecutor shell;
    private final McConfig cfg;

    public McModsService(McShellExecutor shell, McConfig cfg) {
        this.shell = shell;
        this.cfg = cfg;
    }

    @Data
    public static class ModFile {
        private final String name;
        private final long size;

        public ModFile(String name, long size) {
            this.name = name;
            this.size = size;
        }
    }

    /** 读取服务器 mods 全量列表（按文件名排序） */
    public List<ModFile> list() throws Exception {
        return parse(shell.listMods());
    }

    /** 纯函数：把 "name\tsize\n..." 解析为列表；坏行跳过 */
    public static List<ModFile> parse(String raw) {
        List<ModFile> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String line : raw.split("\\r?\\n")) {
            String s = line.trim();
            if (s.isEmpty()) {
                continue;
            }
            String[] parts = s.split("\\t", 2);
            if (parts.length != 2 || !McShellExecutor.isSafeModName(parts[0].trim())) {
                continue;
            }
            long size = 0;
            try {
                size = Long.parseLong(parts[1].trim());
            } catch (NumberFormatException ignored) {
            }
            out.add(new ModFile(parts[0].trim(), size));
        }
        out.sort(Comparator.comparing(ModFile::getName, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    /** 构造分页文本：mods list / 序号.模组名 / 共N个 第P页 P/T页 */
    public String renderPage(List<ModFile> all, int pageNo) {
        int size = Math.max(1, cfg.getModsPageSize());
        int total = all.size();
        int totalPages = Math.max(1, (total + size - 1) / size);
        int page = pageNo;
        if (page < 1) {
            page = 1;
        }
        if (page > totalPages) {
            page = totalPages;
        }

        StringBuilder sb = new StringBuilder("mods list\n");
        if (total == 0) {
            sb.append("（服务器 mods 目录为空）\n");
        } else {
            int from = (page - 1) * size;
            int to = Math.min(from + size, total);
            for (int i = from; i < to; i++) {
                String name = all.get(i).getName();
                if (name.toLowerCase().endsWith(".jar")) {
                    name = name.substring(0, name.length() - 4);
                }
                sb.append(i + 1).append('.').append(name).append('\n');
            }
        }
        sb.append("共").append(total).append("个 第").append(page)
          .append("页 ").append(page).append('/').append(totalPages).append("页");
        return sb.toString();
    }

    /** 解析 /mc mods 参数：支持 "-n 2" / "-n2" / "2" / "-d"，pageNo<=0 表示第1页 */
    public static ParsedArgs parseArgs(String arg) {
        ParsedArgs result = new ParsedArgs();
        if (arg == null || arg.isBlank()) {
            return result;
        }
        String[] tokens = arg.trim().split("\\s+");
        for (int i = 0; i < tokens.length; i++) {
            String t = tokens[i].toLowerCase();
            if (t.equals("-d")) {
                result.download = true;
            } else if (t.equals("-n") && i + 1 < tokens.length) {
                result.pageNo = positiveInt(tokens[++i], result.pageNo);
            } else if (t.startsWith("-n") && t.length() > 2) {
                result.pageNo = positiveInt(t.substring(2), result.pageNo);
            } else if (t.matches("\\d+")) {
                result.pageNo = positiveInt(t, result.pageNo);
            }
        }
        return result;
    }

    private static int positiveInt(String s, int dflt) {
        try {
            int v = Integer.parseInt(s);
            return v > 0 ? v : dflt;
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    @Data
    public static class ParsedArgs {
        private int pageNo = 1;
        private boolean download = false;
    }
}
