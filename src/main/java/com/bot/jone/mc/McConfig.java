package com.bot.jone.mc;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Minecraft 服管模块配置，对应 application.yml 的 bot.mc 段。
 *
 * 部署背景（已实测）：
 *  - jbot 跑在 Termux 侧 ~/ichikabot，MC(Forge 1.20.1) 跑在 proot-distro debian 容器的 /games/mc。
 *  - 两者共享网络命名空间，RCON 127.0.0.1:25575 / 192.168.1.125:25575 均可达。
 *  - proot-distro 默认带 --kill-on-exit，容器内 `cmd &` 起的后台进程会被杀；
 *    启动 MC 必须从 Termux 侧 nohup 整个 proot 会话（见 McShellExecutor#launchServer）。
 */
@Data
@Component
@ConfigurationProperties("bot.mc")
public class McConfig {

    /** 是否启用 /mc 命令组 */
    private boolean enabled = true;

    // ---------------- RCON ----------------
    /** RCON 主机。机器人与 MC 同机，127.0.0.1 最稳；按需求也可填 192.168.1.125 */
    private String host = "localhost";
    private int rconPort = 25575;
    /** 游戏端口，仅用于诊断展示 */
    private int gamePort = 25565;
    /**
     * RCON 密码。留空时自动从 server-properties-path 读取 rcon.password，
     * 避免把密码明文写进配置文件（推荐用环境变量 ${MC_RCON_PASSWORD:} 或留空）。
     */
    private String rconPassword = "";
    private String serverPropertiesPath = "/games/mc/server.properties";
    private int connectTimeoutMs = 3000;
    private int readTimeoutMs = 5000;

    // ---------------- 信息展示 (/mc info) ----------------
    /**
     * 对外展示的服务器地址（仅信息用途，替换原硬编码公网 IP）。
     * 留空则回退为 host:gamePort（内网/本机地址）。
     */
    private String publicAddress = "";
    /** 静态信息（版本/mods/JDK/存档大小）缓存秒数；这些几乎不变，避免每次 /mc info 都进容器跑 shell */
    private int infoCacheSeconds = 300;
    /** info 摘要中展示的 mods 样例条数（完整列表走 /mc mods） */
    private int infoModsSample = 8;

    // ---------------- /mc mods ----------------
    /** /mc mods 每页展示的模组条数 */
    private int modsPageSize = 20;
    /** 小同步 jar 内置的服务器地址（frp 对外地址:端口） */
    private String modsSyncAddress = "47.107.78.206:3939";
    /** 小同步 jar 与服务端接口共用的 token（改这里需重新生成 jar） */
    private String modsSyncToken = "jone-mods-2026";
    /** 内置在 resources 里、/mc mods -d 发给用户的小 jar 文件名 */
    private String modsSyncJarName = "mc-mods-sync.jar";

    // ---------------- 进程 / 脚本 ----------------
    /** exec-mode: proot（Termux 侧机器人）| local（机器人本身就在 MC 同环境） */
    private String execMode = "proot";
    private String prootBin = "/data/data/com.termux/files/usr/bin/proot-distro";
    private String container = "debian";
    private String workDir = "/games/mc";
    private String startScript = "run.sh";
    private String logFile = "/games/mc/mc-server.log";
    private String worldDir = "/games/mc/world";
    private String backupDir = "/games/mc/backups";
    /** 备份保留份数，超出按时间从旧到新删除 */
    private int backupKeep = 7;

    // ---------------- 重启 ----------------
    /** 重启前广播倒计时（秒），给在线玩家下线时间 */
    private int restartNoticeSeconds = 10;
    /** 等待服务端 stop 后端口释放的最长时间（秒） */
    private int restartStopTimeoutSeconds = 60;
    /** 等待重启后 RCON 恢复的最长时间（秒），Forge 启动较慢 */
    private int restartUpTimeoutSeconds = 180;
    /** 两次重启之间的冷却（秒），防群里连点 */
    private int restartCooldownSeconds = 120;

    // ---------------- 权限 / 输出 ----------------
    /** true = list/status/help 也需要管理员；false = 查询命令公开 */
    private boolean queryAdminOnly = false;
    /**
     * 危险子命令（逗号分隔）。这些命令无条件只允许管理员 QQ，
     * 不受 WebUI 里 /mc 整组权限开关影响。
     */
    private String adminCommands = "say,kick,restart,backup";
    /** 允许使用 /mc 的群号白名单；留空 = 所有群 */
    private List<Long> allowedGroups = new ArrayList<>();
    /** /mc say 单条最大长度，防刷屏 */
    private int maxSayLength = 200;
    /** 单条回群消息最大长度，超出截断 */
    private int maxMessageLength = 800;

    public boolean isProot() {
        return "proot".equalsIgnoreCase(execMode);
    }

    /** 子命令是否属于危险命令（强制管理员） */
    public boolean isDangerous(String sub) {
        if (sub == null || adminCommands == null) {
            return false;
        }
        for (String s : adminCommands.split(",")) {
            if (s.trim().equalsIgnoreCase(sub)) {
                return true;
            }
        }
        return false;
    }
}
