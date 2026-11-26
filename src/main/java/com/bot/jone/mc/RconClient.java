package com.bot.jone.mc;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Source RCON 协议的纯 JDK 实现（不依赖 rcon.exe / mcrcon / 任何第三方库）。
 *
 * 报文（全部小端 int32）：
 *   [length][requestId][type][body UTF-8][0x00][0x00]
 *   length = 4(id) + 4(type) + body.length + 2，不含 length 自身。
 *
 * type:
 *   3 SERVERDATA_AUTH          客户端 -> 服务端，body = 密码
 *   2 SERVERDATA_AUTH_RESPONSE 服务端 -> 客户端，id = -1 表示密码错误
 *   2 SERVERDATA_EXECCOMMAND   客户端 -> 服务端，body = 命令
 *   0 SERVERDATA_RESPONSE_VALUE 服务端 -> 客户端，body = 命令输出（可能分片）
 *
 * 每个实例独占一条 TCP 连接，非线程安全；用完请 close()。
 */
public class RconClient implements AutoCloseable {

    private static final int SERVERDATA_RESPONSE_VALUE = 0;
    private static final int SERVERDATA_EXECCOMMAND = 2;
    private static final int SERVERDATA_AUTH_RESPONSE = 2;
    private static final int SERVERDATA_AUTH = 3;

    /** 命令回包之间的短超时：服务端不主动结束流式响应，靠超时判定"读完了" */
    private static final int INTER_PACKET_TIMEOUT_MS = 700;
    private static final int MAX_PACKETS_PER_COMMAND = 32;
    private static final int MAX_PACKET_LENGTH = 1 << 20;

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final int readTimeoutMs;
    private int requestId = 0x5A3C;

    private RconClient(Socket socket, int readTimeoutMs) throws IOException {
        this.socket = socket;
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
        this.readTimeoutMs = readTimeoutMs;
    }

    /** 建立连接并完成认证；失败时抛出 IOException，绝不遗留半开连接 */
    public static RconClient connect(String host, int port, int connectTimeoutMs,
                                     int readTimeoutMs, String password) throws IOException {
        if (password == null || password.isEmpty()) {
            throw new IOException("RCON 密码为空（检查 bot.mc.rcon-password 或 server.properties）");
        }
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            s.setSoTimeout(readTimeoutMs);
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            RconClient client = new RconClient(s, readTimeoutMs);
            if (!client.authenticate(password)) {
                client.close();
                throw new IOException("RCON 认证失败：密码错误，或 server.properties 未开启 enable-rcon");
            }
            return client;
        } catch (IOException e) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
            throw e;
        }
    }

    private boolean authenticate(String password) throws IOException {
        int authId = nextId();
        send(authId, SERVERDATA_AUTH, password);
        // Minecraft 认证成功后通常先回一个空的 RESPONSE_VALUE，再回 AUTH_RESPONSE；
        // 密码错误则只回一个 id=-1 的 AUTH_RESPONSE。循环兼容两种顺序。
        for (int i = 0; i < 3; i++) {
            Packet p = readPacket(readTimeoutMs);
            if (p == null) {
                break;
            }
            if (p.type == SERVERDATA_AUTH_RESPONSE) {
                return p.id == authId;
            }
        }
        return false;
    }

    /**
     * 执行一条控制台命令并返回合并后的输出。
     * 注意：stop 会让服务端关闭连接，此时返回空串且不抛异常（由调用方靠端口探测判定）。
     */
    public String command(String cmd) throws IOException {
        if (cmd == null) {
            throw new IllegalArgumentException("命令为空");
        }
        int id = nextId();
        send(id, SERVERDATA_EXECCOMMAND, sanitize(cmd));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < MAX_PACKETS_PER_COMMAND; i++) {
            // 首包用完整读超时：save-all flush 等命令在 Forge 主线程执行，回包可能延迟数秒；
            // 后续分片才用短超时判定"读完了"。
            int timeout = (i == 0) ? readTimeoutMs : INTER_PACKET_TIMEOUT_MS;
            Packet p = readPacket(timeout);
            if (p == null) {
                break;
            }
            if (p.type == SERVERDATA_RESPONSE_VALUE && p.id == id) {
                sb.append(p.body);
            }
        }
        return sb.toString();
    }

    /** 同一连接上顺序执行多条命令，供 backup 这类需要 save-off ... save-on 的流程使用 */
    public String[] commandBatch(String... cmds) throws IOException {
        String[] results = new String[cmds.length];
        for (int i = 0; i < cmds.length; i++) {
            results[i] = command(cmds[i]);
        }
        return results;
    }

    /** 去掉换行/NUL，防止一条 RCON 报文里夹带多条命令 */
    private static String sanitize(String cmd) {
        return cmd.replace("\r", " ").replace("\n", " ").replace("\0", "").trim();
    }

    private synchronized int nextId() {
        requestId++;
        if (requestId == Integer.MAX_VALUE || requestId == -1) {
            requestId = 1;
        }
        return requestId;
    }

    private void send(int id, int type, String body) throws IOException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        int length = 4 + 4 + payload.length + 2;
        ByteBuffer buf = ByteBuffer.allocate(4 + length).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(length);
        buf.putInt(id);
        buf.putInt(type);
        buf.put(payload);
        buf.put((byte) 0);
        buf.put((byte) 0);
        out.write(buf.array());
        out.flush();
    }

    /** 读取一个响应包；超时或连接关闭返回 null */
    private Packet readPacket(int timeoutMs) throws IOException {
        try {
            socket.setSoTimeout(timeoutMs);
            byte[] head = readFully(4);
            if (head == null) {
                return null;
            }
            int length = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (length < 10 || length > MAX_PACKET_LENGTH) {
                throw new IOException("非法 RCON 包长度: " + length);
            }
            byte[] data = readFully(length);
            if (data == null) {
                return null;
            }
            ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            int id = b.getInt();
            int type = b.getInt();
            byte[] rest = new byte[length - 8];
            b.get(rest);
            int end = rest.length;
            while (end > 0 && rest[end - 1] == 0) {
                end--;
            }
            return new Packet(id, type, new String(rest, 0, end, StandardCharsets.UTF_8));
        } catch (SocketTimeoutException e) {
            return null;
        }
    }

    /** 精确读满 n 字节；超时/EOF 返回 null */
    private byte[] readFully(int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            try {
                int r = in.read(buf, off, n - off);
                if (r < 0) {
                    return null;
                }
                off += r;
            } catch (SocketTimeoutException e) {
                return null;
            }
        }
        return buf;
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (Exception ignored) {
        }
    }

    private static final class Packet {
        final int id;
        final int type;
        final String body;

        Packet(int id, int type, String body) {
            this.id = id;
            this.type = type;
            this.body = body;
        }
    }
}
