package com.bot.jone.handler;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.bot.jone.client.OneBotApiClient;
import com.bot.jone.config.ImagesConfig;
import com.bot.jone.ioutils.ImageCompressor;
import com.bot.jone.ioutils.ImageDownloader;
import com.bot.jone.ioutils.MemeManager;
import com.bot.jone.model.OneBotEvent;
import com.bot.jone.permission.PermissionService;
import com.bot.jone.service.AnimeImageService;
import com.bot.jone.ai.AiService;
import com.bot.jone.ai.AiConfig;
import com.bot.jone.ai.LongTermMemoryManager;
import com.bot.jone.ai.model.UserMemory;
import com.bot.jone.config.CommandConfig;
import com.bot.jone.config.GalleryConfig;
import com.bot.jone.service.GalleryService;
import com.bot.jone.mc.McService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import javax.websocket.Session;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

@Component
@Slf4j
public class CommandHandler {
    
    @Autowired
    private OneBotApiClient apiClient;

    @Autowired
    private ForwardMessageResolver forwardResolver;
    
    @Autowired
    private MemeManager memeManager;
    
    @Autowired
    private ImageDownloader imageDownloader;
    
    @Autowired
    private MessageCacheManager messageCacheManager;
    
    @Autowired
    private PermissionService permissionService;

    @Autowired
    private ImagesConfig imagesConfig;

    @Autowired
    private ImageCompressor imageCompressor;

    @Autowired
    private com.bot.jone.status.StatusConfig statusConfig;

    @Autowired
    private AiService aiService;

    @Autowired
    private AiConfig aiConfig;

    @Autowired
    private com.bot.jone.ai.VisionConfig visionConfig;

    @Autowired
    private com.bot.jone.ai.ConversationManager conversationManager;

    @Autowired
    private LongTermMemoryManager longTermMemoryManager;

    @Autowired
    private CommandConfig commandConfig;

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private GalleryService galleryService;

    @Autowired
    private GalleryConfig galleryConfig;

    @Autowired
    private com.bot.jone.sekai.SekaiService sekaiService;

    @Autowired
    private com.bot.jone.status.StatusImageRenderer statusImageRenderer;

    @Autowired
    private com.bot.jone.status.SystemStatusCollector statusCollector;

    @Autowired
    private McService mcService;

    private final Random random = new Random();

    public void handle(OneBotEvent event, Session session) {
        // 提取消息内容（支持多种类型）
        // trim 用于消除引用/at 段被跳过后的前导空格，避免前缀校验误判
        log.info("调试日志：{}",event);
        String content = extractMessageContent(event.getMessage()).trim();
        //打印聊天日志
        log.info("[{}]{}/{}:{}", event.getGroupId(), event.getUserId(), event.getSender().getNickname(), content);
        
        // 私聊没有 @机器人 概念，每条消息默认就是发给 bot 的：
        // 带命令前缀的走命令逻辑，其余一律当 AI 提问触发对话。
        boolean isPrivate = !"group".equals(event.getMessageType());
        if (isPrivate) {
            if (!commandConfig.hasPrefix(content)) {
                if (aiConfig.isEnabled() || (visionConfig.isEnabled() && hasImageSegment(event.getMessage()))) {
                    List<String> imageRefs = new ArrayList<>();
                    String question = buildAiQuestion(event, session, imageRefs);
                    handleAiChat(event, session, question, imageRefs);
                }
                return;
            }
            // 带命令前缀 → 落到下方命令分支处理
        } else {
            // 群聊：优先处理 @机器人（AI聊天，不需要命令前缀）
            if (isAtBot(event)) {
                if (!aiConfig.isEnabled() && !(visionConfig.isEnabled() && hasImageSegment(event.getMessage()))) {
                    return;
                }
                List<String> imageRefs = new ArrayList<>();
                String question = buildAiQuestion(event, session, imageRefs);
                handleAiChat(event, session, question, imageRefs);
                return;
            }
        }

        // 所有命令必须以配置的前缀开头
        if (!commandConfig.hasPrefix(content)) {
            return;
        }

        // 去掉前缀，得到命令体（可能含参数）
        String commandBody = commandConfig.stripPrefix(content);

        // 基于别名匹配命令
        if (commandConfig.matches(commandBody, "测试")) {
            handleTest(event, session);
        } else if (commandConfig.matches(commandBody, "戳一戳")) {
            handlePokeCommand(event, session);
        } else if (commandConfig.matches(commandBody, "偷一下")) {
            // 提取分类参数：去掉命令名后的部分
            String params = extractParams(commandBody, "偷一下");
            String[] categoryParams = extractCategoryParams(params);
            handleStealMeme(event, session, categoryParams[0], Boolean.parseBoolean(categoryParams[1]));
        } else if (isRandomImageCommand(commandBody)) {
            // 随机图特殊处理：格式为 {prefix}[随机|别名]{关键词}图
            Integer headLen = resolveRandomHead(commandBody);
            String keyword = commandBody.substring(headLen, commandBody.length() - 1).trim();
            handleRandomImageCommand(event, session, keyword);
        } else if (commandConfig.matches(commandBody, "enable")) {
            String params = extractParams(commandBody, "enable");
            handleToggleAi(event, session, commandConfig.getPrefix() + "enable " + params);
        } else if (commandConfig.matches(commandBody, "reset")) {
            handleResetConversation(event, session);
        } else if (commandConfig.matches(commandBody, "history")) {
            handleShowHistory(event, session);
        } else if (commandConfig.matches(commandBody, "summary")) {
            handleSummary(event, session);
        } else if (commandConfig.matches(commandBody, "profile")) {
            String params = extractParams(commandBody, "profile");
            handleProfile(event, session, commandConfig.getPrefix() + "profile " + params);
        } else if (commandConfig.matches(commandBody, "clear-memory")) {
            String params = extractParams(commandBody, "clear-memory");
            handleClearMemory(event, session, commandConfig.getPrefix() + "clear-memory " + params);
        } else if (commandConfig.matches(commandBody, "categories")) {
            handleCategories(event, session);
        } else if (commandConfig.matches(commandBody, "look")) {
            handleLook(event, session, commandBody);
        } else if (commandConfig.matches(commandBody, "ickb30")) {
            handleB30(event, session, extractParams(commandBody, "ickb30").trim());
        } else if (commandConfig.matches(commandBody, "状态")) {
            handleStatus(event, session);
        } else if (commandConfig.matches(commandBody, "mc")) {
            handleMc(event, session, extractParams(commandBody, "mc"));
        }
    }

    /**
     * MC 服管命令组 /mc <子命令> [参数]。
     * 实际逻辑（RCON、鉴权、重启、备份、诊断文本）全部在 com.bot.jone.mc 包内，
     * 这里只负责把 OneBot 发送能力包装成回调注入。
     */
    private void handleMc(OneBotEvent event, Session session, String params) {
        String msgType = event.getMessageType();
        Long targetId = "group".equals(msgType) ? event.getGroupId() : event.getUserId();
        Long groupId = "group".equals(msgType) ? event.getGroupId() : null;
        log.info("[MC] handleMc enter params={} msgType={} target={} session={} open={}",
                params, msgType, targetId,
                session == null ? "null" : session.getId(), session != null && session.isOpen());
        try {
            mcService.handle(event.getUserId(), groupId, params, text -> {
                log.info("[MC] reply len={} open={}", text == null ? -1 : text.length(),
                        session != null && session.isOpen());
                apiClient.sendText(session, msgType, targetId, text);
                log.info("[MC] reply sent");
            }, (filePath, displayName) -> apiClient.sendFile(session, msgType, targetId, filePath, displayName));
            log.info("[MC] handleMc done");
        } catch (Throwable t) {
            // Error 不会被上层的 catch(Exception) 捕获，会被 FutureTask 静默吞掉，
            // 表现为「命令已收到但群里完全没反应且日志无异常」。
            log.error("[MC] 命令处理异常(Throwable)", t);
            apiClient.sendText(session, msgType, targetId,
                    "MC 命令处理异常：" + t);
        }
    }

    /**
     * 从命令体中提取参数（去掉命令名部分）
     * @param commandBody 去掉前缀后的命令体
     * @param commandName 命令名
     * @return 命令名后面的参数部分（已 trim）
     */
    private String extractParams(String commandBody, String commandName) {
        for (String name : commandConfig.getMatchNames(commandName)) {
            if (commandBody.startsWith(name + " ")) {
                return commandBody.substring(name.length() + 1).trim();
            }
            if (commandBody.equals(name)) {
                return "";
            }
        }
        return "";
    }

    /**
     * 处理测试命令
     */
    private void handleTest(OneBotEvent event, Session session) {
        if ("group".equals(event.getMessageType())) {
            apiClient.sendText(session, "group", event.getGroupId(), "你好呀！我是测试用的 Bot");
        } else {
            apiClient.sendText(session, "private", event.getUserId(), "你好呀！我是测试用的 Bot");
        }
    }

