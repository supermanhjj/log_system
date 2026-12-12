package com.nari.ruilog.alarm.web;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nari.ruilog.common.config.Config;

/**
 * 告警通知出口：目前实现 Webhook（企业微信/钉钉/飞书机器人或自建网关），
 * 短信/邮件留作后续 SPI——不再让 notify 字段只入库不生效。
 *
 * <p>去重：alarm_notify_state 记录每个事件最近一次通知时间，冷却期内不重复推送；
 * 多副本下先用条件 UPDATE 抢占，抢不到再 INSERT，主键冲突即视为已被别的副本通知。
 * 通知失败不重试（冷却期已占用），下一轮评估仍会命中并重新通知。
 */
@Component
public class AlarmNotifier {

    private static final Logger log = LoggerFactory.getLogger(AlarmNotifier.class);

    private static final String WEBHOOK_URL = Config.get("ALARM_WEBHOOK_URL", "");
    private static final long COOLDOWN_SEC =
            Math.max(60, Config.getInt("ALARM_NOTIFY_COOLDOWN_SECONDS", 1800));
    private static final int TIMEOUT_SEC = Math.max(1, Config.getInt("ALARM_WEBHOOK_TIMEOUT_SECONDS", 5));

    private final JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(TIMEOUT_SEC)).build();

    private volatile long lastSkipLogAt;

    public AlarmNotifier(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean webhookEnabled() {
        return !WEBHOOK_URL.isBlank();
    }

    /** 规则是否要求 Webhook：notify 里出现 webhook（或兼容 wecom 旧值）即视为需要。 */
    public static boolean wantsWebhook(Object notify) {
        if (notify == null) {
            return false;
        }
        for (String v : String.valueOf(notify).split(",")) {
            String s = v.trim().toLowerCase();
            if ("webhook".equals(s) || "wecom".equals(s)) {
                return true;
            }
        }
        return false;
    }

    /** 尝试通知；冷却期内或已被其它副本认领时静默跳过。 */
    public void notify(String tenant, Map<String, Object> event, Map<String, Object> rule) {
        if (!webhookEnabled()) {
            long now = System.currentTimeMillis();
            if (now - lastSkipLogAt > 300_000) {
                lastSkipLogAt = now;
                log.info("告警命中但未配置 ALARM_WEBHOOK_URL，通知跳过（租户 {}，事件 {}）",
                        tenant, event.get("id"));
            }
            return;
        }
        String eventId = String.valueOf(event.get("id"));
        if (!claim(tenant, eventId)) {
            return;
        }
        try {
            Map<String, Object> payload = payload(tenant, event, rule);
            String body = json.writeValueAsString(payload);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(WEBHOOK_URL))
                    .timeout(Duration.ofSeconds(TIMEOUT_SEC))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 300) {
                log.warn("告警 Webhook 返回 {}，租户 {}，事件 {}：{}",
                        resp.statusCode(), tenant, eventId, truncate(resp.body(), 200));
            } else {
                log.info("告警已推送 Webhook：租户 {}，事件 {}，规则 {}",
                        tenant, eventId, event.get("name"));
            }
        } catch (RuntimeException ex) {
            log.warn("告警 Webhook 发送失败，租户 {}，事件 {}：{}: {}",
                    tenant, eventId, ex.getClass().getSimpleName(), ex.getMessage());
        } catch (Exception ex) {
            log.warn("告警 Webhook 发送失败，租户 {}，事件 {}：{}: {}",
                    tenant, eventId, ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /** 抢占冷却窗口：返回 true 表示本副本负责本次通知。 */
    private boolean claim(String tenant, String eventId) {
        Timestamp now = Timestamp.from(Instant.now());
        Timestamp cutoff = Timestamp.from(Instant.now().minusSeconds(COOLDOWN_SEC));
        try {
            int updated = jdbc.update(
                    "UPDATE alarm_notify_state SET last_notified_at = ? "
                            + "WHERE tenant = ? AND event_id = ? AND last_notified_at < ?",
                    now, tenant, eventId, cutoff);
            if (updated > 0) {
                return true;
            }
            jdbc.update("INSERT INTO alarm_notify_state (tenant, event_id, last_notified_at) VALUES (?, ?, ?)",
                    tenant, eventId, now);
            return true;
        } catch (DuplicateKeyException ex) {
            return false;
        } catch (RuntimeException ex) {
            // 去重表不可用时宁可发一次，也不要静默丢告警
            log.debug("通知去重表不可用，按放行处理：{}", ex.getMessage());
            return true;
        }
    }

    private static Map<String, Object> payload(String tenant, Map<String, Object> event, Map<String, Object> rule) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("msgtype", "text");
        Map<String, Object> text = new LinkedHashMap<>();
        StringBuilder sb = new StringBuilder("【瑞行·日志告警】");
        sb.append(RuleEvaluator.str(event.get("level"))).append(" · ")
                .append(RuleEvaluator.str(event.get("name")));
        sb.append("\n租户：").append(tenant);
        Object matched = event.get("matched");
        if (matched != null) {
            sb.append("\n窗口命中：").append(matched).append(" 条");
        }
        Object sources = event.get("matchedSourceNames");
        if (sources instanceof List<?> list && !list.isEmpty()) {
            sb.append("\n关联来源：").append(String.join("、", list.stream().map(String::valueOf).toList()));
        }
        String sample = sampleText(event);
        if (!sample.isEmpty()) {
            sb.append("\n样例：").append(sample);
        }
        Object first = event.get("firstSeen");
        if (first != null) {
            sb.append("\n首次命中：").append(first);
        }
        if (rule != null && rule.get("window_minutes") != null) {
            sb.append("\n告警规则：").append(rule.get("window_minutes")).append(" 分钟内 ≥ ")
                    .append(rule.get("threshold")).append(" 条");
        }
        text.put("content", sb.toString());
        out.put("text", text);
        out.put("tenant", tenant);
        out.put("eventId", event.get("id"));
        out.put("alarmLevel", event.get("level"));
        return out;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String sampleText(Map<String, Object> event) {
        Object sample = event.get("sample");
        if (!(sample instanceof Map<?, ?> m)) {
            return "";
        }
        Map<String, Object> map = RuleEvaluator.mapOf(m);
        String msg = RuleEvaluator.str(map.get("message"));
        if (msg.isEmpty()) {
            msg = RuleEvaluator.str(map.get("log"));
        }
        String src = RuleEvaluator.str(map.get("sourceName"));
        String text = (src.isEmpty() ? "" : src + "：") + msg;
        return truncate(text, 300);
    }
}
