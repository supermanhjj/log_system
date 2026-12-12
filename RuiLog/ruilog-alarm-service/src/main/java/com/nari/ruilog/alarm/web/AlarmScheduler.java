package com.nari.ruilog.alarm.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.config.Config;

/**
 * 告警后台评估：不依赖有人打开页面，按固定周期对所有启用租户做一次判定并推通知。
 *
 * <p>页面接口仍走同一套 buildEvents（15s 缓存），所以后台与页面看到的事件、状态一致。
 * 多副本部署时建议只在一个副本开 ALARM_SCHEDULER_ENABLED=true，或依赖
 * alarm_notify_state 的冷却抢占避免重复推送。
 */
@Component
public class AlarmScheduler {

    private static final Logger log = LoggerFactory.getLogger(AlarmScheduler.class);

    private static final boolean ENABLED = Config.getFlag("ALARM_SCHEDULER_ENABLED", true);
    private static final int TICK_LOG_SECONDS = Math.max(60,
            Config.getInt("ALARM_SCHEDULER_LOG_SECONDS", 600));

    private final AlarmController controller;
    private final AlarmNotifier notifier;
    private final NotificationService notifications;
    private final JdbcTemplate jdbc;
    private volatile long lastSummaryAt;

    public AlarmScheduler(AlarmController controller, AlarmNotifier notifier,
                          NotificationService notifications, JdbcTemplate jdbc) {
        this.controller = controller;
        this.notifier = notifier;
        this.notifications = notifications;
        this.jdbc = jdbc;
    }

    @Scheduled(initialDelayString = "${ALARM_SCHEDULER_INITIAL_DELAY_MS:30000}",
            fixedDelayString = "${ALARM_SCHEDULER_INTERVAL_MS:60000}")
    public void evaluateAll() {
        if (!ENABLED) {
            return;
        }
        List<String> tenants;
        try {
            tenants = jdbc.queryForList(
                    "SELECT DISTINCT tenant FROM alarm_rules WHERE enabled = TRUE ORDER BY tenant",
                    String.class);
        } catch (RuntimeException ex) {
            log.warn("告警后台评估跳过：读取租户规则失败 {}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            return;
        }
        if (tenants.isEmpty()) {
            return;
        }
        int evaluated = 0;
        int firing = 0;
        int pushed = 0;
        int inApp = 0;
        for (String tenant : tenants) {
            if (tenant == null || tenant.isBlank()) {
                continue;
            }
            try {
                Map<Long, Map<String, Object>> rules = loadRules(tenant);
                List<Map<String, Object>> events = controller.buildEvents(tenant);
                evaluated++;
                // 站内通知：与本轮是否配置 Webhook 无关，保证现场没有外部机器人时也能看到告警
                inApp += notifications.ingest(tenant, events);
                for (Map<String, Object> ev : events) {
                    if (!"log_rule".equals(ev.get("eventType"))) {
                        continue;
                    }
                    if (!"告警中".equals(ev.get("status"))) {
                        continue;
                    }
                    firing++;
                    Map<String, Object> rule = ruleOf(ev, rules);
                    if (rule == null || !AlarmNotifier.wantsWebhook(rule.get("notify"))) {
                        continue;
                    }
                    if (!notifier.webhookEnabled()) {
                        continue;
                    }
                    notifier.notify(tenant, ev, rule);
                    pushed++;
                }
            } catch (RuntimeException ex) {
                log.warn("租户 {} 告警后台评估失败：{}: {}", tenant,
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
        long now = System.currentTimeMillis();
        if (now - lastSummaryAt >= TICK_LOG_SECONDS * 1000L) {
            lastSummaryAt = now;
            log.info("告警后台评估完成：租户 {} 个，告警中事件 {} 条，站内通知新增 {} 条，Webhook 候选 {} 条，间隔 {}s",
                    evaluated, firing, inApp, pushed, Config.getInt("ALARM_SCHEDULER_INTERVAL_MS", 60000) / 1000);
        }
    }

    private Map<Long, Map<String, Object>> loadRules(String tenant) {
        Map<Long, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT id, name, notify, level, window_minutes, threshold FROM alarm_rules "
                        + "WHERE enabled = TRUE AND tenant = ?", tenant)) {
            Object id = r.get("id");
            if (id instanceof Number n) {
                out.put(n.longValue(), r);
            }
        }
        return out;
    }

    private static Map<String, Object> ruleOf(Map<String, Object> event, Map<Long, Map<String, Object>> rules) {
        String id = RuleEvaluator.str(event.get("id"));
        if (!id.startsWith("rule:")) {
            return null;
        }
        try {
            return rules.get(Long.parseLong(id.substring("rule:".length())));
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
