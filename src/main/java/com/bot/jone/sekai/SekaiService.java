package com.bot.jone.sekai;

import com.alibaba.fastjson2.JSON;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * B30 业务编排：
 *   绑定 -> 拉取 profile（内存 Map 缓存 + TTL）-> B30 计算 -> 渲染成图。
 *
 * 风格对齐 J-One：HTTP 用 HttpURLConnection、JSON 用 fastjson2、缓存用 java 自带 Map、
 * 渲染用本地无头 Chromium（见 SekaiImageRenderer）、回消息用 OneBotApiClient。
 */
@Slf4j
@Service
public class SekaiService {

    private final SekaiConfig config;
    private final SekaiFetcher fetcher;
    private final BindStore bindStore;
    private final ConstantService constantService;
    private final B30Calculator calculator;
    private final SekaiImageRenderer renderer;
    private final JacketService jacketService;

    /** profile 内存缓存：key = region:uid，带时间戳 TTL（java 自带 Map） */
    private final Map<String, CacheEntry> profileCache = new ConcurrentHashMap<>();

    private static class CacheEntry {
        final String json;
        final long ts;
        CacheEntry(String json, long ts) {
            this.json = json;
            this.ts = ts;
        }
    }

    public SekaiService(SekaiConfig config, SekaiFetcher fetcher, BindStore bindStore,
                        ConstantService constantService, B30Calculator calculator,
                        SekaiImageRenderer renderer, JacketService jacketService) {
        this.config = config;
        this.fetcher = fetcher;
        this.bindStore = bindStore;
        this.constantService = constantService;
        this.calculator = calculator;
        this.renderer = renderer;
        this.jacketService = jacketService;
    }

    /** 绑定游戏ID（slot 0 = 主账号） */
    public void bind(long qqId, String region, int slot, long gameUid, boolean main) {
        bindStore.bind(qqId, region, slot, gameUid, main);
    }