    /**
     * 检查是否是随机图命令。
     * 支持两种形式：
     *   1) {prefix}随机{关键词}图      （默认/中文形式）
     *   2) {prefix}{别名}{关键词}图    （例如别名 random 时：/random猫猫图）
     * 关键词为「开头词」与结尾「图」之间的部分。
     */
    private boolean isRandomImageCommand(String commandBody) {
        return resolveRandomHead(commandBody) != null;
    }

    /**
     * 解析随机图命令的开头词（固定 "随机" 或该命令的任意别名），
     * 返回匹配到的开头词长度（用于截取关键词）；不是随机图命令则返回 null。
     */
    private Integer resolveRandomHead(String commandBody) {
        if (commandBody == null || !commandBody.endsWith("图")) {
            return null;
        }
        // 候选开头词：固定的 "随机" + 该命令配置的所有别名
        java.util.List<String> heads = new java.util.ArrayList<>();
        heads.add("随机");
        for (String alias : commandConfig.getMatchNames("随机图")) {
            // 命令名本身 "随机图" 含结尾的"图"，不是合法的开头词，跳过
            if (!"随机图".equals(alias)) {
                heads.add(alias);
            }
        }
        for (String h : heads) {
            // 至少保留 1 个结尾的"图"，开头词之后允许 0 个或多个关键词字符
            if (commandBody.startsWith(h) && commandBody.length() >= h.length() + 1) {
                return h.length();
            }
        }
        return null;
    }

    /**
     * 处理查看分类列表命令
     * 格式: {prefix}categories
     */
    private void handleCategories(OneBotEvent event, Session session) {
        Long targetId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
        
        java.util.Map<String, java.util.List<java.io.File>> cache = memeManager.getMemeCache();
        
        if (cache.isEmpty()) {
            apiClient.sendText(session, event.getMessageType(), targetId, "暂无图片分类");
            return;
        }
        
        StringBuilder msg = new StringBuilder("图片分类列表：\n");
        int total = 0;
        for (java.util.Map.Entry<String, java.util.List<java.io.File>> entry : cache.entrySet()) {
            int count = entry.getValue().size();
            msg.append("• ").append(entry.getKey()).append("（").append(count).append("张）\n");
            total += count;
        }
        msg.append("共 ").append(cache.size()).append(" 个分类，").append(total).append(" 张图片");
        
        apiClient.sendText(session, event.getMessageType(), targetId, msg.toString());
        log.info("[分类列表] 用户 {} 查看了分类列表", event.getUserId());
    }

    /**
     * 画廊命令（统一入口）：/look &lt;分类&gt; [-p 页码] [-n 图片编号（文件名数字）]
     *  - 分类必填（如 memes / pjsk）
     *  - 默认发送第 1 页的画廊 web 截图（本地 Chromium 渲染）
     *  - -p 2 指定第 2 页截图；支持负数查倒数页（-1 = 最后一页）
     *  - -n 5 发送该分类下按文件名排序的第 5 张原图
     * 截图异步生成，避免阻塞 WS 线程；单图直接同步发送。
     */
    private void handleLook(OneBotEvent event, Session session, String commandBody) {
        String msgType = event.getMessageType();
        Long targetId = "group".equals(msgType) ? event.getGroupId() : event.getUserId();
        String prefix = commandConfig.getPrefix();

        if (!galleryConfig.isEnabled()) {
            apiClient.sendText(session, msgType, targetId, "画廊功能未启用");
            return;
        }

        String params = extractParams(commandBody, "look").trim();
        String[] tokens = params.isEmpty() ? new String[0] : params.split("\\s+");

        if (tokens.length == 0) {
            apiClient.sendText(session, msgType, targetId,
                    "用法：" + prefix + "look <分类> [-p 页码] [-n 图片编号]\n" +
                    "例：" + prefix + "look memes 发第1页截图，" + prefix + "look memes -n 5 发编号为5的原图\n" +
                    "可用 " + prefix + "categories 查看分类");
            return;
        }

        String category = tokens[0];
        Integer pageArg = null;   // -p 页码
        Integer indexArg = null;  // -n 图片编号（文件名数字）

        // 解析 -p / -n（支持 -p2 与 -p 2 两种写法）
        for (int i = 1; i < tokens.length; i++) {
            String t = tokens[i].toLowerCase();
            if (t.equals("-p") || t.equals("-n")) {
                if (i + 1 >= tokens.length) {
                    apiClient.sendText(session, msgType, targetId, "参数 " + t + " 后需要跟数字");
                    return;
                }
                int v = parseGalleryInt(tokens[++i]);
                if (v == Integer.MIN_VALUE) {
                    apiClient.sendText(session, msgType, targetId, "参数 " + t + " 必须是数字");
                    return;
                }
                if (t.equals("-p")) pageArg = v; else indexArg = v;
            } else if (t.startsWith("-p") && t.length() > 2) {
                int v = parseGalleryInt(t.substring(2));
                if (v == Integer.MIN_VALUE) {
                    apiClient.sendText(session, msgType, targetId, "页码必须是数字");
                    return;
                }
                pageArg = v;
            } else if (t.startsWith("-n") && t.length() > 2) {
                int v = parseGalleryInt(t.substring(2));
                if (v == Integer.MIN_VALUE) {
                    apiClient.sendText(session, msgType, targetId, "图片序号必须是数字");
                    return;
                }
                indexArg = v;
            }
        }

        if (pageArg != null && indexArg != null) {
            apiClient.sendText(session, msgType, targetId, "-p（页码）和 -n（单图序号）不能同时使用");
            return;
        }

        File dir = new File(imagesConfig.getRootDir(), category);
        if (!dir.isDirectory()) {
            apiClient.sendText(session, msgType, targetId, "分类 [" + category + "] 不存在（可用 " + prefix + "categories 查看）");
            return;
        }
        // 与 GalleryService.generatePage 保持同一排序（按文件名数字值），保证 -n 编号和截图编号一致
        File[] imgs = dir.listFiles((d, n) -> isGalleryImage(n));
        if (imgs == null || imgs.length == 0) {
            apiClient.sendText(session, msgType, targetId, "分类 [" + category + "] 里没有图片");
            return;
        }
        java.util.Arrays.sort(imgs, GalleryService.NUMERIC_NAME_COMPARATOR);

        // ---------- -n：发文件名编号为 N 的原图（如 1.gif → -n 1）----------
        if (indexArg != null) {
            File target = findImageByNumber(imgs, indexArg);
            if (target == null) {
                // 非数字命名的分类（如 auto_msg_*）按排序位置兜底
                if (indexArg >= 1 && indexArg <= imgs.length) {
                    target = imgs[indexArg - 1];
                }
            }
            if (target == null) {
                apiClient.sendText(session, msgType, targetId,
                        "分类 [" + category + "] 里没有编号为 " + indexArg + " 的图片");
                return;
            }
            sendSingleGalleryImage(session, msgType, targetId, target);
            return;
        }

        // ---------- 默认 / -p：发画廊 web 截图 ----------
        int perPage = galleryConfig.getCols() * galleryConfig.getRows();
        int total = (imgs.length + perPage - 1) / perPage;
        int page = 1;
        if (pageArg != null) {
            int p = pageArg;
            if (p < 0) {
                p = total + p + 1; // 负数查倒数页：-1 -> 最后一页
            }
            if (p < 1 || p > total) {
                apiClient.sendText(session, msgType, targetId,
                        "页码超出范围，共 " + total + " 页（" + prefix + "look " + category + " -p 1 ~ " + total + "）");
                return;
            }
            page = p;
        }

        final int fPage = page;
        CompletableFuture.runAsync(() -> {
            try {
                File png = galleryService.generatePage(category, fPage);
                if (png == null || !png.exists()) {
                    apiClient.sendText(session, msgType, targetId,
                            "画廊生成失败（本地截图异常，检查 B30 渲染环境是否就绪）");
                    return;
                }
                // 以 base64 内嵌发送；客户端会在发送前重编码为受控 JPEG(q88) 缩小体积，
                // 避免超大帧冲垮跨机器 WebSocket。原图 PNG 缓存不动。
                boolean sent = apiClient.sendImageBase64(session, msgType, targetId, png);
                if (!sent) {
                    apiClient.sendText(session, msgType, targetId,
                            "画廊已生成，但图片发送超时/失败（可能是单帧过大）。可稍后重试，或调小 gallery.width / 每页张数。");
                    return;
                }
            } catch (Exception e) {
                log.error("[Gallery] 生成异常", e);
                apiClient.sendText(session, msgType, targetId, "画廊生成失败：" + e.getMessage());
            }
        });
    }

