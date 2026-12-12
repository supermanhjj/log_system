package com.nari.ruilog.ingest.source;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nari.ruilog.ingest.schema.LogSchema;

/**
 * MQ 写入降级状态：进程内状态 + 平台自监测事件（Python mq_health.py 移植）。
 *
 * <p>MQ 不可用时网关会降级直写 ES 保证日志不丢，但响应只回 ok=true 的话，
 * 采集端不重试、页面也看不出「当前在降级写」。这里把降级固化成一个可查询状态，
 * 并落一条 mq:ingest 平台事件，恢复后置"已恢复"，告警中心可见。
 */
@Component
public class MqHealth {

    private static final Logger log = LoggerFactory.getLogger(MqHealth.class);

    public static final String EVENT_ID = "mq:ingest";
    private static final long MIN_INTERVAL = 60;

    private static final String UPSERT = """
            INSERT INTO platform_health_events
              (event_id, name, level, source, component, group_name, health_status, detail,
               status, first_seen, last_seen, recovered_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, '告警中', ?, ?, NULL, ?)
            ON CONFLICT (event_id) DO UPDATE SET
              name = EXCLUDED.name,
              level = EXCLUDED.level,
              health_status = EXCLUDED.health_status,
              detail = EXCLUDED.detail,
              last_seen = EXCLUDED.last_seen,
              updated_at = EXCLUDED.updated_at,
              first_seen = CASE WHEN platform_health_events.status = '已恢复'
                                THEN EXCLUDED.first_seen ELSE platform_health_events.first_seen END,
              status = CASE WHEN platform_health_events.status = '已恢复'
                            THEN '告警中' ELSE platform_health_events.status END,
              recovered_at = CASE WHEN platform_health_events.status = '已恢复'
                                  THEN NULL ELSE platform_health_events.recovered_at END
            """;

    private static final String RECOVER = """
            UPDATE platform_health_events
               SET status='已恢复', recovered_at=?, updated_at=?,
                   health_status='ok', detail=?
             WHERE event_id=? AND status='告警中'
            """;

    private final Map<String, Object> state = new LinkedHashMap<>();
    private long lastEventAt;

    public MqHealth() {
        state.put("active", false);
        state.put("backend", "");
        state.put("reason", "");
        state.put("sinceTs", null);
    }

    public synchronized Map<String, Object> snapshot() {
        return new LinkedHashMap<>(state);
    }

    public synchronized boolean isActive() {
        return Boolean.TRUE.equals(state.get("active"));
    }

    /** 接口响应里附带的最小状态，避免调用方把降级写当成正常 MQ 写入。 */
    public Map<String, Object> statusFields() {
        Map<String, Object> snap = snapshot();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("degraded", Boolean.TRUE.equals(snap.get("active")));
        out.put("degradation", Boolean.TRUE.equals(snap.get("active")) ? snap : null);
        return out;
    }

    public void noteFailure(String backend, String reason, SourceHealth.Executor executor) {
        long nowTs = System.currentTimeMillis() / 1000;
        boolean due;
        boolean wasActive;
        synchronized (this) {
            wasActive = Boolean.TRUE.equals(state.get("active"));
            if (!wasActive) {
                state.put("active", true);
                state.put("backend", backend);
                state.put("reason", LogSchema.truncate(reason, 300));
                state.put("sinceTs", nowTs);
            } else {
                state.put("backend", backend);
                state.put("reason", LogSchema.truncate(reason, 300));
            }
            due = !wasActive || nowTs - lastEventAt >= MIN_INTERVAL;
            if (due) {
                lastEventAt = nowTs;
            }
        }
        if (!due) {
            return;
        }
        LocalDateTime now = LocalDateTime.ofInstant(java.time.Instant.now(), ZoneOffset.UTC);
        try {
            executor.run(UPSERT, EVENT_ID, "日志写入链路 MQ 降级", "警告", "采集网关", "mq", "数据接入",
                    "warn", LogSchema.truncate(backend + " 写入失败，已降级直写 Elasticsearch：" + reason, 500),
                    now, now, now);
        } catch (RuntimeException ex) {
            log.warn("MQ 降级事件写入失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    public void noteSuccess(SourceHealth.Executor executor) {
        if (!isActive()) {
            return;
        }
        LocalDateTime now = LocalDateTime.ofInstant(java.time.Instant.now(), ZoneOffset.UTC);
        try {
            executor.run(RECOVER, now, now, "已恢复：MQ 写入链路正常", EVENT_ID);
        } catch (RuntimeException ex) {
            log.warn("MQ 恢复事件写入失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            return;
        }
        synchronized (this) {
            state.put("active", false);
            state.put("backend", "");
            state.put("reason", "");
            state.put("sinceTs", null);
        }
    }
}
