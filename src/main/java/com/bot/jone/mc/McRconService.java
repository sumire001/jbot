package com.bot.jone.mc;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/** RCON 连接工厂与探活。密码优先取配置，留空则自动读 server.properties。 */
@Service
@Slf4j
public class McRconService {

    private final McConfig cfg;
    private final McShellExecutor shell;
    private volatile String cachedPassword;

    public McRconService(McConfig cfg, McShellExecutor shell) {
        this.cfg = cfg;
        this.shell = shell;
    }

    /** 解析 RCON 密码；自动读取的结果缓存在内存（改密码需重启 jbot 或显式配置） */
    public String password() throws IOException {
        String configured = cfg.getRconPassword();
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        if (cachedPassword == null) {
            synchronized (this) {
                if (cachedPassword == null) {
                    try {
                        String read = shell.readRconPassword(cfg.getServerPropertiesPath());
                        if (read == null || read.isBlank()) {
                            throw new IOException("server.properties 中未找到 rcon.password");
                        }
                        cachedPassword = read;
                        log.info("[MC] RCON 密码已从 {} 自动读取（长度 {}）",
                                cfg.getServerPropertiesPath(), read.length());
                    } catch (IOException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new IOException("读取 RCON 密码失败: " + McText.brief(e), e);
                    }
                }
            }
        }
        return cachedPassword;
    }

    /** 打开一条已认证的 RCON 连接（调用方负责 close） */
    public RconClient open() throws IOException {
        return RconClient.connect(cfg.getHost(), cfg.getRconPort(),
                cfg.getConnectTimeoutMs(), cfg.getReadTimeoutMs(), password());
    }

    /** 执行单条命令（独立连接） */
    public String command(String cmd) throws IOException {
        try (RconClient c = open()) {
            return c.command(cmd);
        }
    }

    /** 仅 TCP 端口探活，不认证 */
    public boolean isPortOpen() {
        return isPortOpen(cfg.getHost(), cfg.getRconPort(), 1200);
    }

    /** 完整探活：端口通 + RCON 认证成功 */
    public boolean isAlive() {
        if (!isPortOpen()) {
            return false;
        }
        try (RconClient ignored = open()) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public static boolean isPortOpen(String host, int port, int timeoutMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
