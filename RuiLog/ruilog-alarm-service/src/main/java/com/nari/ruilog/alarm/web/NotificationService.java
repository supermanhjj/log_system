package com.nari.ruilog.alarm.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.nari.ruilog.common.db.DbDialect;

import jakarta.annotation.PostConstruct;

/**
 * 站内通知：把「告警中」的规则事件落成每个用户一条通知，供顶栏铃铛展示未读数与弹窗。
 *
 * <p>与 Webhook 的关系：两者并行、互不影响。Webhook 往外部系统推，站内通知给登录用户看；
 * 现场没有企微/钉钉时，站内通知是唯一可用的告知通道。
 *
 * <p>去重口径是 {@code (user_id, event_id)}：同一条告警事件对同一用户只落一条，
 * 调度每分钟重复评估也不会刷屏。
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private final JdbcTemplate jdbc;

    public NotificationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void ensureSchema() {
        try {
            if (DbDialect.isMysql()) {
                // MySQL 5.7 没有 CREATE INDEX IF NOT EXISTS，索引跟在建表语句里
                jdbc.execute("""
                        CREATE TABLE IF NOT EXISTS `notifications` (
                            `id` INT NOT NULL AUTO_INCREMENT,
                            `tenant` VARCHAR(191) NOT NULL,
                            `user_id` BIGINT NOT NULL,
                            `event_id` VARCHAR(191) NOT NULL,
                            `rule_name` VARCHAR(255) NOT NULL DEFAULT '',
                            `level` VARCHAR(32) NOT NULL DEFAULT '警告',
                            `title` VARCHAR(255) NOT NULL DEFAULT '',
                            `body` VARCHAR(1024) NOT NULL DEFAULT '',
                            `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                            `read_at` DATETIME(3) NULL,
                            PRIMARY KEY (`id`),
                            UNIQUE KEY `uq_notifications_user_event` (`user_id`, `event_id`),
                            KEY `idx_notifications_user_read` (`user_id`, `read_at`)
                        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                        """);
                return;
            }
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS notifications (
                        id SERIAL PRIMARY KEY,
                        tenant TEXT NOT NULL,
                        user_id BIGINT NOT NULL,
                        event_id TEXT NOT NULL,
                        rule_name TEXT NOT NULL DEFAULT '',
                        level TEXT NOT NULL DEFAULT '警告',
                        title TEXT NOT NULL DEFAULT '',
                        body TEXT NOT NULL DEFAULT '',
                        created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        read_at TIMESTAMPTZ
                    )
                    """);
            jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_notifications_user_event "
                    + "ON notifications (user_id, event_id)");
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_notifications_user_read "
                    + "ON notifications (user_id, read_at)");
        } catch (RuntimeException ex) {
            log.warn("站内通知建表失败（不影响告警判定）：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /** 把一轮评估里的「告警中」事件落成通知；已存在则跳过。返回新落库事件数。 */
    public int ingest(String tenant, List<Map<String, Object>> events) {
        if (tenant == null || tenant.isBlank() || events == null || events.isEmpty()) {
            return 0;
        }
        int added = 0;
        for (Map<String, Object> ev : events) {
            if (!"log_rule".equals(ev.get("eventType")) || !"告警中".equals(ev.get("status"))) {
                continue;
            }
            String eventId = RuleEvaluator.str(ev.get("id"));
            if (eventId.isEmpty()) {
                continue;
            }
            String name = RuleEvaluator.str(ev.get("name"));
            String level = RuleEvaluator.str(ev.get("level"));
            try {
                added += jdbc.update("""
                        INSERT%s INTO notifications (tenant, user_id, event_id, rule_name, level, title, body)
                        SELECT ?, u.id, ?, ?, ?, ?, ?
                          FROM users u
                          JOIN tenants t ON t.id = u.tenant_id
                         WHERE t.code = ? AND u.enabled
                        %s
                        """.formatted(DbDialect.isMysql() ? " IGNORE" : "", DbDialect.isMysql() ? "" : "ON CONFLICT (user_id, event_id) DO NOTHING"),
                        tenant, eventId, name, level,
                        "【" + (level.isEmpty() ? "告警" : level) + "】" + name,
                        body(tenant, ev), tenant);
            } catch (RuntimeException ex) {
                log.warn("站内通知落库失败 tenant={} event={}：{}: {}", tenant, eventId,
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
        return added;
    }

    /** 通知正文：租户、窗口命中、关联来源、首次命中时间，与 Webhook 正文保持一致的口径。 */
    static String body(String tenant, Map<String, Object> ev) {
        StringBuilder sb = new StringBuilder("租户：").append(tenant);
        Object matched = ev.get("matched");
        if (matched != null) {
            sb.append("；窗口命中：").append(matched).append(" 条");
        }
        Object sources = ev.get("matchedSourceNames");
        if (sources instanceof List<?> list && !list.isEmpty()) {
            sb.append("；关联来源：").append(String.join("、", list.stream().map(String::valueOf).toList()));
        }
        Object first = ev.get("firstSeen");
        if (first != null) {
            sb.append("；首次命中：").append(first);
        }
        return sb.toString();
    }

    public List<Map<String, Object>> list(long userId, boolean unreadOnly, int limit) {
        int size = Math.min(Math.max(limit, 1), 100);
        String sql = "SELECT id, tenant, event_id, rule_name, level, title, body, created_at, read_at "
                + "FROM notifications WHERE user_id = ?"
                + (unreadOnly ? " AND read_at IS NULL" : "")
                + " ORDER BY id DESC LIMIT " + size;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(sql, userId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("tenant", r.get("tenant"));
            m.put("eventId", r.get("event_id"));
            m.put("ruleName", r.get("rule_name"));
            m.put("level", r.get("level"));
            m.put("title", r.get("title"));
            m.put("body", r.get("body"));
            m.put("createdAt", AlarmTime.toLocal(r.get("created_at")));
            m.put("read", r.get("read_at") != null);
            out.add(m);
        }
        return out;
    }

    public long unreadCount(long userId) {
        try {
            Long n = jdbc.queryForObject(
                    "SELECT count(*) FROM notifications WHERE user_id = ? AND read_at IS NULL",
                    Long.class, userId);
            return n == null ? 0 : n;
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    public int markRead(long userId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        List<Long> clean = ids.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (clean.isEmpty()) {
            return 0;
        }
        String marks = String.join(",", java.util.Collections.nCopies(clean.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.addAll(clean);
        return jdbc.update("UPDATE notifications SET read_at = now() "
                + "WHERE user_id = ? AND read_at IS NULL AND id IN (" + marks + ")", args.toArray());
    }

    public int markAllRead(long userId) {
        return jdbc.update("UPDATE notifications SET read_at = now() "
                + "WHERE user_id = ? AND read_at IS NULL", userId);
    }
}
