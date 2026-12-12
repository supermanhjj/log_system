package com.nari.ruilog.system.monitor;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * 后台任务（与 Python 版三个 startup 线程一一对应）：
 * 1) 平台健康事件：每 10 秒采样一次，把 fail/warn 落 platform_health_events；
 * 2) 跨天索引滚动：每 5 分钟为启用租户建当天索引并切写别名；
 * 3) 保留策略绑定：启动后把 ILM 策略绑到存量日期索引，成功一次即退出。
 */
@Component
public class PlatformHealthService {

    private static final Logger log = LoggerFactory.getLogger(PlatformHealthService.class);
    private static final int POLL_SECONDS = 10;
    /** 每 30 轮（约 5 分钟）打一条巡检摘要日志。 */
    private static final int HEARTBEAT_ROUNDS = 30;

    private final MonitorService monitor;
    private final JdbcTemplate jdbc;
    private final com.nari.ruilog.system.storage.StorageService storage;

    public PlatformHealthService(MonitorService monitor, JdbcTemplate jdbc,
                                 com.nari.ruilog.system.storage.StorageService storage) {
        this.monitor = monitor;
        this.jdbc = jdbc;
        this.storage = storage;
    }

    @PostConstruct
    public void start() {
        daemon("platform-health-events", this::healthLoop);
        daemon("index-rollover", this::rolloverLoop);
        daemon("retention-bootstrap", this::retentionLoop);
    }

    private void daemon(String name, Runnable body) {
        Thread thread = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable ex) {
                log.warn("后台任务 {} 退出：{}: {}", name, ex.getClass().getSimpleName(), ex.getMessage());
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
    }

    // ------------------------------------------------------------------ 健康事件

    private void healthLoop() {
        sleep(5000);
        long round = 0;
        while (true) {
            try {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> items =
                        (List<Map<String, Object>>) monitor.collectHealth().get("items");
                record(items);
                // 每 5 分钟留一条巡检摘要：一是平台自监测本身要有可观测的“活着的证据”，
                // 二是避免数据源静默告警把“按需打日志”的服务误判成离线。
                if (round++ % HEARTBEAT_ROUNDS == 0) {
                    int bad = 0;
                    for (Map<String, Object> item : items) {
                        String st = String.valueOf(item.get("status")).toLowerCase();
                        if ("fail".equals(st) || "warn".equals(st)) {
                            bad++;
                        }
                    }
                    log.info("平台健康巡检完成：组件 {} 个，异常 {} 个", items.size(), bad);
                }
            } catch (Exception ex) {
                log.warn("平台健康自监测记录失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            }
            sleep(POLL_SECONDS * 1000L);
        }
    }

    void record(List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        List<String> activeIds = new ArrayList<>();
        for (Map<String, Object> item : items) {
            String status = String.valueOf(item.get("status")).toLowerCase();
            if (!"fail".equals(status) && !"warn".equals(status)) {
                continue;
            }
            // 待机组、未部署的可选组件不能作为故障告警
            if (Boolean.FALSE.equals(item.get("enabled")) && !Boolean.TRUE.equals(item.get("standby"))) {
                continue;
            }
            String name = String.valueOf(item.getOrDefault("name", item.getOrDefault("id", "未知组件")));
            String group = String.valueOf(item.getOrDefault("group", "平台"));
            String eventId = "health:" + item.getOrDefault("id", name);
            activeIds.add(eventId);
            String eventName = "fail".equals(status) ? name + " 不可达" : name + " 异常";
            String level = "fail".equals(status) ? "严重" : "警告";
            String detail = truncate(String.valueOf(item.getOrDefault("detail", "")), 500);

            List<String> existing = jdbc.queryForList(
                    "SELECT status FROM platform_health_events WHERE event_id=?", String.class, eventId);
            if (!existing.isEmpty() && "告警中".equals(existing.get(0))) {
                jdbc.update("""
                        UPDATE platform_health_events
                           SET name=?, level=?, source=?, component=?, group_name=?,
                               health_status=?, detail=?, last_seen=?, updated_at=?
                         WHERE event_id=?
                        """, eventName, level, "平台自监测 / " + group, item.get("id"), group,
                        status, detail, now, now, eventId);
            } else {
                jdbc.update("""
                        INSERT INTO platform_health_events
                            (event_id, name, level, source, component, group_name,
                             health_status, detail, status, first_seen, last_seen, recovered_at, updated_at)
                        VALUES (?,?,?,?,?,?,?,?,'告警中',?,?,NULL,?)
                        ON CONFLICT (event_id) DO UPDATE SET
                            name=EXCLUDED.name, level=EXCLUDED.level, source=EXCLUDED.source,
                            component=EXCLUDED.component, group_name=EXCLUDED.group_name,
                            health_status=EXCLUDED.health_status, detail=EXCLUDED.detail,
                            status='告警中', first_seen=EXCLUDED.first_seen,
                            last_seen=EXCLUDED.last_seen, recovered_at=NULL,
                            updated_at=EXCLUDED.updated_at
                        """, eventId, eventName, level, "平台自监测 / " + group, item.get("id"), group,
                        status, detail, now, now, now);
            }
        }

        // 只回收本模块负责的 health:* 事件，source:*/mq:* 由各自模块关闭
        List<String> stale = jdbc.queryForList(
                "SELECT event_id FROM platform_health_events WHERE status='告警中' AND event_id LIKE 'health:%'",
                String.class);
        for (String eventId : stale) {
            if (activeIds.contains(eventId)) {
                continue;
            }
            jdbc.update("""
                    UPDATE platform_health_events
                       SET status='已恢复', recovered_at=?, updated_at=?
                     WHERE event_id=?
                    """, now, now, eventId);
        }
    }

    // ------------------------------------------------------------------ 索引滚动 / 保留策略

    private void rolloverLoop() {
        sleep(10000);
        while (true) {
            try {
                Map<String, Object> result = storage.ensureAllTenantIndices();
                if (!String.valueOf(result.get("ok")).equals(String.valueOf(result.get("total")))) {
                    log.warn("部分租户索引未就绪（{}），5 分钟后重试", result);
                }
            } catch (Exception ex) {
                log.warn("租户索引巡检失败，5 分钟后重试：{}: {}",
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
            sleep(300_000L);
        }
    }

    private void retentionLoop() {
        sleep(5000);
        while (true) {
            try {
                Map<String, Object> cfg = storage.readConfig();
                Map<String, Object> applied = storage.applyDetailRetention(
                        ((Number) cfg.get("retainDays")).intValue(),
                        String.valueOf(cfg.get("hotColdStrategy")));
                log.info("保留策略已绑定到存量索引：{}", applied);
                return;
            } catch (Exception ex) {
                log.warn("保留策略绑定失败，60 秒后重试：{}: {}",
                        ex.getClass().getSimpleName(), truncate(String.valueOf(ex.getMessage()), 160));
                sleep(60_000L);
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }
}