    /** 解析画廊命令里的整数参数，非法返回 Integer.MIN_VALUE 标记 */
    private static int parseGalleryInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return Integer.MIN_VALUE;
        }
    }

    /** 按编号找图：文件名（去扩展名）等于该数字即命中，如 1 ↔ 1.gif */
    private static File findImageByNumber(File[] imgs, int number) {
        String want = String.valueOf(number);
        for (File f : imgs) {
            String base = f.getName();
            int dot = base.lastIndexOf('.');
            String noExt = dot > 0 ? base.substring(0, dot) : base;
            if (noExt.equals(want)) {
                return f;
            }
        }
        return null;
    }

    /** 发送单张画廊原图：GIF/PNG/WebP/BMP 保留原格式，静态 JPG 受控压缩 */
    private void sendSingleGalleryImage(Session session, String msgType, Long targetId, File target) {
        String lower = target.getName().toLowerCase();
        boolean keepRaw = lower.endsWith(".gif") || lower.endsWith(".png")
                || lower.endsWith(".webp") || lower.endsWith(".bmp");
        boolean sent = keepRaw
                ? apiClient.sendImageBase64Raw(session, msgType, targetId, target)
                : apiClient.sendImageBase64(session, msgType, targetId, target);
        if (!sent) {
            apiClient.sendText(session, msgType, targetId, "图片发送超时/失败（可能是单帧过大）");
        }
    }

    /**
     * 处理 pjsk B30 查询 / 绑定命令。
     *   /ickb30                          查主账号（默认 jp 服）
     *   /ickb30 u2                        查第 2 个账号
     *   /ickb30 cn                        查 cn 服
     *   /ickb30 bind <游戏ID> [region] [main]  绑定
     */
    private void handleB30(OneBotEvent event, Session session, String params) {
        String msgType = event.getMessageType();
        Long targetId = "group".equals(msgType) ? event.getGroupId() : event.getUserId();

        String[] tokens = params.isEmpty() ? new String[0] : params.split("\\s+");
        if (tokens.length > 0 && "bind".equalsIgnoreCase(tokens[0])) {
            handleB30Bind(event, session, targetId, msgType, tokens);
            return;
        }

        String region = "jp";
        int slot = 0;
        for (String t : tokens) {
            if (t.length() > 1 && t.charAt(0) == 'u' && Character.isDigit(t.charAt(1))) {
                slot = Integer.parseInt(t.substring(1)) - 1;
            } else if (Set.of("jp", "cn", "en", "tw", "kr").contains(t.toLowerCase())) {
                region = t.toLowerCase();
            }
        }

        final String fRegion = region;
        final int fSlot = slot;
        CompletableFuture.runAsync(() -> {
            try {
                byte[] png = sekaiService.makeB30Image(event.getUserId(), fRegion, fSlot);
                if (png == null || png.length == 0) {
                    apiClient.sendText(session, msgType, targetId,
                            "B30 图片生成失败（数据源 / 定数表 / 本地渲染异常）");
                    return;
                }
                File tmp = new File(imagesConfig.getTempDir(),
                        "b30_" + event.getUserId() + "_" + System.currentTimeMillis() + ".png");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(png);
                }
                boolean sent = apiClient.sendImageBase64(session, msgType, targetId, tmp);
                if (!sent) {
                    apiClient.sendText(session, msgType, targetId, "B30 图片发送超时/失败（可能是单帧过大）");
                }
            } catch (Exception e) {
                log.error("[B30] 生成异常", e);
                apiClient.sendText(session, msgType, targetId, "B30 生成失败：" + e.getMessage());
            }
        });
    }

    private void handleB30Bind(OneBotEvent event, Session session, Long targetId, String msgType, String[] tokens) {
        Long gameUid = null;
        String region = "jp";
        boolean main = false;
        for (int i = 1; i < tokens.length; i++) {
            String t = tokens[i];
            if (Set.of("jp", "cn", "en", "tw", "kr").contains(t.toLowerCase())) {
                region = t.toLowerCase();
            } else if ("main".equalsIgnoreCase(t)) {
                main = true;
            } else {
                try { gameUid = Long.parseLong(t); } catch (NumberFormatException ignored) {}
            }
        }
        if (gameUid == null) {
            apiClient.sendText(session, msgType, targetId,
                    "用法：" + commandConfig.getPrefix() + "ickb30 bind <游戏ID> [region] [main]");
            return;
        }
        sekaiService.bind(event.getUserId(), region, 0, gameUid, main);
        apiClient.sendText(session, msgType, targetId,
                "已绑定 " + region + " 服游戏ID " + gameUid + (main ? "（主账号）" : ""));
    }

    /**
     * 处理状态面板命令 /状态（别名 status，公开）。
     * 实时采集本机 CPU/内存/系统版本 + OneBot get_version_info 的 NapCat/QQ 版本，
     * 渲染浅色状态图后发出。渲染走异步线程（chromium 截图耗时数秒，勿卡消息线程）。
     */
    private void handleStatus(OneBotEvent event, Session session) {
        String msgType = event.getMessageType();
        Long targetId = "group".equals(msgType) ? event.getGroupId() : event.getUserId();
        CompletableFuture.runAsync(() -> {
            try {
                Map<String, String> data = statusCollector.collect();
                JSONObject v = apiClient.getVersionInfo(session);
                if (v != null) {
                    JSONObject vd = v.getJSONObject("data");
                    if (vd == null) vd = v;
                    log.info("[Status] get_version_info 实际返回字段: {}", vd.keySet());
                }
                data.put("NAPCAT_VERSION", versionField(v, "app_version"));
                // QQ(客户端/NTQQ) 版本：标准 get_version_info 仅含 app_name/app_version/protocol_version，
                // 不含 QQ 客户端版本。真正的 QQ 版本来自 NapCat WebUI 后端 GET /api/QQVersion（同一份数据源，
                // 你 WebUI 截图里也显示「QQ 版本 unknown」，即 proot 下读不到本地 QQ 安装）。
                // 解析顺序：① 配置了 NapCat WebUI 地址则优先拉取；② 否则试 OneBot 扩展字段；③ 再降级到手动配置；④ unknown。
                String qqVersion = resolveQqVersion(v);
                data.put("QQ_VERSION", qqVersion);
                log.info("[Status] QQ 版本解析结果: {} (WebUI={}, token配置={})", qqVersion,
                        statusConfig.getNapcatWebuiUrl(),
                        (statusConfig.getNapcatWebuiToken() != null
                                && !statusConfig.getNapcatWebuiToken().isBlank()) ? "已配置" : "空");

                // 左上角机器人身份：get_login_info（user_id/nickname）+ QQ 头像接口
                JSONObject login = apiClient.getLoginInfo(session);
                JSONObject loginData = login != null && login.getJSONObject("data") != null
                        ? login.getJSONObject("data") : login;
                Long botId = loginData != null ? loginData.getLong("user_id") : null;
                if (botId == null) botId = event.getSelfId();       // 事件自带的 self_id 兜底
                String botName = loginData != null ? loginData.getString("nickname") : null;
                data.put("BOT_ID", botId != null ? String.valueOf(botId) : "unknown");
                data.put("BOT_NAME", botName != null && !botName.isBlank() ? botName : "unknown");
                if (botId != null) {
                    // QQ 官方头像接口：直连（NO_PROXY）避免被本地未就绪的代理卡住；
                    // 依次尝试多个 qlogo 镜像，任一成功即采用；全部失败由渲染器回退 SVG 占位图。
                    byte[] avatar = null;
                    for (String host : new String[]{"q1", "q2", "q4"}) {
                        avatar = imageDownloader.downloadImage(
                                "https://" + host + ".qlogo.cn/g?b=qq&nk=" + botId + "&s=100",
                                java.net.Proxy.NO_PROXY);
                        if (avatar != null && avatar.length > 0) break;
                    }
                    if (avatar != null && avatar.length > 0) {
                        data.put("AVATAR_B64", Base64.getEncoder().encodeToString(avatar));
                    } else {
                        log.warn("[Status] 头像下载失败，botId={}，使用占位图", botId);
                    }
                }

                byte[] png = statusImageRenderer.render(data);
                File tmp = new File(imagesConfig.getTempDir(),
                        "status_" + System.currentTimeMillis() + ".png");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(png);
                }
                boolean sent = apiClient.sendImageBase64(session, msgType, targetId, tmp);
                if (!sent) {
                    apiClient.sendText(session, msgType, targetId, "状态图发送超时/失败（可能是单帧过大）");
                }
            } catch (Exception e) {
                log.error("[Status] 状态面板生成异常", e);
                apiClient.sendText(session, msgType, targetId, "状态面板生成失败：" + e.getMessage());
            }
        });
    }

    /** 从 get_version_info 回包取版本字段（兼容 data 包裹层）；拿不到降级 "unknown" */
    private static String versionField(JSONObject resp, String... keys) {
        if (resp == null) return "unknown";
        JSONObject src = resp.getJSONObject("data");
        if (src == null) src = resp;
        for (String k : keys) {
            String val = src.getString(k);
            if (val != null && !val.isBlank()) return val;
        }
        return "unknown";
    }

    /**
     * 解析 QQ(客户端/NTQQ) 版本。优先级：
     * ① 配置了 NapCat WebUI 地址+token -> POST /api/auth/login 换凭证后 GET /api/base/QQVersion
     *    （与 WebUI 面板同源，最准，实测返回如 3.2.34-53644）；
     * ② 否则试 OneBot get_version_info 的扩展字段（标准协议无 QQ 版本，仅个别构建可能带）；
     * ③ 再降级到手动配置 bot.status.qq-version；④ 最终 unknown。
     */
    private String resolveQqVersion(JSONObject versionInfo) {
        String webui = statusConfig.getNapcatWebuiUrl();
        if (webui != null && !webui.isBlank()) {
            try {
                String ver = fetchNapCatQqVersion(webui, statusConfig.getNapcatWebuiToken());
                if (ver != null && !ver.isBlank() && !"unknown".equalsIgnoreCase(ver)) {
                    return ver;
                }
                log.info("[Status] NapCat WebUI QQ 版本返回: {}", ver);
            } catch (Exception e) {
                log.warn("[Status] 拉取 NapCat WebUI QQ 版本失败: {}", e.getMessage());
            }
        }
        // ② OneBot 扩展字段（个别构建带 qq_version 等）
        String viaOb = versionField(versionInfo,
                "qq_version", "qqVersion", "nt_version", "qq_version_str",
                "client_version", "qq_ver", "ntqq_version", "version");
        if (!"unknown".equals(viaOb)) return viaOb;
        // ③ 手动兜底配置
        String manual = statusConfig.getQqVersion();
        return (manual != null && !manual.isBlank()) ? manual : "unknown";
    }

    /**
     * 从 NapCat WebUI 后端取 QQ 客户端版本（两步，接口不在 OneBot 11 WS 协议内）。
     *
     * <p>① POST /api/auth/login 登录换签名凭证：
     *    body 字段是 {@code hash}，值 = SHA256(原始WebUI token + ".napcat") 的 hex；
     *    成功返回 {@code {"code":0,"data":{"Credential":"<base64 签名凭证>"}}}。
     * <p>② GET /api/base/QQVersion，带 {@code Authorization: Bearer <Credential>}：
     *    返回 {@code {"code":0,"data":"3.2.34-53644","message":"success"}}，data 即版本字符串。
     *
     * <p>凭证由 NapCat 用自己的 secretKey 做 HMAC 签名（1 小时有效），bot 端无法自行伪造，
     * 因此必须走 login 换取。全程 localhost(Proxy.NO_PROXY) 直连、3s 超时；
     * 任一步失败/非 200/code!=0/无有效 data 均返回 null 由上层降级。
     */
    private static String fetchNapCatQqVersion(String baseUrl, String token) throws Exception {
        if (token == null || token.isBlank()) return null;
        String u = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;

        // ① 登录换凭证。注意 auth 中间件只对精确路径 /auth/login 免鉴权，URL 不能带 query。
        String hash = sha256Hex(token.trim() + ".napcat");
        JSONObject loginBody = new JSONObject();
        loginBody.put("hash", hash);
        byte[] bodyBytes = loginBody.toJSONString().getBytes(StandardCharsets.UTF_8);

        HttpURLConnection login = (HttpURLConnection) new URL(u + "/api/auth/login")
                .openConnection(Proxy.NO_PROXY);
        login.setRequestMethod("POST");
        login.setDoOutput(true);
        login.setConnectTimeout(3000);
        login.setReadTimeout(3000);
        login.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        String credential;
        try {
            try (OutputStream os = login.getOutputStream()) {
                os.write(bodyBytes);
            }
            if (login.getResponseCode() != 200) return null;
            JSONObject resp = JSONObject.parseObject(readBody(login));
            Integer code = resp == null ? null : resp.getInteger("code");
            if (code == null || code != 0) return null;         // token 错误 / 需要 2FA
            JSONObject d = resp.getJSONObject("data");
            credential = d != null ? d.getString("Credential") : null;
            if (credential == null || credential.isBlank()) return null;
        } finally {
            login.disconnect();
        }

        // ② 用签名凭证查 QQ 版本
        HttpURLConnection q = (HttpURLConnection) new URL(u + "/api/base/QQVersion")
                .openConnection(Proxy.NO_PROXY);
        q.setRequestMethod("GET");
        q.setConnectTimeout(3000);
        q.setReadTimeout(3000);
        q.setRequestProperty("Authorization", "Bearer " + credential);
        try {
            if (q.getResponseCode() != 200) return null;
            JSONObject resp = JSONObject.parseObject(readBody(q));
            Integer code = resp == null ? null : resp.getInteger("code");
            if (code == null || code != 0) return null;
            String data = resp.getString("data");
            return (data != null && !data.isBlank() && !"unknown".equalsIgnoreCase(data.trim()))
                    ? data.trim() : null;
        } finally {
            q.disconnect();
        }
    }

    /** 读取 HttpURLConnection 响应体（UTF-8） */
    private static String readBody(HttpURLConnection conn) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }

    /** SHA-256 十六进制（小写） */
    private static String sha256Hex(String s) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static boolean isGalleryImage(String name) {
        int i = name.lastIndexOf('.');
        if (i < 0) {
            return false;
        }
        String ext = name.substring(i).toLowerCase();
        return Set.of(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".tiff", ".tif").contains(ext);
    }


    /**
     * 从消息数组中提取消息内容（支持多种类型）
     * @param messageArray 消息数组
     * @return 格式化的消息内容字符串
     */
    private String extractMessageContent(JSONArray messageArray) {
        if (messageArray == null || messageArray.isEmpty()) {
            return "";
        }
        
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < messageArray.size(); i++) {
            JSONObject segment = messageArray.getJSONObject(i);
            if (segment == null) continue;
            
            String type = segment.getString("type");
            JSONObject data = segment.getJSONObject("data");
            
            if (data == null) continue;
            
            switch (type) {
                case "reply":
                    // 引用消息：仅携带被引用消息的 id，不纳入命令文本，
                    // 否则开头会出现 "[reply]" 导致命令前缀校验失败、整条命令被忽略
                    break;

                case "text":
                    // 文本消息
                    sb.append(data.getString("text"));
                    break;
                    
                case "image":
                    // 图片消息：不纳入命令文本（否则 "[图片]url" 会挡住命令前缀校验）。
                    // 图片 URL 由 handleStealMeme 通过 extractImageUrl(event.getMessage())
                    // 单独读取，与命令文本解析互不干扰。
                    break;
                    
                case "face":
                    // QQ表情
                    Integer faceId = data.getInteger("id");
                    sb.append("[表情:").append(faceId).append("]");
                    break;
                    
                case "at":
                    // @某人：仅作为元数据（如回复群友时自动带上 @群员），
                    // 不纳入命令文本，否则开头会出现 "[@qq]" 导致命令前缀校验失败、整条命令被忽略。
                    // 被 @ 的群员身份由事件本身携带，不影响命令解析。
                    break;
                    
                case "record":
                    // 语音
                    sb.append("[语音]");
                    break;
                    
                case "video":
                    // 视频
                    sb.append("[视频]");
                    break;
                    
                case "share":
                    // 分享链接
                    String title = data.getString("title");
                    sb.append("[分享:").append(title != null ? title : "链接").append("]");
                    break;
                    
                default:
                    // 其他类型，记录类型名
                    sb.append("[").append(type).append("]");
                    break;
            }
        }
        return sb.toString();
    }
    
    /**
     * 处理戳一戳命令
     */
    private void handlePokeCommand(OneBotEvent event, Session session) {
        if (!"group".equals(event.getMessageType())) {
            apiClient.sendText(session, "private", event.getUserId(), "戳一戳仅支持群聊使用");
            return;
        }
        
        Long groupId = event.getGroupId();
        Long userId = event.getUserId(); // 戳发消息的人
        
        // 通过 WebSocket 发送 action 执行戳一戳
        apiClient.groupPoke(session, groupId, userId);
        
        // 可选：发送确认消息
        // apiClient.sendText(session, "group", groupId, "已戳 " + event.getSender().getNickname());
    }

    /**
     * 构造 @机器人 后的 AI 提问内容：提取 @bot 之后的文本，并把其中的合并转发段
     * 递归展平为可读文本（支持多层嵌套转发）。此外，若消息"引用/回复"了某条消息，
     * 会先把被引用消息的内容（含其中的合并转发）取回并作为上下文前置，
     * 这样 AI 才能看到被引用的转发/文本，而不是只收到一句"总结一下这条转发消息"。
     *
     * <p>仅在此 @bot 路径触发 get_forward_msg / get_msg，避免对每条普通消息都发 API 调用（防滥用）。
     * 未 @bot 之前的内容不纳入提问；reply 段则在判定 @bot 之前优先取回，保证引用上下文不丢失。</p>
     *
     * @param event   事件对象
     * @param session WebSocket 会话（供解析器调用 get_forward_msg / get_msg）
     * @return 提问文本（已 trim）
     */
    private String buildAiQuestion(OneBotEvent event, Session session) {
        return buildAiQuestion(event, session, null);
    }

    /** 与旧版同逻辑，额外把顶层/转发/引用中的图片引用按出现顺序收集到 imageRefs。 */
    private String buildAiQuestion(OneBotEvent event, Session session, List<String> imageRefs) {
        JSONArray messageArray = event.getMessage();
        if (messageArray == null || messageArray.isEmpty()) {
            return "";
        }

        Long selfId = event.getSelfId();
        StringBuilder sb = new StringBuilder();
        StringBuilder replyCtx = new StringBuilder();
        // 私聊没有 @bot 段，整条消息即提问；群聊需命中 @bot 后内容才纳入
        boolean foundAtBot = !"group".equals(event.getMessageType());

        for (int i = 0; i < messageArray.size(); i++) {
            JSONObject segment = messageArray.getJSONObject(i);
            if (segment == null) continue;

            String type = segment.getString("type");
            JSONObject data = segment.getJSONObject("data");

            // 引用/回复消息：无论是否 @bot，先把被引用内容取回作为上下文前置。
            // 通常 reply 段位于消息最前，故在 foundAtBot 判定之前处理，避免被 continue 跳过。
            if ("reply".equals(type) && data != null) {
                Integer repliedId = data.getInteger("id");
                if (repliedId != null) {
                    String ctx = resolveReplyContext(repliedId, session, imageRefs);
                    if (!ctx.isEmpty()) {
                        replyCtx.append("【被引用的消息】\n").append(ctx).append("\n【/被引用的消息】\n");
                    }
                }
                continue;
            }

            // 命中 @机器人：标记，后续内容才纳入提问
            if ("at".equals(type) && data != null) {
                Long atUserId = data.getLong("qq");
                if (atUserId != null && selfId != null && atUserId.equals(selfId)) {
                    foundAtBot = true;
                }
                continue;
            }

            if (!foundAtBot) {
                continue;
            }

            if ("text".equals(type) && data != null) {
                String content = data.getString("text");
                if (content != null) {
                    sb.append(content);
                }
            } else if ("forward".equals(type) && data != null) {
                // 合并转发：递归展平（含嵌套转发），让 AI 真正"读得到"转发内容
                String id = data.getString("id");
                if (forwardResolver != null) {
                    sb.append(forwardResolver.resolveForward(id, session, imageRefs));
                } else {
                    sb.append("[合并转发]");
                }
            } else if ("image".equals(type)) {
                appendImageRef(data, imageRefs, sb);
            }
        }

        String question = sb.toString().trim();
        if (replyCtx.length() > 0) {
            // 引用内容前置：先给 AI 看被引用的消息，再给用户的指令
            return (replyCtx.toString() + question).trim();
        }
        return question;
    }

    /**
     * 取回"被引用消息"的可读内容（含其中的合并转发），失败时返回空串（绝不抛异常）。
     * 优先查本地缓存（仅含图片消息），未命中再走 get_msg API；回包的 data.message
     * 再交给 ForwardMessageResolver 统一展平（文本/图片/嵌套 forward 等）。
     *
     * @param repliedId 被引用消息 id（reply 段的 data.id）
     * @param session   WebSocket 会话（供 get_msg / 递归展平 forward 调用）
     * @return 可读文本（已 trim），无内容或失败时为空串
     */
    private String resolveReplyContext(Integer repliedId, Session session) {
        return resolveReplyContext(repliedId, session, null);
    }

    private String resolveReplyContext(Integer repliedId, Session session, List<String> imageRefs) {
        JSONObject msgResp = null;

        // 1) 本地缓存快路（缓存只存图片消息；纯转发一般不在缓存，但零网络开销，聊胜于无）
        JSONObject cached = messageCacheManager.getCachedMessage(repliedId);
        if (cached != null) {
            JSONArray cachedMsg = cached.getJSONArray("message");
            if (cachedMsg != null) {
                msgResp = new JSONObject();
                JSONObject d = new JSONObject();
                d.put("message", cachedMsg);
                msgResp.put("data", d);
            }
        }

        // 2) 未命中缓存：同步 get_msg 取回（注意 message_id 可能已超出缓存或从未被缓存）
        if (msgResp == null) {
            msgResp = apiClient.getMsg(session, repliedId);
        }
        if (msgResp == null) {
            log.warn("[引用] get_msg 失败或未返回, message_id={}", repliedId);
            return "";
        }

        JSONObject data = msgResp.getJSONObject("data");
        if (data == null) return "";
        JSONArray msg = data.getJSONArray("message");
        if (msg == null) return "";

        // 3) 统一展平（被引用消息本身可能就是合并转发，或正文中再嵌套转发）
        String resolved = forwardResolver.resolveSegments(msg, session, imageRefs);
        return resolved == null ? "" : resolved.trim();
    }

    /**
     * 处理 AI 聊天：有图且视觉模型启用时走识图，否则保持原文本模型路径。
     * 识图失败会自动降级回文本模型，不会因为视觉 API 抽风就沉默。
     *
     * @param imageRefs 从顶层消息/合并转发/引用消息中收集到的图片引用（url 或 file）
     */
    private void handleAiChat(OneBotEvent event, Session session, String question, List<String> imageRefs) {
        Long sessionId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
        Long targetId = sessionId;
        String speaker = resolveSpeaker(event);

        List<String> dataUrls = null;
        if (visionConfig.isEnabled() && imageRefs != null && !imageRefs.isEmpty()) {
            dataUrls = toVisionDataUrls(imageRefs, session);
        }

        String reply = null;
        if (dataUrls != null && !dataUrls.isEmpty()) {
            // 纯图片没有文字时给一个默认问句，否则 handleAiChat 会在空问题处直接返回 "..."
            String visualQuestion = (question == null || question.trim().isEmpty())
                    ? "看看这张图片，说说内容" : question;
            reply = aiService.chatWithImages(sessionId, event.getMessageType(), event.getUserId(),
                    visualQuestion, speaker, dataUrls);
        }

        if (reply == null || reply.isEmpty()) {
            if (question == null || question.trim().isEmpty()) {
                apiClient.sendText(session, event.getMessageType(),
                    "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId(),
                    "...");
                return;
            }
            reply = aiService.chat(sessionId, event.getMessageType(), event.getUserId(), question, speaker);
        }

        if (reply != null && !reply.isEmpty()) {
            sendAiReply(session, event.getMessageType(), targetId, reply);
        } else {
            apiClient.sendText(session, event.getMessageType(), targetId, "AI暂时没有回复，请稍后再试~");
        }
    }

    /**
     * 把消息里的图片引用转成视觉模型可直接吃的 data URL。
     * 下载优先级：base64:// 直解 → data.url HTTP 下载 → get_image API 回退。
     * 按 file 去重、按 vision.max-images 截断，单张下载大小沿用 images.download.max-size-mb。
     */
    private List<String> toVisionDataUrls(List<String> refs, Session session) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int max = Math.max(1, visionConfig.getMaxImages());
        for (String ref : refs) {
            if (out.size() >= max) break;
            if (ref == null || ref.isEmpty() || !seen.add(ref)) continue;
            byte[] bytes = null;
            String extFromUrl = null;
            try {
                if (ref.startsWith("base64://")) {
                    bytes = Base64.getDecoder().decode(ref.substring("base64://".length()));
                } else if (ref.startsWith("http://") || ref.startsWith("https://")) {
                    extFromUrl = imageDownloader.extractExtension(ref);
                    bytes = imageDownloader.downloadImage(ref);
                }
                if ((bytes == null || bytes.length == 0) && session != null) {
                    JSONObject resp = apiClient.getImage(session, ref);
                    JSONObject d = resp == null ? null : resp.getJSONObject("data");
                    String f = d == null ? null : d.getString("file");
                    if (f != null && f.startsWith("base64://")) {
                        bytes = Base64.getDecoder().decode(f.substring("base64://".length()));
                    }
                }
                if (bytes == null || bytes.length == 0) {
                    log.warn("[视觉] 图片获取失败，跳过: {}", ref);
                    continue;
                }
                String ext = imageDownloader.detectImageExtension(bytes);
                if (ext == null) ext = extFromUrl;
                if (ext == null) ext = "jpg";
                String mime = "image/" + ("jpg".equals(ext) ? "jpeg" : ext);
                out.add("data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes));
                log.info("[视觉] 图片就绪: {} bytes, mime={}", bytes.length, mime);
            } catch (Exception e) {
                log.warn("[视觉] 图片处理失败: {}, {}", ref, e.getMessage());
            }
        }
        return out;
    }

    /** 记录图片引用并写 [图片N] 标记，与视觉模型收到的图片顺序一一对应 */
    private static void appendImageRef(JSONObject data, List<String> images, StringBuilder sb) {
        String ref = data == null ? null : data.getString("url");
        if ((ref == null || ref.isEmpty()) && data != null) ref = data.getString("file");
        if (images != null && ref != null && !ref.isEmpty() && images.size() < 20) {
            images.add(ref);
            sb.append("[图片").append(images.size()).append("]");
        } else {
            sb.append("[图片]");
        }
    }

    /**
     * 发送 AI 回复，两条路径：
     *  1) 真人式分段（优先）：AI 按人格用分隔符标出消息边界 → 按标记拆条，每条间随机停顿，像真人聊天；
     *  2) 机械切分（兜底）：AI 没用标记但回复超阈值 → 按句子切条，固定间隔发送；
     *  两条都不满足则一条发出。
     */
    private void sendAiReply(Session session, String msgType, Long targetId, String reply) {
        // 路径1：AI 自己用分隔符标了边界（真人式分段）
        if (aiConfig.isPersonaSplitEnabled()) {
            String marker = aiConfig.getPersonaSplitMarker();
            if (marker != null && !marker.isEmpty() && reply.contains(marker)) {
                java.util.List<String> personaParts = MessageSplitter.splitByMarker(reply, marker);
                if (personaParts.size() > 1) {
                    int min = Math.max(0, aiConfig.getPersonaSplitDelayMinMs());
                    int max = Math.max(min, aiConfig.getPersonaSplitDelayMaxMs());
                    log.info("[AI分段-真人] 按标记拆为 {} 条发送，停顿 {}~{}ms", personaParts.size(), min, max);
                    sendParts(session, msgType, targetId, personaParts, min, max);
                    return;
                }
            }
        }

        // 路径1.5：AI 没用标记，但按真人习惯用换行分了句 —— 每个非空行单独发一条。
        // 实测 deepseek-flash 稳定用换行分句却几乎不输出 ⟦BRK⟧ 标记，这是最常见的路径。
        if (aiConfig.isPersonaSplitEnabled() && reply.contains("\n")) {
            java.util.List<String> lines = MessageSplitter.splitByNewline(
                    reply, aiConfig.getReplySegmentMaxLength());
            if (lines.size() > 1) {
                int min = Math.max(0, aiConfig.getPersonaSplitDelayMinMs());
                int max = Math.max(min, aiConfig.getPersonaSplitDelayMaxMs());
                log.info("[AI分段-换行] 按换行拆为 {} 条发送，停顿 {}~{}ms", lines.size(), min, max);
                sendParts(session, msgType, targetId, lines, min, max);
                return;
            }
        }

        // 路径2：机械切分兜底（超长回复按句子拆）
        int maxLen = aiConfig.getReplySegmentMaxLength();
        boolean shouldSplit = aiConfig.isReplySplitEnabled()
                && reply.length() > aiConfig.getReplySplitThreshold()
                && maxLen > 0;
        if (shouldSplit) {
            java.util.List<String> parts = MessageSplitter.split(reply, maxLen);
            if (parts.size() > 1) {
                int delay = Math.max(0, aiConfig.getReplySegmentDelayMs());
                log.info("[AI分段-机械] 回复共 {} 字，拆为 {} 段发送，段间隔 {}ms", reply.length(), parts.size(), delay);
                sendParts(session, msgType, targetId, parts, delay, delay);
                return;
            }
        }

        // 都不满足：一条发出（顺手清掉可能的残留标记）
        apiClient.sendText(session, msgType, targetId, cleanMarker(reply));
    }

    /** 按段落依次发送，每段间停顿在 [minDelay, maxDelay] 随机取（min==max 则固定）。 */
    private void sendParts(Session session, String msgType, Long targetId,
                           java.util.List<String> parts, int minDelay, int maxDelay) {
        java.util.Random rnd = new java.util.Random();
        for (int i = 0; i < parts.size(); i++) {
            apiClient.sendText(session, msgType, targetId, cleanMarker(parts.get(i)));
            if (i < parts.size() - 1 && maxDelay > 0) {
                int delay = minDelay == maxDelay ? maxDelay : minDelay + rnd.nextInt(maxDelay - minDelay + 1);
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); // 恢复中断标志，剩余段继续尽快发出
                    log.warn("[AI分段] 发送间隔等待被中断，剩余 {} 段将连续发出", parts.size() - i - 1);
                }
            }
        }
    }

    /** 清掉正文里可能残留的分段标记，避免误发给用户。 */
    private String cleanMarker(String text) {
        if (!aiConfig.isPersonaSplitEnabled() || text == null) {
            return text;
        }
        String marker = aiConfig.getPersonaSplitMarker();
        return MessageSplitter.stripMarker(text, marker);
    }

    /**
     * 解析发言者昵称（群聊优先群名片，私聊/无名片回退全局昵称）
     * 注意：群名片 card 在未设置时是空字符串""而非 null，必须按"非空"判断，
     * 否则会错误回退、导致昵称显示为未知。
     */
    private String resolveSpeaker(OneBotEvent event) {
        if (event.getSender() == null) {
            return null;
        }
        String card = event.getSender().getCard();
        String nickname = event.getSender().getNickname();
        if ("group".equals(event.getMessageType()) && card != null && !card.isEmpty()) {
            return card;
        }
        return nickname;
    }

    /**
     * 处理重置对话命令
     * 格式: /reset 或 /重置
     */
    private void handleResetConversation(OneBotEvent event, Session session) {
        Long targetId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
        Long userId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
        
        conversationManager.reset(userId, event.getMessageType());
        
        apiClient.sendText(session, event.getMessageType(), targetId, "哼，杂鱼终于想重新开始了？已重置对话~");
        log.info("[对话重置] 用户 {} 重置了 {} 对话", event.getUserId(), event.getMessageType());
    }

    /**
     * 处理查看对话历史命令
     * 格式: /history 或 /历史
     */
    private void handleShowHistory(OneBotEvent event, Session session) {
        Long targetId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
        Long userId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
        
        int count = conversationManager.getHistoryCount(userId, event.getMessageType());
        
        if (count == 0) {
            apiClient.sendText(session, event.getMessageType(), targetId, "切，还没有任何对话记录");
        } else {
            apiClient.sendText(session, event.getMessageType(), targetId, 
                String.format("当前会话共 %d 条消息记录", count));
        }
        log.info("[对话历史] 用户 {} 查看了 {} 对话历史，共 {} 条", 
            event.getUserId(), event.getMessageType(), count);
    }

    /**
     * 统一的命令权限检查：根据 CommandConfig 动态权限配置判断是否需要管理员
     * @return true=放行，false=已拦截（已发送无权限提示）
     */
    private boolean ensureAdmin(String commandName, OneBotEvent event, Session session) {
        if (!commandConfig.isAdminRequired(commandName)) {
            return true;
        }
        if (permissionService.isAdmin(event.getUserId())) {
            return true;
        }
        Long targetId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
        apiClient.sendText(session, event.getMessageType(), targetId, "使用该功能需要管理员权限");
        return false;
    }

    /**
     * 处理强制触发摘要命令（仅管理员）
     * 格式: /summary
     */
    private void handleSummary(OneBotEvent event, Session session) {
        if (!ensureAdmin("summary", event, session)) {
            return;
        }
        
        Long userId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
        JSONArray history = conversationManager.getHistory(userId, event.getMessageType());
        
        if (history.size() < 4) {
            apiClient.sendText(session, event.getMessageType(), 
                "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId(),
                "对话历史不足，需要至少4条消息");
            return;
        }
        
        String speaker = resolveSpeaker(event);
        
        longTermMemoryManager.triggerSummary(userId, event.getMessageType(), event.getUserId(), speaker, history);
        
        apiClient.sendText(session, event.getMessageType(), 
            "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId(),
            "已触发摘要生成~");
        log.info("[摘要] 管理员 {} 强制触发了 {} 对话摘要", event.getUserId(), event.getMessageType());
    }

    /**
     * 处理查看用户画像命令（仅管理员）
     * 格式: /profile [QQ号] 或 /profile（查看自己）
     */
    private void handleProfile(OneBotEvent event, Session session, String content) {
        if (!ensureAdmin("profile", event, session)) {
            return;
        }
        
        // 去掉前缀和命令名，获取参数
        String param = commandConfig.stripPrefix(content);
        param = extractParams(param, "profile");
        Long targetQq;
        
        if (param.isEmpty()) {
            targetQq = event.getUserId();
        } else {
            try {
                targetQq = Long.parseLong(param);
            } catch (NumberFormatException e) {
                apiClient.sendText(session, event.getMessageType(), 
                    "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId(),
                    "QQ号格式错误");
                return;
            }
        }
        
        UserMemory user = longTermMemoryManager.getUserMemory(targetQq);
        
        Long targetId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
        
        if (user == null || user.getTraits() == null || user.getTraits().isEmpty()) {
            apiClient.sendText(session, event.getMessageType(), targetId, 
                "还没有用户 " + targetQq + " 的画像数据");
        } else {
            String msg = "用户画像 [" + targetQq + "]\n";
            msg += "昵称: " + (user.getNickname() != null ? user.getNickname() : "未知") + "\n";
            msg += "特征: " + user.getTraits();
            apiClient.sendText(session, event.getMessageType(), targetId, msg);
        }
        
        log.info("[画像] 管理员 {} 查看了用户 {} 的画像", event.getUserId(), targetQq);
    }

    /**
     * 处理清空记忆命令（仅管理员）
     * 格式: /clear-memory [QQ号] 或 /clear-memory all（清空全部）
     */
    private void handleClearMemory(OneBotEvent event, Session session, String content) {
        if (!ensureAdmin("clear-memory", event, session)) {
            return;
        }
        
        // 去掉前缀和命令名，获取参数
        String param = commandConfig.stripPrefix(content);
        param = extractParams(param, "clear-memory");
        
        Long targetId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
        
        if ("all".equalsIgnoreCase(param)) {
            longTermMemoryManager.clearAllMemory();
            conversationManager.clearAll();
            apiClient.sendText(session, event.getMessageType(), targetId, "已清空全部记忆");
            log.info("[清空记忆] 管理员 {} 清空了全部记忆", event.getUserId());
        } else if (param.isEmpty()) {
            Long userId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
            conversationManager.reset(userId, event.getMessageType());
            if ("group".equals(event.getMessageType())) {
                longTermMemoryManager.clearGroupMemory(event.getGroupId());
            } else {
                longTermMemoryManager.clearUserMemory(event.getUserId());
            }
            apiClient.sendText(session, event.getMessageType(), targetId, "已清空当前会话记忆");
            log.info("[清空记忆] 管理员 {} 清空了 {} 会话记忆", event.getUserId(), event.getMessageType());
        } else {
            try {
                Long qq = Long.parseLong(param);
                longTermMemoryManager.clearUserMemory(qq);
                apiClient.sendText(session, event.getMessageType(), targetId, "已清空用户 " + qq + " 的画像");
                log.info("[清空记忆] 管理员 {} 清空了用户 {} 的画像", event.getUserId(), qq);
            } catch (NumberFormatException e) {
                apiClient.sendText(session, event.getMessageType(), targetId, 
                    "参数错误，可用: /clear-memory, /clear-memory all, /clear-memory [QQ号]");
            }
        }
    }

    /**
     * 处理随机二次元图片命令
     * 格式: "{prefix}随机XX图"，提取中间的XX作为搜索关键词
     * 优化流程: 下载 → 内存中压缩 → 存 pixiv_temp → 发送压缩图
     * @param keyword 搜索关键词（已从命令中提取）
     */
    private void handleRandomImageCommand(OneBotEvent event, Session session, String keyword) {
        // 提取关键词
        keyword = keyword.trim();

        if (keyword.isEmpty()) {
            apiClient.sendText(session, event.getMessageType(),
                "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId(),
                "请输入搜索关键词，例如：" + commandConfig.getPrefix() + "随机猫猫图");
            return;
        }

        Long targetId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();

        // 调用图片搜索服务
        AnimeImageService imageService = applicationContext.getBean(AnimeImageService.class);
        log.info("[随机图片] 关键词={}, 调用API搜索...", keyword);
        AnimeImageService.ImageResult result = imageService.searchImageWithInfo(keyword);
        log.info("[随机图片] API返回: result={}, url={}",
            result == null ? "null" : "OK",
            result == null ? "null" : result.getUrl());

        if (result == null) {
            apiClient.sendText(session, event.getMessageType(), targetId,
                "未找到 [" + keyword + "] 相关的图片");
            return;
        }

        // 下载图片到内存
        byte[] imageData = imageDownloader.downloadImage(result.getUrl());
        if (imageData == null || imageData.length == 0) {
            apiClient.sendText(session, event.getMessageType(), targetId, "图片下载失败");
            return;
        }

        log.info("[随机图片] 下载完成: {}KB, 开始压缩并保存...", imageData.length / 1024);

        // 在内存中直接压缩并保存到 pixiv_temp（不存原图，不走 temp 目录）
        String compressedPath = imageCompressor.compressBytesToDir(
            imageData, keyword, imagesConfig.getPixivTempDir());

        String sendPath;
        if (compressedPath != null) {
            // 压缩成功，发送压缩后的图片
            sendPath = compressedPath;
            log.info("[随机图片] 压缩并保存成功: {}", sendPath);
        } else {
            // 压缩失败或是小图无需压缩，直接存原图到 pixiv_temp 后发送
            String extension = imageDownloader.extractExtension(result.getUrl());
            String fileName = keyword + "_" + System.currentTimeMillis();
            java.io.File savedFile = memeManager.saveToCustomDir(
                imageData, imagesConfig.getPixivTempDir(), fileName, extension);
            if (savedFile == null) {
                apiClient.sendText(session, event.getMessageType(), targetId, "图片保存失败");
                return;
            }
            sendPath = savedFile.getAbsolutePath();
            log.info("[随机图片] 保存原图到pixiv_temp: {}", sendPath);
        }

        // 发送图片（已经压缩过，直接发送路径，不走二次压缩）
        apiClient.sendImageUrl(session, event.getMessageType(), targetId, sendPath);
        log.info("[随机图片] 发送完成: {} by {}", result.getTitle(), result.getAuthor());
    }
    
    /**
     * 从"偷一下"命令的参数中提取分类参数。
     * 注意：传入的已是"命令名之后的参数部分"（如 "sex new"），
     * 不再包含命令名本身（偷一下/steal/上传），因此直接按空白切分解析即可。
     * 格式: "<分类名> [new|新建]"
     *   - 第一段为分类名
     *   - 后续若出现 new / 新建，表示分类不存在时自动创建
     * 没有任何参数时返回默认值 memes。
     *
     * @param params 命令名后面的参数部分（例如 "sex new"）
     * @return String[] [0]=分类名, [1]=是否创建新分类("true"/"false")
     */
    private String[] extractCategoryParams(String params) {
        String defaultCategory = "memes";

        if (params == null || params.trim().isEmpty()) {
            return new String[]{defaultCategory, "false"};
        }

        // 按空白字符分割（中英文分类名均可，按空白切分）
        String[] parts = params.trim().split("\\s+");

        // 第一段为分类名
        String category = parts[0].trim();
        if (category.isEmpty()) {
            return new String[]{defaultCategory, "false"};
        }

        // 后续段若出现 new / 新建 表示需要创建新分类
        boolean shouldCreate = false;
        for (int i = 1; i < parts.length; i++) {
            String p = parts[i].trim();
            if ("new".equalsIgnoreCase(p) || "新建".equals(p)) {
                shouldCreate = true;
                break;
            }
        }

        return new String[]{category, shouldCreate ? "true" : "false"};
    }
    
    /**
     * 处理偷表情包命令（支持引用消息和分类参数）
     * @param event 事件对象
     * @param session WebSocket会话
     * @param category 目标分类名
     * @param createNewCategory 是否创建新分类
     */
    private void handleStealMeme(OneBotEvent event, Session session, String category, boolean createNewCategory) {
        // 权限检查：只有管理员可以偷图（受 commandPermissions 动态配置控制）
        Long userId = event.getUserId();
        if (commandConfig.isAdminRequired("偷一下") && !permissionService.isAdmin(userId)) {
            apiClient.sendText(session, "group", event.getGroupId(), 
                "使用该功能需要管理员权限");
            log.warn("非管理员尝试偷图: user={}", userId);
            return;
        }
        
        // 检查分类是否存在
        boolean isNewCategory = false;
        if (!memeManager.categoryExists(category)) {
            if (createNewCategory) {
                // 创建新分类
                memeManager.createCategory(category);
                isNewCategory = true;
                log.info("创建新分类: {}", category);
            } else {
                // 分类不存在且不创建，报错
                apiClient.sendText(session, "group", event.getGroupId(), 
                    "分类 [" + category + "] 不存在（在命令后加 new 可自动创建，如：" + commandConfig.getPrefix() + "偷一下 " + category + " new）");
                return;
            }
        }
        
        String imageUrl = null;
        
        // 方式1：检查是否有引用消息
        Integer repliedMessageId = extractRepliedMessageId(event.getMessage());
        if (repliedMessageId != null) {
            log.info("检测到引用消息 ID: {}", repliedMessageId);
            // 从缓存中获取被引用的消息
            JSONObject repliedMessage = messageCacheManager.getCachedMessage(repliedMessageId);
            
            if (repliedMessage == null) {
                // 缓存已过期，尝试直接在 temp 中查找（文件可能还在）
                String tempFilePath = findTempFileByMessageId(repliedMessageId);
                if (tempFilePath != null) {
                    log.info("缓存已过期，但 temp 中找到文件: {}，直接复制", tempFilePath);
                    java.io.File savedFile = memeManager.copyFromTempToCategory(tempFilePath, event.getUserId(), category);
                    if (savedFile != null) {
                        if (isNewCategory) {
                            apiClient.sendText(session, "group", event.getGroupId(),
                                "创建分类 [" + category + "] 成功！\n保存成功！");
                        } else {
                            apiClient.sendText(session, "group", event.getGroupId(), "偷图成功！");
                        }
                        log.info("偷图成功（从temp）: {} -> {}", tempFilePath, savedFile.getAbsolutePath());
                        return;
                    }
                }
                apiClient.sendText(session, "group", event.getGroupId(),
                    "未找到引用的消息（可能已过期或未被缓存）\n提示：只有收到过该消息才能偷图");
                return;
            }
            
            // 从被引用的消息中提取图片 URL
            JSONArray repliedMessageArray = repliedMessage.getJSONArray("message");
            imageUrl = extractImageUrl(repliedMessageArray);
            
            if (imageUrl == null || imageUrl.isEmpty()) {
                apiClient.sendText(session, "group", event.getGroupId(), 
                    "引用的消息中没有图片哦~");
                return;
            }
            
            log.info("从引用消息中提取到图片 URL: {}", imageUrl);
        } else {
            // 方式2：直接从当前消息中提取图片 URL（电脑端支持）
            imageUrl = extractImageUrl(event.getMessage());
        }
        
        if (imageUrl == null || imageUrl.isEmpty()) {
            apiClient.sendText(session, "group", event.getGroupId(), 
                "没有找到图片哦~\n使用方法：\n1. 电脑端：发送图片+文字'偷一下'\n2. 手机端：引用图片消息后发送'偷一下'");
            return;
        }
        
        log.info("开始偷表情包: {}", imageUrl);
        
        // 从缓存中查找该图片是否已在temp中
        String tempFilePath = null;
        
        if (repliedMessageId != null) {
            tempFilePath = findTempFileByMessageId(repliedMessageId);
            if (tempFilePath == null) {
                log.info("未在temp中找到 message_id={} 的缓存文件，将直接下载", repliedMessageId);
            }
        }
        
        java.io.File savedFile = null;
        
        if (tempFilePath != null) {
            // 从temp复制到指定分类
            log.info("从temp复制图片到分类[{}]: {}", category, tempFilePath);
            savedFile = memeManager.copyFromTempToCategory(tempFilePath, event.getUserId(), category);
        } else {
            // 没有缓存，直接下载保存（电脑端或新图片）
            byte[] imageData = imageDownloader.downloadImage(imageUrl);
            if (imageData == null || imageData.length == 0) {
                apiClient.sendText(session, "group", event.getGroupId(), "下载图片失败，请重试");
                return;
            }

            // 优先按文件头魔数识别真实格式（URL 常无扩展名），识别不出再回退 URL 扩展名
            String extension = imageDownloader.detectImageExtension(imageData);
            if (extension == null) {
                extension = imageDownloader.extractExtension(imageUrl);
            }
            savedFile = memeManager.saveWithShortId(imageData, extension, category);
        }

        if (savedFile != null) {
            if (isNewCategory) {
                apiClient.sendText(session, "group", event.getGroupId(), 
                    "创建分类 [" + category + "] 成功！\n保存成功！");
            } else {
                apiClient.sendText(session, "group", event.getGroupId(), "偷图成功！");
            }
            log.info("偷图成功: {} -> {} (分类: {})", imageUrl, savedFile.getAbsolutePath(), category);
        } else {
            apiClient.sendText(session, "group", event.getGroupId(), "保存表情包失败，请重试");
        }
    }
    
    /**
     * 根据消息ID在temp目录中查找对应的缓存图片文件
     * @param messageId 消息ID
     * @return 文件路径，如果没找到返回 null
     */
    private String findTempFileByMessageId(Integer messageId) {
        try {
            java.io.File tempDir = new java.io.File(imagesConfig.getTempDir());
            if (!tempDir.exists() || !tempDir.isDirectory()) {
                return null;
            }
            
            java.io.File[] files = tempDir.listFiles();
            if (files == null || files.length == 0) {
                return null;
            }
            
            // 精确匹配文件名中的 message_id 前缀
            String prefix = "auto_msg_" + messageId + "_";
            
            for (java.io.File file : files) {
                if (file.isFile() && file.getName().startsWith(prefix)) {
                    log.info("找到temp缓存文件: {} (对应 message_id={})", file.getName(), messageId);
                    return file.getAbsolutePath();
                }
            }
        } catch (Exception e) {
            log.error("查找temp文件异常", e);
        }
        
        return null;
    }
    
    /** 文本模型关闭时，仅当消息本身带图才允许视觉模型接管（保持"关 AI 就不聊天"的语义） */
    private static boolean hasImageSegment(JSONArray messageArray) {
        if (messageArray == null) return false;
        for (int i = 0; i < messageArray.size(); i++) {
            JSONObject seg = messageArray.getJSONObject(i);
            if (seg != null && "image".equals(seg.getString("type"))) return true;
        }
        return false;
    }

    /**
     * 从消息数组中提取图片 URL
     * @param messageArray 消息数组
     * @return 图片 URL，如果没有图片则返回 null
     */
    private String extractImageUrl(JSONArray messageArray) {
        if (messageArray == null || messageArray.isEmpty()) {
            return null;
        }
        
        for (int i = 0; i < messageArray.size(); i++) {
            JSONObject segment = messageArray.getJSONObject(i);
            if (segment == null) continue;
            
            String type = segment.getString("type");
            if ("image".equals(type)) {
                JSONObject data = segment.getJSONObject("data");
                if (data != null) {
                    // 优先使用 url 字段
                    String url = data.getString("url");
                    if (url != null && !url.isEmpty()) {
                        return url;
                    }
                    // 其次使用 file 字段
                    String file = data.getString("file");
                    if (file != null && !file.isEmpty()) {
                        return file;
                    }
                }
            }
        }
        
        return null;
    }
    
    /**
     * 从消息数组中提取被引用的消息 ID
     * @param messageArray 消息数组
     * @return 被引用的消息 ID，如果没有引用则返回 null
     */
    private Integer extractRepliedMessageId(JSONArray messageArray) {
        if (messageArray == null || messageArray.isEmpty()) {
            return null;
        }
        
        for (int i = 0; i < messageArray.size(); i++) {
            JSONObject segment = messageArray.getJSONObject(i);
            if (segment == null) continue;
            
            String type = segment.getString("type");
            if ("reply".equals(type)) {
                JSONObject data = segment.getJSONObject("data");
                if (data != null) {
                    return data.getInteger("id");
                }
            }
        }
        
        return null;
    }

    /**
     * 检查消息是否at了机器人
     * @param event 事件对象
     * @return 是否at了机器人
     */
    private boolean isAtBot(OneBotEvent event) {
        JSONArray messageArray = event.getMessage();
        if (messageArray == null || messageArray.isEmpty()) {
            return false;
        }

        Long selfId = event.getSelfId();
        if (selfId == null) {
            return false;
        }

        for (int i = 0; i < messageArray.size(); i++) {
            JSONObject segment = messageArray.getJSONObject(i);
            if (segment == null) continue;

            String type = segment.getString("type");
            if ("at".equals(type)) {
                JSONObject data = segment.getJSONObject("data");
                if (data != null) {
                    Long atUserId = data.getLong("qq");
                    if (atUserId != null && atUserId.equals(selfId)) {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    /**
     * 处理AI功能开关命令，格式：/enable true 或 /enable false
     * 无参数时任何人都可查看状态，修改时需要管理员权限
     * @param event 消息事件
     * @param session WebSocket会话
     * @param content 消息内容
     */
    private void handleToggleAi(OneBotEvent event, Session session, String content) {
        // 去掉前缀和命令名，获取参数
        String param = commandConfig.stripPrefix(content);
        param = extractParams(param, "enable").toLowerCase();

        if (param.isEmpty()) {
            // 无参数时任何人都可以查看当前状态
            String status = aiConfig.isEnabled() ? "已开启" : "已关闭";
            Long targetId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
            apiClient.sendText(session, event.getMessageType(), targetId, "ai对话" + status);
            return;
        }

        // 有参数时需要管理员权限（受 commandPermissions 动态配置控制；无参数查看状态仍公开）
        if (commandConfig.isAdminRequired("enable") && !permissionService.isAdmin(event.getUserId())) {
            log.info("[AI开关] 非管理员尝试操作: userId={}", event.getUserId());
            Long targetId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
            apiClient.sendText(session, event.getMessageType(), targetId, "使用该功能需要管理员权限");
            return;
        }

        // 根据参数设置开关
        boolean newValue;
        if ("true".equals(param) || "on".equals(param) || "1".equals(param)) {
            newValue = true;
        } else if ("false".equals(param) || "off".equals(param) || "0".equals(param)) {
            newValue = false;
        } else {
            Long targetId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
            apiClient.sendText(session, event.getMessageType(), targetId, "参数无效，请使用: /enable true 或 /enable false");
            return;
        }

        // 更新配置
        aiConfig.setEnabled(newValue);
        log.info("[AI开关] 管理员 userId={} 已将AI功能设置为: {}", event.getUserId(), newValue);

        // 发送反馈
        Long targetId = "group".equals(event.getMessageType()) ? event.getGroupId() : event.getUserId();
        apiClient.sendText(session, event.getMessageType(), targetId, newValue ? "已开启ai对话" : "已关闭ai对话");
    }
}