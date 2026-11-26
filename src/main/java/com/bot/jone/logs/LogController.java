package com.bot.jone.logs;

import com.alibaba.fastjson2.JSON;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 运行日志 HTTP 接口：历史 + SSE 增量推送。
 */
@RestController
@RequestMapping("/logs")
@Slf4j
public class LogController {

    private final LogTailService tailService;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(4, r -> {
        Thread t = new Thread(r, "log-sse");
        t.setDaemon(true);
        return t;
    });

    public LogController(LogTailService tailService) {
        this.tailService = tailService;
    }

    /** 历史尾部日志 */
    @GetMapping("/history")
    public Map<String, Object> history() {
        return tailService.tail();
    }

    /**
     * SSE 增量日志流。
     * 事件：log（单行）、heartbeat（保活注释由容器处理，这里发空 log 心跳）、reset（日志被清空）。
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam(defaultValue = "0") long offset) {
        SseEmitter emitter = new SseEmitter(0L); // 不超时，由前端关闭驱动
        AtomicLong cursor = new AtomicLong(offset);
        AtomicBoolean closed = new AtomicBoolean(false);

        Runnable task = () -> {
            if (closed.get()) return;
            try {
                Map<String, Object> data = tailService.since(cursor.get());
                long next = ((Number) data.get("offset")).longValue();
                @SuppressWarnings("unchecked")
                List<String> lines = (List<String>) data.get("lines");
                if (next < cursor.get()) {
                    emitter.send(SseEmitter.event().name("reset").data("日志已轮转"));
                }
                if (!lines.isEmpty()) {
                    // 一批一个 JSON 事件，offset 由服务端精确给出，前端暂停/重连都不会错位
                    Map<String, Object> payload = new java.util.LinkedHashMap<>();
                    payload.put("lines", lines);
                    payload.put("offset", next);
                    emitter.send(SseEmitter.event().name("batch").data(JSON.toJSONString(payload)));
                }
                cursor.set(next);
            } catch (IOException e) {
                closed.set(true);
                emitter.complete();
            } catch (Exception e) {
                log.debug("[日志SSE] 推送异常 {}", e.getMessage());
            }
        };

        var future = scheduler.scheduleWithFixedDelay(task, 0, 600, TimeUnit.MILLISECONDS);
        emitter.onCompletion(() -> { closed.set(true); future.cancel(false); });
        emitter.onTimeout(() -> { closed.set(true); future.cancel(false); emitter.complete(); });
        emitter.onError(e -> { closed.set(true); future.cancel(false); });
        return emitter;
    }
}
