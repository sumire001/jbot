package com.bot.jone.mc;

import com.bot.jone.permission.PermissionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * /mc 命令组业务编排。
 *
 * 安全约束：
 *  1. say / kick / restart / backup 无条件只允许管理员 QQ（硬编码，配置只能加严不能放松）。
 *  2. 服务未运行时 restart 直接拒绝并给诊断步骤，绝不盲目拉起。
 *  3. restart 走「广播倒计时 → save-all flush → stop → 等端口释放 → 拉起 → 等 RCON 恢复」，
 *     stop 超时不强制 kill，避免损坏存档。
 *  4. backup 期间 save-off，finally 里必定 save-on；恢复失败会立刻在群里告警。
 *  5. 所有回包经 McText 清洗，不向群里 dump 原始日志。
 */
@Service
@Slf4j
public class McService {

    /** 永远需要管理员的子命令，不受配置/WebUI 权限开关影响 */
    private static final Set<String> ALWAYS_ADMIN = Set.of("say", "kick", "restart", "backup");
    private static final Set<String> VALID_SUBS = Set.of("list", "info", "status", "mods", "say", "kick", "restart", "backup");

    private static final Pattern LIST_PATTERN = Pattern.compile(
            "There are (\\d+) of a max of (\\d+) players online:\\s*(.*)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern PLAYER_NAME = Pattern.compile("^[A-Za-z0-9_\\u4e00-\\u9fa5]{1,32}$");

    private final McConfig cfg;
    private final McRconService rcon;
    private final McShellExecutor shell;
    private final McInfoCollector collector;
    private final McModsService modsService;
    private final PermissionService permissionService;

    /** 备份 / 重启互斥，防群里连点 */
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private volatile long lastRestartAt = 0L;

    public McService(McConfig cfg, McRconService rcon, McShellExecutor shell,
                     McInfoCollector collector, McModsService modsService, PermissionService permissionService) {
        this.cfg = cfg;
        this.rcon = rcon;
        this.shell = shell;
        this.collector = collector;
        this.modsService = modsService;
        this.permissionService = permissionService;
    }

    /** 回群回调（由 CommandHandler 注入 OneBot 发送逻辑） */
    @FunctionalInterface
    public interface Reply {
        void send(String text);
    }

    /** 发文件回调（由 CommandHandler 注入 OneBot 上传逻辑）。返回是否发送成功 */
    @FunctionalInterface
    public interface FileSender {
        boolean send(String filePath, String displayName);
    }

    public void handle(Long userId, Long groupId, String params, Reply rawReply, FileSender fileSender) {
        Reply reply = text -> rawReply.send(McText.clip(text, cfg.getMaxMessageLength()));

        if (!cfg.isEnabled()) {
            reply.send("MC 控制模块未启用");
            return;
        }
        if (groupId != null && cfg.getAllowedGroups() != null && !cfg.getAllowedGroups().isEmpty()
                && !cfg.getAllowedGroups().contains(groupId)) {
            reply.send("本群未启用 MC 控制");
            return;
        }

        String p = params == null ? "" : params.trim();
        int sp = p.indexOf(' ');
        String sub = (sp < 0 ? p : p.substring(0, sp)).toLowerCase();
        String arg = sp < 0 ? "" : p.substring(sp + 1).trim();

        if (sub.isEmpty() || "help".equals(sub) || "帮助".equals(sub) || "?".equals(sub)) {
            reply.send(helpText());
            return;
        }
        if (!VALID_SUBS.contains(sub)) {
            reply.send("未知子命令 [" + McText.clip(sub, 20) + "]\n" + helpText());
            return;
        }

        // 危险命令强制管理员；查询命令按配置决定是否也要管理员
        boolean isAdmin = permissionService.isAdmin(userId);
        boolean dangerous = ALWAYS_ADMIN.contains(sub) || cfg.isDangerous(sub);
        boolean needAdmin = dangerous || cfg.isQueryAdminOnly();
        if (needAdmin && !isAdmin) {
            log.warn("[MC] 非管理员 {} 尝试 /mc {}", userId, sub);
            reply.send("/mc " + sub + " 仅管理员可用");
            return;
        }

        boolean longTask = "restart".equals(sub) || "backup".equals(sub);
        if (longTask && !busy.compareAndSet(false, true)) {
            reply.send("已有 MC 任务在执行，请稍候");
            return;
        }

        final String fSub = sub;
        final String fArg = arg;
        final long fUser = userId == null ? 0L : userId;
        CompletableFuture.runAsync(() -> {
            try {
                switch (fSub) {
                    case "list":
                        doList(reply);
                        break;
                    case "info":
                    case "status":   // status 作为 info 的兼容别名保留，help 只列 info
                        doInfo(reply, isAdmin);
                        break;
                    case "mods":
                        doMods(fArg, reply, fileSender);
                        break;
                    case "say":
                        doSay(fArg, reply);
                        break;
                    case "kick":
                        doKick(fArg, reply);
                        break;
                    case "backup":
                        doBackup(reply);
                        break;
                    case "restart":
                        doRestart(fUser, reply);
                        break;
                    default:
                        break;
                }
            } catch (Throwable t) {
                // CompletableFuture.runAsync 同样会吞掉 Error，必须显式捕获并记录
                log.error("[MC] /mc {} 执行异常", fSub, t);
                reply.send("/mc " + fSub + " 执行失败：" + t);
            } finally {
                if (longTask) {
                    busy.set(false);
                }
            }
        });
    }

    // ---------------------------------------------------------------- list / status

    private void doList(Reply reply) throws IOException {
        if (!rcon.isAlive()) {
            reply.send(notRunning(null));
            return;
        }
        String clean = McText.clean(rcon.command("list"));
        Matcher m = LIST_PATTERN.matcher(clean);
        if (m.find()) {
            String names = m.group(3).trim();
            StringBuilder sb = new StringBuilder("MC 服务运行中\n在线 ")
                    .append(m.group(1)).append('/').append(m.group(2)).append(" 人");
            sb.append(names.isEmpty() ? "\n当前无人在线" : "\n" + McText.clip(names, 300));
            reply.send(sb.toString());
        } else {
            reply.send("MC 服务运行中\n"
                    + (clean.isEmpty() ? "（服务端未返回在线名单）" : McText.clip(clean, 300)));
        }
    }

    /**
     * /mc info（status 为其兼容别名）：展示服务器信息。
     * 即使服务未运行，版本 / 加载器 / mods / JDK / 磁盘 / 存档 / 备份等静态信息仍从文件与 shell 读取；
     * 未运行时额外附诊断步骤。
     * 公开版只给版本 / 在线 / 地址；管理员额外看到 JDK 匹配、mods 清单、运行时长、磁盘、存档、备份。
     */
    private void doInfo(Reply reply, boolean admin) {
        McInfo info = collector.collect();
        boolean staticOk = info != null;
        if (info == null) {
            info = new McInfo();
        }
        boolean running = rcon.isAlive();
        String onlineLine;
        if (running) {
            try {
                onlineLine = playerLine(rcon.command("list"));
            } catch (IOException e) {
                onlineLine = "在线人数读取失败：" + McText.brief(e);
            }
        } else {
            onlineLine = "服务未运行";
        }

        // 公网地址优先用配置项；未配置则回退到内网 host:game-port（替换原硬编码 47.107.78.206）
        String address = cfg.getPublicAddress();
        if (address == null || address.isBlank()) {
            address = cfg.getHost() + ':' + cfg.getGamePort();
        } else if (!address.contains(":")) {
            // 配置只给了 IP 没给端口时，补上游戏端口
            address = address + ':' + cfg.getGamePort();
        }

        StringBuilder sb = new StringBuilder("【MC 服务器信息】\n");
        sb.append(McInfoFormatter.publicBlock(info, onlineLine, running, address));
        if (admin) {
            sb.append(McInfoFormatter.adminBlock(info));
        }
        if (!staticOk) {
            sb.append("⚠ 静态信息（版本/mods）采集失败，已退回仅动态状态，请检查 exec-mode 与容器配置\n");
        }
        if (!running) {
            sb.append("—— 诊断（服务未运行）——\n").append(shell.diagnose()).append('\n');
            sb.append("确认无误后再启动；/mc restart 在服务未运行时不会自动拉起。");
        }
        reply.send(sb.toString());
    }

    private String playerLine(String raw) {
        Matcher m = LIST_PATTERN.matcher(McText.clean(raw));
        return m.find() ? "在线 " + m.group(1) + "/" + m.group(2) + " 人" : "在线人数读取中";
    }

    /** 服务未运行时的统一文案：精简诊断步骤，不 dump 原始日志 */
    private String notRunning(Throwable cause) {
        StringBuilder sb = new StringBuilder("MC 服务未运行\n")
                .append("RCON ").append(cfg.getHost()).append(':').append(cfg.getRconPort()).append(" 连接失败");
        if (cause != null) {
            sb.append('（').append(McText.brief(cause)).append('）');
        }
        sb.append('\n').append(shell.diagnose());
        sb.append("\n确认无误后再启动；/mc restart 在服务未运行时不会自动拉起。");
        return sb.toString();
    }

    // ---------------------------------------------------------------- mods

    private void doMods(String arg, Reply reply, FileSender fileSender) {
        McModsService.ParsedArgs parsed = McModsService.parseArgs(arg);
        if (parsed.isDownload()) {
            doModsDownload(reply, fileSender);
            return;
        }
        try {
            reply.send(modsService.renderPage(modsService.list(), parsed.getPageNo()));
        } catch (Exception e) {
            log.error("[MC] /mc mods 列表读取失败", e);
            reply.send("模组列表读取失败：" + McText.brief(e));
        }
    }

    /** /mc mods -d：把内置的小同步 jar 从 classpath 拷到临时文件，交给 OneBot 发给用户 */
    private void doModsDownload(Reply reply, FileSender fileSender) {
        if (fileSender == null) {
            reply.send("当前通道不支持发送文件");
            return;
        }
        String jarName = cfg.getModsSyncJarName();
        try (java.io.InputStream in = getClass().getClassLoader().getResourceAsStream(jarName)) {
            if (in == null) {
                reply.send("同步工具未内置（缺少 " + jarName + "），请联系管理员");
                return;
            }
            java.nio.file.Path tmp = java.nio.file.Files.createTempFile("mc-mods-sync-", ".jar");
            java.nio.file.Files.copy(in, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            tmp.toFile().deleteOnExit();
            reply.send("说明：" + jarName + "用于同步模组\n"
                    + "使用：下载后需要移动到 mods 目录，命令行输入java -jar " + jarName + "运行即可\n"
                    + "注意：同步后需把文件移出或删除");
            boolean ok = fileSender.send(tmp.toAbsolutePath().toString(), jarName);
            if (!ok) {
                reply.send("文件发送失败，请确认机器人客户端支持发送文件（LLOneBot/NapCat）。");
            }
        } catch (Exception e) {
            log.error("[MC] /mc mods -d 发送失败", e);
            reply.send("发送同步工具失败：" + McText.brief(e));
        }
    }

    // ---------------------------------------------------------------- say / kick

    private void doSay(String text, Reply reply) throws IOException {
        if (text.isEmpty()) {
            reply.send("用法：/mc say <内容>");
            return;
        }
        String safe = text.replaceAll("[\\r\\n\\x00]", " ").trim();
        if (safe.length() > cfg.getMaxSayLength()) {
            reply.send("广播内容过长（上限 " + cfg.getMaxSayLength() + " 字）");
            return;
        }
        if (!rcon.isAlive()) {
            reply.send(notRunning(null));
            return;
        }
        String raw = rcon.command("say " + safe);
        if (McText.looksLikeFailure(raw)) {
            reply.send("广播失败：" + McText.clip(McText.oneLine(raw), 120));
            return;
        }
        reply.send("已全服广播：\n" + safe);
    }

    private void doKick(String arg, Reply reply) throws IOException {
        if (arg.isEmpty()) {
            reply.send("用法：/mc kick <玩家名> [原因]");
            return;
        }
        String[] tokens = arg.split("\\s+", 2);
        String name = tokens[0];
        String reason = (tokens.length > 1 ? tokens[1] : "被管理员请离")
                .replaceAll("[\\r\\n\\x00]", " ").trim();
        if (!PLAYER_NAME.matcher(name).matches()) {
            reply.send("玩家名不合法（只允许字母/数字/下划线/中文，1~32 字）");
            return;
        }
        if (!rcon.isAlive()) {
            reply.send(notRunning(null));
            return;
        }
        String raw = rcon.command("kick " + name + " " + reason);
        if (McText.looksLikeFailure(raw)) {
            reply.send("踢出失败：" + McText.clip(McText.oneLine(raw), 120)
                    + "\n（常见原因：玩家不在线、名字拼错）");
            return;
        }
        reply.send("已踢出玩家 " + name + "\n原因：" + reason);
    }

    // ---------------------------------------------------------------- backup

    private void doBackup(Reply reply) {
        if (!rcon.isAlive()) {
            reply.send("服务未运行，备份已取消\n" + notRunning(null));
            return;
        }
        reply.send("开始备份存档（会短暂暂停自动保存）…");
        boolean saveOff = false;
        try {
            try (RconClient c = rcon.open()) {
                c.command("save-off");
                saveOff = true;
                c.command("save-all flush");
            }
            Thread.sleep(1000);   // 给 Forge 一点时间把 chunk 落盘
            String[] result = shell.backupWorld();
            int left = shell.pruneBackups(cfg.getBackupKeep());
            reply.send("备份完成\n文件：" + result[0]
                    + "\n大小：" + humanSize(result[1])
                    + "\n目录：" + cfg.getBackupDir()
                    + (left >= 0 ? "\n已保留最近 " + left + " 份" : ""));
        } catch (Exception e) {
            log.error("[MC] 备份失败", e);
            reply.send("备份失败：" + McText.brief(e));
        } finally {
            if (saveOff) {
                try {
                    rcon.command("save-on");
                    log.info("[MC] 自动保存已恢复 (save-on)");
                } catch (Exception e) {
                    log.error("[MC] 恢复 save-on 失败", e);
                    reply.send("重要：自动保存未恢复！请立即让管理员在服务端控制台执行 save-on，"
                            + "否则本次运行期间服务器不再自动存档。");
                }
            }
        }
    }

    // ---------------------------------------------------------------- restart

    private void doRestart(long userId, Reply reply) {
        long remain = lastRestartAt + cfg.getRestartCooldownSeconds() * 1000L
                - System.currentTimeMillis();
        if (remain > 0) {
            reply.send("重启冷却中，请 " + (remain / 1000) + " 秒后再试");
            return;
        }
        // 硬约束：未运行 -> 只诊断，不拉起
        if (!rcon.isAlive()) {
            reply.send("服务未运行，已拒绝重启（不会盲目拉起）\n" + notRunning(null));
            return;
        }

        int notice = Math.max(0, cfg.getRestartNoticeSeconds());
        reply.send("开始安全重启（广播 " + notice + "s → 存档 → 停止 → 拉起，预计 1~3 分钟）…");
        long t0 = System.currentTimeMillis();
        try {
            try (RconClient c = rcon.open()) {
                c.command("say §e[服务器] 将在 " + notice + " 秒后重启，请尽快下线并保存");
                c.command("say §e[服务器] 本次重启由 QQ 管理员 " + userId + " 发起");
            }
            if (notice > 0) {
                Thread.sleep(notice * 1000L);
            }
            try (RconClient c = rcon.open()) {
                c.command("save-all flush");
            }
            // stop 会让服务端关闭连接，读超时/EOF 属预期
            try (RconClient c = rcon.open()) {
                c.command("stop");
            } catch (IOException expected) {
                log.info("[MC] stop 后连接关闭（预期）: {}", McText.brief(expected));
            }

            if (!waitUntil(() -> !rcon.isPortOpen(), cfg.getRestartStopTimeoutSeconds())) {
                reply.send("服务端未在 " + cfg.getRestartStopTimeoutSeconds()
                        + "s 内停止，重启中止\n未强制 kill，请人工检查后重试。\n" + shell.diagnose());
                return;
            }

            shell.launchServer();
            reply.send("已发出启动命令，等待 RCON 恢复（最长 "
                    + cfg.getRestartUpTimeoutSeconds() + "s）…");

            boolean up = waitUntil(rcon::isAlive, cfg.getRestartUpTimeoutSeconds());
            if (up) {
                lastRestartAt = System.currentTimeMillis();
                String players = "";
                try {
                    players = playerLine(rcon.command("list"));
                } catch (Exception ignored) {
                }
                reply.send("重启完成，耗时 " + (System.currentTimeMillis() - t0) / 1000
                        + "s\nRCON 已恢复\n" + players);
            } else {
                reply.send("启动超时（" + cfg.getRestartUpTimeoutSeconds()
                        + "s），RCON 未恢复\n" + notRunning(null));
            }
        } catch (Exception e) {
            log.error("[MC] 重启异常", e);
            reply.send("重启异常：" + McText.brief(e) + "\n" + notRunning(null));
        }
    }

    private static boolean waitUntil(BooleanSupplier cond, int timeoutSeconds) {
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return cond.getAsBoolean();
    }

    // ---------------------------------------------------------------- misc

    private String helpText() {
        String q = cfg.isQueryAdminOnly() ? "（管理员）" : "（公开）";
        return "MC 服管命令\n"
                + "/mc list        在线玩家 " + q + "\n"
                + "/mc info        服务器信息" + q + "\n"
                + "/mc mods [-n 页] 模组列表" + q + "\n"
                + "/mc mods -d     下载模组同步工具" + q + "\n"
                + "/mc say <内容>   全服广播（管理员）\n"
                + "/mc kick <玩家>  踢出玩家（管理员）\n"
                + "/mc backup      备份存档（管理员）\n"
                + "/mc restart     安全重启（管理员）\n"
                + "/mc help        说明\n"
                + "目标：" + cfg.getHost() + ':' + cfg.getRconPort()
                + "\n危险命令仅管理员可用，服务未运行时不会自动重启。";
    }

    private static String humanSize(String bytes) {
        try {
            long b = Long.parseLong(bytes.trim());
            if (b >= 1024L * 1024L) {
                return String.format("%.1f MB", b / (1024.0 * 1024.0));
            }
            return (b / 1024) + " KB";
        } catch (Exception e) {
            return bytes + " B";
        }
    }
}
