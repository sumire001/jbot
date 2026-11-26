package com.bot.jone.mc;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 在 MC 所在环境执行 shell 命令。
 *
 * 两种模式：
 *  - proot（默认）：jbot 在 Termux 侧，命令经 proot-distro login debian -- bash -lc 进入容器。
 *  - local：jbot 与 MC 在同一 Linux 环境，直接 bash -lc。
 *
 * 【重要】启动 MC 不能用 execute()：
 *   proot-distro 默认加 --kill-on-exit，`login -- 'cmd &'` 起的后台进程会随 login 退出被杀
 *   （已实测 PROBE_KILLED）。必须从 Termux 侧 nohup 整个 proot 会话，并让容器内命令前台 exec，
 *   使 proot 主进程持续存活（已实测 sleep 子进程存活）。见 launchServer()。
 */
@Component
@Slf4j
public class McShellExecutor {

    private static final ExecutorService READERS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "mc-shell-reader");
        t.setDaemon(true);
        return t;
    });

    private final McConfig cfg;

    public McShellExecutor(McConfig cfg) {
        this.cfg = cfg;
    }

    /** 执行 shell 命令并返回合并后的 stdout+stderr（trim）。超时会强杀进程。 */
    public String execute(String command, int timeoutSeconds) throws Exception {
        ProcessBuilder pb;
        if (cfg.isProot()) {
            String full = q(cfg.getProotBin()) + " login " + q(cfg.getContainer())
                    + " -- bash -lc " + q(command);
            pb = new ProcessBuilder("sh", "-c", full);
        } else {
            pb = new ProcessBuilder("bash", "-lc", command);
        }
        pb.redirectErrorStream(true);
        Process p = pb.start();
        Future<String> reader = READERS.submit(() ->
                new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        try {
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                reader.cancel(true);
                throw new IOException("shell 执行超时 (" + timeoutSeconds + "s)");
            }
            return reader.get(2, TimeUnit.SECONDS).trim();
        } finally {
            p.destroy();
        }
    }

    /** 从 server.properties 读取 rcon.password，避免把密码写进 bot 配置 */
    public String readRconPassword(String propertiesPath) throws Exception {
        String out = execute("grep -m1 '^rcon.password=' " + q(propertiesPath) + " 2>/dev/null | head -n 1", 20);
        if (out == null || out.isBlank()) {
            return null;
        }
        for (String line : out.split("\\r?\\n")) {
            int i = line.indexOf('=');
            if (i >= 0 && line.startsWith("rcon.password=")) {
                return line.substring(i + 1).trim();
            }
        }
        return null;
    }

    /**
     * 拉起 MC 服务端（stop 之后调用）。
     * proot 模式：Termux 侧 nohup 一个完整的 proot login 会话，容器内前台 exec run.sh；
     *            外层输出重定向到 Termux home，避免子进程持有 Java 的管道导致 waitFor 永不返回。
     * local 模式：常规 nohup。
     */
    public String launchServer() throws Exception {
        String launch = buildLaunchCommand();
        ProcessBuilder pb = new ProcessBuilder("sh", "-c", launch);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String pid = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        p.waitFor(10, TimeUnit.SECONDS);
        log.info("[MC] 已发出启动命令, pid 回显={}, mode={}", pid, cfg.getExecMode());
        return pid;
    }

    /**
     * 构造启动命令（与真正执行分离，便于用 `sh -n` 校验引号/语法而不真的启动服务）。
     * 公开仅用于部署自检，不参与业务逻辑。
     */
    public String buildLaunchCommand() {
        String containerCmd = "cd " + q(cfg.getWorkDir())
                + " && exec sh " + q(cfg.getStartScript())
                + " > " + q(cfg.getLogFile()) + " 2>&1";
        if (cfg.isProot()) {
            String launchLog = System.getProperty("user.home", ".") + "/mc-launch.log";
            return "nohup " + q(cfg.getProotBin()) + " login " + q(cfg.getContainer())
                    + " -- bash -lc " + q(containerCmd)
                    + " > " + q(launchLog) + " 2>&1 < /dev/null & echo $!";
        }
        return "cd " + q(cfg.getWorkDir()) + " && nohup sh " + q(cfg.getStartScript())
                + " > " + q(cfg.getLogFile()) + " 2>&1 < /dev/null & echo $!";
    }

    /** 打包世界存档，返回 [文件名, 字节大小] */
    public String[] backupWorld() throws Exception {
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
        String dir = cfg.getBackupDir();
        String file = dir + "/world_" + ts + ".tar.gz";
        String world = trimTrailingSlash(cfg.getWorldDir());
        int cut = world.lastIndexOf('/');
        String parent = cut > 0 ? world.substring(0, cut) : "/";
        String base = cut >= 0 ? world.substring(cut + 1) : world;

        // tar 在运行中的世界里偶发 "file changed as we read it"（退出码 1），
        // 所以以"产物存在且非空"为成功判据，而不是 tar 的退出码。
        String cmd = "mkdir -p " + q(dir)
                + " && tar --warning=no-file-changed -czf " + q(file)
                + " -C " + q(parent) + " " + q(base)
                + " ; if [ -s " + q(file) + " ]; then stat -c %s " + q(file)
                + "; else echo BACKUP_FAILED; exit 1; fi";
        String out = execute(cmd, 180);
        if (out == null || !out.matches("\\d+")) {
            throw new IOException("备份产物校验失败: " + McText.clip(McText.oneLine(out), 120));
        }
        return new String[]{file.substring(file.lastIndexOf('/') + 1), out.trim()};
    }

    /** 按时间保留最近 keep 份，返回清理后剩余份数 */
    public int pruneBackups(int keep) {
        int keepPlusOne = Math.max(1, keep) + 1;
        String cmd = "cd " + q(cfg.getBackupDir()) + " 2>/dev/null"
                + " && ls -1t world_*.tar.gz 2>/dev/null | tail -n +" + keepPlusOne
                + " | while read -r f; do rm -f -- \"$f\"; done"
                + "; ls -1 world_*.tar.gz 2>/dev/null | wc -l";
        try {
            String out = execute(cmd, 30).trim();
            return Integer.parseInt(out.replaceAll("\\D", "").isEmpty() ? "0" : out.replaceAll("\\D", ""));
        } catch (Exception e) {
            log.warn("[MC] 清理旧备份失败（不影响本次备份）: {}", McText.brief(e));
            return -1;
        }
    }

    /**
     * 服务未运行时的诊断摘要。
     * 只回 3 条日志异常摘要，绝不 dump 原始日志。
     * 所有采集合并成一次 shell 调用：proot-distro login 单次启动要 2~3s，
     * 分多次调用会让 QQ 回复慢到不可用。
     */
    public String diagnose() {
        String cmd = "echo '===ERRORS==='; tail -n 150 " + q(cfg.getLogFile())
                + " 2>/dev/null | grep -iE 'error|exception|crash|out of memory|outofmemory|eula|failed|caused by'"
                // 排除堆栈帧（"at jdk.xxx"），这些只是网络超时调用栈，不是真正的故障摘要
                + " | grep -v '^[[:space:]]*at ' | tail -n 3 | cut -c1-100;"
                + " echo '===DISK==='; df -h " + q(cfg.getWorkDir())
                + " 2>/dev/null | tail -n 1 | awk '{print $4\" 可用 / \"$2\" 总量\"}';"
                + " echo '===PROC==='; ps -ef | grep '[u]nix_args' | head -n 2 | cut -c1-100";
        String out = safeExec(cmd, 25);

        StringBuilder sb = new StringBuilder();
        sb.append("—— 诊断（按序排查）——\n");
        sb.append("1 看日志末尾：tail -50 ").append(cfg.getLogFile()).append('\n');
        sb.append("2 查残留进程：ps -ef | grep '[u]nix_args'\n");
        sb.append("3 查磁盘空间：df -h ").append(cfg.getWorkDir()).append('\n');

        String errors = section(out, "===ERRORS===", "===DISK===");
        if (errors != null && !errors.isBlank()) {
            sb.append("4 日志末尾异常（最多 3 条，已截断）：\n");
            for (String line : errors.split("\\r?\\n")) {
                String t = McText.clip(McText.oneLine(line), 100);
                if (!t.isEmpty()) {
                    sb.append("   · ").append(t).append('\n');
                }
            }
        } else {
            sb.append("4 日志末尾未发现明显异常行\n");
        }

        String disk = section(out, "===DISK===", "===PROC===");
        if (disk != null && !disk.isBlank()) {
            sb.append("5 磁盘：").append(McText.clip(McText.oneLine(disk), 80)).append('\n');
        }
        String proc = section(out, "===PROC===", null);
        if (proc != null && !proc.isBlank()) {
            sb.append("6 仍有 MC 相关进程（可能卡死，勿重复启动）\n");
        }
        return sb.toString().trim();
    }

    /**
     * 一次性采集 /mc info 所需的静态信息（版本 / 加载器 / mods / JDK / 运行时长 / 磁盘 / 存档 / 备份）。
     * 合并为一次 shell 调用（proot 单次启动 2~3s，绝不可分成多次）；各段用 ===TAG=== 分隔。
     * 即使 MC 未运行，版本/加载器/mods/JDK/磁盘/存档/备份仍可从文件与命令读到，
     * 只有 UPTIME 会是 "-"。采集失败时返回 null。
     */
    public String collectInfo() {
        int sample = Math.max(1, cfg.getInfoModsSample());
        String wd = q(cfg.getWorkDir());
        String cmd = "cd " + wd
                + " && echo ===VERSION==="
                + " && ( D=$(ls -1 " + wd + "/libraries/net/minecraftforge/forge/ 2>/dev/null | head -1);"
                + " if [ -n \"$D\" ]; then echo \"forge-$D\";"
                + " else D=$(ls -1 " + wd + "/libraries/net/neoforged/neoforge/ 2>/dev/null | head -1);"
                + " if [ -n \"$D\" ]; then echo \"neoforge-$D\";"
                + " else D=$(ls -1 " + wd + "/libraries/net/fabricmc/fabric-loader/ 2>/dev/null | head -1);"
                + " if [ -n \"$D\" ]; then echo \"fabric-loader-$D\"; fi; fi; fi )"
                + " && echo ===LOADER==="
                + " && ( if [ -d " + wd + "/libraries/net/minecraftforge/forge ]; then echo FORGE;"
                + " elif [ -d " + wd + "/libraries/net/neoforged/neoforge ]; then echo NEOFORGE;"
                + " elif [ -d " + wd + "/libraries/net/fabricmc/fabric-loader ]; then echo FABRIC; else echo UNKNOWN; fi )"
                + " && echo ===MCVER==="
                + " && ( ls -1 " + wd + "/libraries/net/minecraft/server/ 2>/dev/null | grep -oE '^[0-9]+\\.[0-9]+(\\.[0-9]+)?$' | head -1 )"
                + " && echo ===MODS==="
                + " && ( ls -1 " + wd + "/mods/*.jar 2>/dev/null | wc -l )"
                + " && ( ls -1 " + wd + "/mods/*.jar 2>/dev/null | sed 's#.*/##; s/\\.jar$//' | head -" + sample + " )"
                + " && echo ===JDK==="
                + " && ( java -version 2>&1 | head -1 )"
                + " && echo ===UPTIME==="
                + " && ( PID=$(pgrep -f '[j]ava.*unix_args\\.txt' | head -1); if [ -n \"$PID\" ]; then ps -o etime= -p \"$PID\" 2>/dev/null | tr -d ' \\n'; else echo '-'; fi )"
                + " && echo ===DISK==="
                + " && ( df -h " + wd + " 2>/dev/null | tail -1 | awk '{print $4\" / \"$2}' )"
                + " && echo ===WORLD==="
                + " && ( du -sh " + q(cfg.getWorldDir()) + " 2>/dev/null | cut -f1 )"
                + " && echo ===BACKUP==="
                + " && ( ls -1t " + q(cfg.getBackupDir()) + "/world_*.tar.gz 2>/dev/null | head -1 | sed 's#.*/##' )"
                + " && echo ===BACKUPCOUNT==="
                + " && ( ls -1t " + q(cfg.getBackupDir()) + "/world_*.tar.gz 2>/dev/null | wc -l )";
        return safeExec(cmd, 30);
    }

    /**
     * 列出 mods 目录下全部 jar：每行 "文件名\t字节数"。供 /mc mods 分页与同步接口共用。
     * proot 单次启动约 2~3s，一次拿全，不做多次调用。
     */
    public String listMods() throws Exception {
        String modsDir = q(cfg.getWorkDir() + "/mods");
        String cmd = "find " + modsDir + " -maxdepth 1 -type f -name '*.jar' -printf '%f\\t%s\\n' 2>/dev/null | sort";
        return execute(cmd, 30);
    }

    /**
     * 读取单个 mod 文件字节（下载接口用）。文件名必须合法，防路径穿越。
     * @return null 表示文件不存在或文件名非法
     */
    public byte[] readModFile(String fileName) throws Exception {
        if (!isSafeModName(fileName)) {
            return null;
        }
        String path = cfg.getWorkDir() + "/mods/" + fileName;
        String cmd = "if [ -f " + q(path) + " ]; then cat " + q(path) + "; fi";
        ProcessBuilder pb;
        if (cfg.isProot()) {
            String full = q(cfg.getProotBin()) + " login " + q(cfg.getContainer())
                    + " -- bash -lc " + q(cmd);
            pb = new ProcessBuilder("sh", "-c", full);
        } else {
            pb = new ProcessBuilder("bash", "-lc", cmd);
        }
        pb.redirectErrorStream(true);
        Process p = pb.start();
        Future<byte[]> reader = READERS.submit(() -> p.getInputStream().readAllBytes());
        try {
            if (!p.waitFor(60, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                reader.cancel(true);
                throw new IOException("读取 mod 文件超时");
            }
            byte[] data = reader.get(5, TimeUnit.SECONDS);
            return (data == null || data.length == 0) ? null : data;
        } finally {
            p.destroy();
        }
    }

    /**
     * 文件名白名单：字母数字下划线点横线加号，且不能以点开头（防 ../ 与隐藏文件）。
     * 允许 '+' 是因为 Forge 模组文件名常带版本号分隔符，例如
     * ysm-2.6.5-forge+mc1.20.1-release.jar（真实踩坑：漏掉 '+' 导致 /mc mods 显示 0 个）。
     */
    public static boolean isSafeModName(String name) {
        return name != null && !name.isEmpty() && !name.startsWith(".")
                && name.matches("[A-Za-z0-9_.+\\-]+\\.jar");
    }

    /**
     * 是否为「模组同步工具 jar」本身。同步链路必须忽略它：
     * 客户端把它放进 mods 目录运行后，若服务端列表也包含它，就会被当成模组下载/保留，
     * MC 启动时会尝试把它当 mod 加载而报错。此处从源头不下发、也拒绝直接下载。
     */
    public static boolean isSyncToolJar(String name, String configuredJarName) {
        if (name == null) {
            return false;
        }
        if ("mc-mods-sync.jar".equalsIgnoreCase(name)) {
            return true;
        }
        return configuredJarName != null && configuredJarName.equalsIgnoreCase(name);
    }

    /** 从分段输出里取一段；next==null 表示取到末尾。包可见，供 McInfoCollector 复用 */
    static String section(String out, String tag, String next) {
        if (out == null) {
            return null;
        }
        int s = out.indexOf(tag);
        if (s < 0) {
            return null;
        }
        s += tag.length();
        int e = next == null ? out.length() : out.indexOf(next, s);
        if (e < 0) {
            e = out.length();
        }
        return out.substring(s, e).trim();
    }

    private String safeExec(String cmd, int timeout) {
        try {
            return execute(cmd, timeout);
        } catch (Exception e) {
            log.warn("[MC] 诊断采集失败: {}", McText.brief(e));
            return null;
        }
    }

    /** 单引号包裹，内部单引号按 shell 规则转义（防命令注入/空格断词） */
    private static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String trimTrailingSlash(String s) {
        if (s == null || s.length() <= 1) {
            return s;
        }
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