    /** 生成 B30 图片字节；失败抛异常（由调用方转成提示文本） */
    public byte[] makeB30Image(long qqId, String region, int slot) {
        BindStore.PlayerBind bind = bindStore.get(qqId, region, slot);
        if (bind == null) {
            throw new IllegalStateException("未绑定，请先 /ickb30 bind <游戏ID>");
        }
        String baseUrl = config.getSuiteApiUrl().get(region);
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("未配置 " + region + " 的 suite-api-url");
        }
        String json = fetchProfileCached(region, bind.getGameUid());
        DetailedProfile profile = DetailedProfile.fromJson(JSON.parseObject(json));
        return renderProfile(profile, region);
    }

    /** 已拿到 profile 的渲染入口（供测试/复用） */
    public byte[] renderProfile(DetailedProfile profile, String region) {
        if (profile.getUserMusicResults() == null || profile.getUserMusicResults().isEmpty()) {
            throw new IllegalStateException("该玩家暂无成绩数据（可能未游玩 / 未上传到 Haruki 工具箱）");
        }
        B30Result result = calculator.compute(profile.getUserMusicResults(),
                r -> (double) constantService.getLevel(r.getMusicId(), r.getMusicDifficultyType()));
        String html = buildHtml(profile, result, region);
        return renderer.render(html);
    }

    private String fetchProfileCached(String region, long uid) {
        String key = region + ":" + uid;
        CacheEntry e = profileCache.get(key);
        long now = System.currentTimeMillis();
        if (e != null && now - e.ts < config.getProfileCacheTtlMs()) {
            return e.json;
        }
        String json = fetcher.fetchProfile(config.getSuiteApiUrl().get(region), uid);
        profileCache.put(key, new CacheEntry(json, now));
        return json;
    }

    // HTML 模板：渐变底 + 白卡 + 3 列网格；每格封面放大虚化作背景，--cover 内联 base64
    private static final String TEMPLATE = """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
            <meta charset="UTF-8">
            <style>
            * { box-sizing: border-box; margin: 0; padding: 0; }
            body {
              /* 彩色光斑让毛玻璃 backdrop-filter 有内容可模糊（纯渐变模糊看不出效果） */
              font-family: "Noto Sans CJK SC", "Microsoft YaHei", "PingFang SC", -apple-system, sans-serif;
              background:
                radial-gradient(circle at 10% 12%, rgba(255,150,190,.6), transparent 42%),
                radial-gradient(circle at 88% 26%, rgba(140,170,255,.6), transparent 44%),
                radial-gradient(circle at 62% 92%, rgba(205,150,255,.55), transparent 46%),
                linear-gradient(135deg, #ffe4ef 0%, #e2ebff 48%, #f0e0ff 100%);
              padding: 22px; color: #2b2b3a;
            }
            .card {
              /* 毛玻璃：降低不透明度透出光斑 + 强模糊 + 高光描边 */
              background: rgba(255,255,255,.45);
              -webkit-backdrop-filter: blur(22px) saturate(1.6); backdrop-filter: blur(22px) saturate(1.6);
              border: 1px solid rgba(255,255,255,.85); border-radius: 20px; padding: 22px 24px 16px;
              box-shadow: 0 10px 34px rgba(84,72,140,.16), inset 0 1px 0 rgba(255,255,255,.9);
            }
            .head { display: flex; align-items: flex-start; gap: 20px; }
            .uid { font-size: 24px; font-weight: 800; letter-spacing: .3px; }
            .sub { font-size: 13px; color: #7e7e98; margin-top: 7px; line-height: 1.75; }
            .head-right { margin-left: auto; display: flex; align-items: center; gap: 20px; }
            .meta { font-size: 12px; color: #9292a8; text-align: right; line-height: 1.9; white-space: nowrap; }
            .rating-label { font-size: 13px; color: #8a8aa0; text-align: right; }
            .rating-v { font-size: 46px; font-weight: 800; line-height: 1.05; }
            .grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 14px; margin-top: 20px; }
            .item {
              position: relative; overflow: hidden; isolation: isolate;
              border-radius: 14px; padding: 12px;
              display: flex; gap: 12px; align-items: center; min-width: 0; min-height: 100px;
              border: 1px solid rgba(255,255,255,.8);
              /* 玻璃外阴影 + 内高光 */
              box-shadow: 0 10px 26px rgba(40,30,80,.34), 0 3px 8px rgba(0,0,0,.18),
                          inset 0 1px 0 rgba(255,255,255,.45);
            }
            /* 封面底：放大 + 轻模糊 + 更透明清晰 */
            .item::before {
              content: ''; position: absolute; inset: -24px; z-index: -2;
              background-image: var(--cover); background-size: cover; background-position: center;
              filter: blur(2px) brightness(.96) saturate(1.15);
              transform: scale(1.1); opacity: .42;
            }
            /* 玻璃层：斜向反光 + 磨砂 backdrop + 内高光/内阴影 + 暗底保白字可读 */
            .item::after {
              content: ''; position: absolute; inset: 0; z-index: -1; border-radius: 14px;
              background:
                linear-gradient(115deg, rgba(255,255,255,.3) 0%, rgba(255,255,255,.05) 28%, rgba(255,255,255,0) 52%, rgba(255,255,255,.16) 100%),
                linear-gradient(90deg, rgba(18,14,34,.52), rgba(18,14,34,.3));
              -webkit-backdrop-filter: blur(4px) saturate(1.3); backdrop-filter: blur(4px) saturate(1.3);
              box-shadow: inset 0 1px 0 rgba(255,255,255,.5), inset 0 -1px 0 rgba(0,0,0,.16);
            }
            .cover {
              width: 72px; height: 72px; border-radius: 10px; flex: 0 0 auto;
              background-image: var(--cover); background-size: cover; background-position: center;
              border: 1px solid rgba(255,255,255,.35);
              box-shadow: 0 3px 12px rgba(0,0,0,.35);
            }
            .lv {
              position: absolute; top: 7px; left: 7px; font-size: 12px; font-weight: 700; color: #fff;
              padding: 1px 7px; border-radius: 6px; background: #9aa0b8; line-height: 1.4; text-shadow: none;
            }
            .lv.easy   { background: #4fbf6b; }
            .lv.normal { background: #4f8ef7; }
            .lv.hard   { background: #f5a623; }
            .lv.expert { background: #ff6f91; }
            .lv.master { background: #a35cd0; }
            .lv.append { background: linear-gradient(135deg, #a06be0 0%, #f06bb0 100%); }
            .txt { flex: 1; min-width: 0; color: #fff; }
            .title {
              /* 单行显示，装不下省略号 */
              font-size: 16px; font-weight: 800; line-height: 1.35; height: 22px;
              white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
              /* 艺术字：渐变填充 + 细描边，暗背景上用 drop-shadow 保证可读 */
              background: linear-gradient(180deg, #ffffff 20%, #ffe6f2 100%);
              -webkit-background-clip: text; background-clip: text;
              -webkit-text-fill-color: transparent; color: transparent;
              -webkit-text-stroke: .3px rgba(60,20,50,.35);
              filter: drop-shadow(0 1px 3px rgba(0,0,0,.85));
            }
            .stat {
              font-size: 14px; font-weight: 700; color: #fff;
              margin-top: 6px; white-space: nowrap; text-shadow: 0 1px 3px rgba(0,0,0,.9);
            }
            .stat b {
              /* 箭头左右定数统一白色 */
              font-size: 16px; font-weight: 800; color: #fff;
              text-shadow: 0 1px 3px rgba(0,0,0,.9);
            }
            /* 艺术字标签：无底色纯文字，FC 粉色 / AP 彩色渐变 */
            .tag {
              display: inline-block; font-size: 12px; font-weight: 900; letter-spacing: 1.1px;
              margin-top: 6px; text-transform: uppercase;
            }
            .tag.fc {
              color: #ff7eb6;
              text-shadow: 0 0 6px rgba(255,90,160,.55), 0 1px 3px rgba(0,0,0,.9);
            }
            .tag.ap {
              background: linear-gradient(90deg, #ff5c8a, #ffd166, #7ef0b0, #6db8ff, #c77dff);
              -webkit-background-clip: text; background-clip: text;
              -webkit-text-fill-color: transparent; color: transparent;
              filter: drop-shadow(0 1px 3px rgba(0,0,0,.9));
            }
            .foot { text-align: center; font-size: 11px; color: #a3a3b8; margin-top: 14px; }
            </style>
            </head>
            <body>
            <div class="card">
              <div class="head">
                <div>
                  <div class="uid">__REGION__ · __UID__</div>
                  <div class="sub">更新时间: __UPDATE__<br>数据来源: Haruki ToolBox</div>
                </div>
                <div class="head-right">
                  <div class="meta">
                    <div>定数更新: __CONST_DATE__</div>
                    <div>定数来源: pjskb30</div>
                    <div>计算方式: 33+ FC-1 / 其余 FC-1.5 / AP±0</div>
                  </div>
                  <div>
                    <div class="rating-label">B30 Rating</div>
                    <div class="rating-v">__B30__</div>
                  </div>
                </div>
              </div>
              <div class="grid">__ROWS__</div>
            </div>
            <div class="foot">Generated by J-One · 曲绘 storage.exmeaning.com</div>
            </body>
            </html>
            """;

    private String buildHtml(DetailedProfile p, B30Result result, String region) {
        // 封面：top30 去重后并行拉取（内存/磁盘缓存）
        List<Integer> ids = new ArrayList<>();
        for (B30Entry e : result.getTop30()) {
            if (!ids.contains(e.getMusicId())) {
                ids.add(e.getMusicId());
            }
        }
        Map<Integer, String> jackets = jacketService.dataUris(region, ids);

        StringBuilder rows = new StringBuilder();
        for (B30Entry e : result.getTop30()) {
            String title = constantService.getOriginalName(e.getMusicId());
            if (title == null || title.isEmpty()) {
                title = "#" + e.getMusicId();
            }
            int lv = (int) Math.round(e.getLevel());
            if (lv <= 0) {
                lv = constantService.getLevel(e.getMusicId(), e.getDiff());
            }
            double constant = e.getConstant() > 0
                    ? e.getConstant()
                    : constantService.get(e.getMusicId(), e.getDiff(), e.getLevel());
            String cover = jackets.get(e.getMusicId());
            // --cover 同时驱动前景方封面与 ::before 虚化背景，避免重复内联超长 data URI
            String coverStyle = cover != null
                    ? " style='--cover:url(\"" + cover + "\")'"
                    : " style='--cover:linear-gradient(135deg,#e9e9f6,#d7d7ee)'";
            String tagText = "ap".equals(e.getResultType()) ? "ALL PERFECT" : "FULL COMBO";
            rows.append("<div class='item'").append(coverStyle).append(">")
                    .append("<div class='cover'></div>")
                    .append("<div class='lv ").append(e.getDiff()).append("'>").append(lv).append("</div>")
                    .append("<div class='txt'>")
                    .append("<div class='title'>").append(escape(title)).append("</div>")
                    .append("<div class='stat'>").append(String.format("%.1f", constant))
                    .append(" → <b>").append(String.format("%.1f", e.getRating())).append("</b></div>")
                    .append("<span class='tag ").append(e.getResultType()).append("'>")
                    .append(tagText).append("</span>")
                    .append("</div></div>");
        }
        // Haruki 公开接口不返回玩家昵称：显示区服 + 游戏 ID
        String uid = p.getUserId() != null ? String.valueOf(p.getUserId()) : "未知";
        String update = "未知";
        if (p.getUploadTime() != null && p.getUploadTime() > 0) {
            Instant t = Instant.ofEpochSecond(p.getUploadTime());
            update = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                    .withZone(ZoneId.systemDefault()).format(t)
                    + "（" + ChronoUnit.DAYS.between(t, Instant.now()) + " 天前）";
        }
        String constDate = config.getConstantsUpdatedAt();
        if (constDate == null || constDate.isBlank()) {
            constDate = "未知";
        }
        return TEMPLATE
                .replace("__REGION__", region == null ? "" : region.toUpperCase())
                .replace("__UID__", escape(uid))
                .replace("__UPDATE__", escape(update))
                .replace("__CONST_DATE__", escape(constDate))
                .replace("__B30__", String.format("%.2f", result.getB30()))
                .replace("__ROWS__", rows.toString());
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
