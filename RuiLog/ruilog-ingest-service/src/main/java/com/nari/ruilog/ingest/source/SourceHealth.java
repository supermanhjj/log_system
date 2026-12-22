package com.nari.ruilog.ingest.source;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.schema.LogSchema;

/**
 * 数据源静默状态 → 平台自监测事件（Python source_health.py 移植）。
 *
 * <p>「告警中 / 异常」是按日志静默时长推导的，只停在页面状态就没人能消缺。
 * 这里把同一份判定落到 platform_health_events，与 system-service 的组件自监测同表同口径，
 * 让数据源状态与告警中心事件同源：进入告警写/更新事件，恢复置"已恢复"并保留历史。
 * 同一来源 60 秒内只处理一次，避免每次列表刷新都写库。
 */
@Component
public class SourceHealth {

    private static final Logger log = LoggerFactory.getLogger(SourceHealth.class);

    private static final List<String> LABEL_ALARM = List.of("告警中", "异常");
    private static final long MIN_INTERVAL = 60;
    private static final int STALE_HOURS = Env.getInt("SOURCE_EVENT_STALE_HOURS", 24);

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

    private static final String STALE = """
            UPDATE platform_health_events
               SET status='已恢复', recovered_at=?, updated_at=?, health_status='ok',
                   detail=COALESCE(detail, '') || ?
             WHERE status='告警中' AND event_id LIKE 'source:%' AND last_seen < ?
            """;

    @FunctionalInterface
    public interface Executor {
        void run(String sql, Object... args);
    }

    private record Last(String status, long ts) {
    }

    private final Map<String, Last> last = new ConcurrentHashMap<>();

    /** 把单个数据源的状态落成平台事件（失败不影响列表本身）。 */
    public void report(String tenant, Map<String, Object> item, int warnMin, int offlineMin,
                       Executor executor) {
        String status = LogSchema.str(item.get("status"));
        String key = LogSchema.str(item.get("sourceKey"));
        if (key.isEmpty()) {
            return;
        }
        String eventId = "source:" + tenant + ":" + key;
        long nowTs = System.currentTimeMillis() / 1000;
        Last prev = last.get(eventId);
        boolean changed = prev == null || !prev.status().equals(status);
        if (!changed && nowTs - prev.ts() < MIN_INTERVAL * 5) {
            return;
        }
        last.put(eventId, new Last(status, nowTs));

        // 与 platform_health.py 写入口径一致：UTC naive（告警页会按 UTC 再转 CST）
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        String name = LogSchema.firstNonEmpty(item.get("name"), key) + " 日志静默";
        String detail = LogSchema.truncate(LogSchema.str(item.get("statusReason")), 500);

        try {
            if (LABEL_ALARM.contains(status)) {
                String level = "异常".equals(status) ? "严重" : "警告";
                executor.run(UPSERT, eventId, name, level, "数据源监测",
                        LogSchema.truncate(key, 64), "数据源",
                        "异常".equals(status) ? "fail" : "warn", detail, now, now, now);
                if (changed) {
                    log.warn("告警产生：数据源 {}（{}）日志静默告警，{}",
                            LogSchema.firstNonEmpty(item.get("name"), key), key, detail);
                }
            } else if ("运行中".equals(status) || "维护中".equals(status)) {
                // 运行中恢复写入 → 收口；人工置为维护中 → 也收口，避免告警长期挂账
                executor.run(RECOVER, now, now, "已恢复：" + detail, eventId);
                if (prev != null && LABEL_ALARM.contains(prev.status())) {
                    log.info("告警恢复：数据源 {}（{}）状态转为 {}，{}",
                            LogSchema.firstNonEmpty(item.get("name"), key), key, status, detail);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("数据源静默事件写入失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /**
     * 数据源已删除或已从来源列表消失时，立即收口其仍在“告警中”的日志静默事件。
     *
     * <p>不再出现在当前合并来源列表里的 key 不可能继续产生心跳，等待 24 小时陈旧回收
     * 会让告警长期挂账；这里按当前来源全集做一次对账，只保留仍在监测的来源事件。
     */
    public void reconcileMissing(String tenant, Collection<String> presentKeys, Executor executor) {
        String prefix = "source:" + tenant + ":";
        LinkedHashMap<String, Boolean> present = new LinkedHashMap<>();
        if (presentKeys != null) {
            for (String key : presentKeys) {
                if (key != null && !key.isEmpty()) {
                    present.put(key, Boolean.TRUE);
                }
            }
        }
        StringBuilder sql = new StringBuilder("""
                UPDATE platform_health_events
                   SET status='已恢复', recovered_at=?, updated_at=?, health_status='ok',
                       detail=CONCAT(COALESCE(detail, ''), ?)
                 WHERE status='告警中' AND event_id LIKE ? ESCAPE '!'
                """);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        List<Object> args = new ArrayList<>();
        args.add(now);
        args.add(now);
        args.add("（数据源已删除或已从来源列表移除，自动收口）");
        args.add(escapeLike(prefix) + "%");
        if (!present.isEmpty()) {
            sql.append(" AND event_id NOT IN (");
            boolean first = true;
            for (String key : present.keySet()) {
                if (!first) {
                    sql.append(", ");
                }
                sql.append("?");
                args.add(prefix + key);
                first = false;
            }
            sql.append(")");
        }
        try {
            executor.run(sql.toString(), args.toArray());
        } catch (RuntimeException ex) {
            log.warn("已删除数据源的静默事件收口失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    private static String escapeLike(String s) {
        return s.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    /** 把长期没有评估的静默事件置为已恢复（避免假告警永久挂账）。 */
    public void reconcileStale(Executor executor) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime cutoff = now.minusHours(STALE_HOURS);
        String note = "（已超过 " + STALE_HOURS + " 小时未再评估，来源可能已下线或改名，自动收口）";
        try {
            executor.run(STALE, now, now, note, cutoff);
        } catch (RuntimeException ex) {
            log.warn("陈旧静默事件收口失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /** 仅供单测/巡检排查：当前内存中的状态快照。 */
    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        last.forEach((k, v) -> out.put(k, v.status()));
        return out;
    }
}
