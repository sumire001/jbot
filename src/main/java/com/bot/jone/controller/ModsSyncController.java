package com.bot.jone.controller;

import com.bot.jone.mc.McConfig;
import com.bot.jone.mc.McModsService;
import com.bot.jone.mc.McShellExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 给「模组同步小工具 jar」用的只读接口。
 * 走 token 鉴权（不依赖 WebUI 登录态），由 AuthInterceptor 放行 /api/mcmods/**。
 * - GET /api/mcmods/list?token=xxx        返回 [{name, size}]
 * - GET /api/mcmods/file/{name}?token=xxx 下载单个 jar（文件名白名单）
 */
@RestController
@RequestMapping("/api/mcmods")
@Slf4j
public class ModsSyncController {

    @Autowired
    private McConfig cfg;
    @Autowired
    private McModsService modsService;
    @Autowired
    private McShellExecutor shell;

    private boolean auth(String token) {
        return token != null && token.equals(cfg.getModsSyncToken());
    }

    @GetMapping("/list")
    public ResponseEntity<?> list(@RequestParam(required = false) String token) {
        if (!auth(token)) {
            return ResponseEntity.status(401).body(fail("token 无效"));
        }
        try {
            List<McModsService.ModFile> files = modsService.list();
            List<Map<String, Object>> out = new ArrayList<>();
            for (McModsService.ModFile f : files) {
                // 同步工具 jar 不是模组，不下发，避免客户端把它当 mod 同步后 MC 加载报错
                if (McShellExecutor.isSyncToolJar(f.getName(), cfg.getModsSyncJarName())) {
                    continue;
                }
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("name", f.getName());   // 顺序固定，方便小工具解析
                m.put("size", f.getSize());
                out.add(m);
            }
            return ResponseEntity.ok(out);
        } catch (Exception e) {
            log.error("[ModsSync] 列目录失败", e);
            return ResponseEntity.status(500).body(fail("读取失败: " + e.getMessage()));
        }
    }

    @GetMapping("/file/{name}")
    public ResponseEntity<?> file(@PathVariable String name,
                                  @RequestParam(required = false) String token) {
        if (!auth(token)) {
            return ResponseEntity.status(401).body(fail("token 无效"));
        }
        if (!McShellExecutor.isSafeModName(name)) {
            return ResponseEntity.badRequest().body(fail("文件名非法"));
        }
        if (McShellExecutor.isSyncToolJar(name, cfg.getModsSyncJarName())) {
            return ResponseEntity.badRequest().body(fail("该文件为同步工具，不参与同步"));
        }
        try {
            byte[] data = shell.readModFile(name);
            if (data == null) {
                return ResponseEntity.status(404).body(fail("文件不存在"));
            }
            String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .contentLength(data.length)
                    .body(data);
        } catch (Exception e) {
            log.error("[ModsSync] 读取文件失败: {}", name, e);
            return ResponseEntity.status(500).body(fail("读取失败: " + e.getMessage()));
        }
    }

    private Map<String, Object> fail(String msg) {
        Map<String, Object> m = new HashMap<>();
        m.put("success", false);
        m.put("message", msg);
        return m;
    }
}
