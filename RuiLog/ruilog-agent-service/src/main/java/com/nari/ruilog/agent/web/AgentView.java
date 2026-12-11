package com.nari.ruilog.agent.web;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.nari.ruilog.common.db.Jsonb;
import com.nari.ruilog.common.util.TimeFmt;

/** Agent 行映射与状态推导（Python row_to_agent / derive_status / resolve_ip）。 */
public final class AgentView {

    public static final String DEFAULT_TENANT = "i6000";
    public static final int DEFAULT_TIMEOUT_SEC = 180;
    public static final ZoneId CST = ZoneId.of("Asia/Shanghai");

    /** 心跳超时默认 3 分钟（原型口径）；排序按离线、异常、告警中、维护中、运行中。 */
    public static final Map<String, Integer> STATUS_RANK = Map.of(
            "离线", 0, "异常", 1, "告警中", 2, "维护中", 3, "运行中", 4);

    private AgentView() {
    }

    public static String toLocal(Object ts) {
        if (ts == null) {
            return null;
        }
        if (ts instanceof Number n) {
            return TimeFmt.cst(Instant.ofEpochMilli(n.longValue()).atZone(CST).toOffsetDateTime());
        }
        if (ts instanceof String s) {
            String text = s.replace("Z", "+00:00");
            try {
                return TimeFmt.cst(OffsetDateTime.parse(text));
            } catch (RuntimeException ignored) {
                return s;
            }
        }
        return TimeFmt.cst(ts);
    }

    public static String toLocal(long epochMs) {
        return TimeFmt.cst(Instant.ofEpochMilli(epochMs).atZone(CST).toOffsetDateTime());
    }

    public static Map<String, Object> rowToAgent(Map<String, Object> r) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("id", r.get("id"));
        a.put("tenant", str(r.get("tenant_id")).isEmpty() ? DEFAULT_TENANT : r.get("tenant_id"));
        a.put("hostname", r.get("hostname"));
        a.put("ip", str(r.get("ip")).isEmpty() ? "—" : r.get("ip"));
        a.put("observedIp", r.get("observed_ip"));
        a.put("version", str(r.get("version")).isEmpty() ? "—" : r.get("version"));
        a.put("region", str(r.get("region")).isEmpty() ? "—" : r.get("region"));
        a.put("os", r.get("os"));
        a.put("statusOverride", r.get("status_override"));
        a.put("heartbeatTimeoutSec", r.get("heartbeat_timeout_sec"));
        a.put("hostValues", listOr(r.get("host_values")));
        a.put("sourceKeys", listOr(r.get("source_keys")));
        a.put("fieldMap", Jsonb.map(r.get("field_map")));
        a.put("config", Jsonb.map(r.get("config")));
        a.put("tags", listOr(r.get("tags")));
        a.put("extra", Jsonb.map(r.get("extra")));
        a.put("note", r.get("note"));
        a.put("heartbeatCount", r.get("heartbeat_count") == null ? 0 : r.get("heartbeat_count"));
        a.put("firstSeen", toLocal(r.get("first_seen")));
        a.put("lastSeen", toLocal(r.get("last_seen")));
        a.put("createdAt", toLocal(r.get("created_at")));
        a.put("updatedAt", toLocal(r.get("updated_at")));
        return a;
    }

    /**
     * IP 三级来源：人工登记优先，其次采集端自报，最后服务端观测。
     *
     * <p>人工值永不被自动值覆盖；自动值随每次心跳更新（Redis 实时 + PG observed_ip 持久兜底），
     * 容器重建 / Agent 换 IP 能自动跟上，无需重新登记。
     */
    public static Map<String, Object> resolveIp(Map<String, Object> a, Map<String, Object> hb) {
        String manual = "—".equals(str(a.get("ip"))) ? "" : str(a.get("ip"));
        String reported = str(hb.get("ip"));
        String observed = str(hb.get("peerIp")).isEmpty() ? str(a.get("observedIp")) : str(hb.get("peerIp"));
        Map<String, Object> out = new LinkedHashMap<>();
        if (!manual.isEmpty()) {
            out.put("ip", manual);
            out.put("ipSource", "人工登记");
            out.put("observedIp", observed.isEmpty() ? null : observed);
            return out;
        }
        if (!reported.isEmpty()) {
            out.put("ip", reported);
            out.put("ipSource", "Agent 自报");
            out.put("observedIp", observed.isEmpty() ? null : observed);
            return out;
        }
        if (!observed.isEmpty()) {
            out.put("ip", observed);
            out.put("ipSource", "服务端观测");
            out.put("observedIp", observed);
            return out;
        }
        out.put("ip", "—");
        out.put("ipSource", null);
        out.put("observedIp", null);
        return out;
    }

    public static Map<String, Object> deriveStatus(Map<String, Object> row, Map<String, Object> hb) {
        Map<String, Object> a = rowToAgent(row);
        String override = str(a.get("statusOverride"));
        long now = System.currentTimeMillis();
        Long lastTs = hb.get("lastTs") instanceof Number n ? n.longValue() : null;
        if (lastTs == null && a.get("lastSeen") != null) {
            // Redis 不可用/重启后降级：用 PG 记录近似（按东八区解释）
            try {
                lastTs = LocalDateTime
                        .parse(str(a.get("lastSeen")), DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                        .atZone(CST).toInstant().toEpochMilli();
            } catch (RuntimeException ignored) {
                lastTs = null;
            }
        }
        Double gap = lastTs == null ? null : (now - lastTs) / 1000.0;
        int timeout = a.get("heartbeatTimeoutSec") instanceof Number n && n.intValue() > 0
                ? n.intValue() : DEFAULT_TIMEOUT_SEC;
        List<Double> intervals = new ArrayList<>();
        for (Object o : listOr(hb.get("intervals"))) {
            if (o instanceof Number n && n.doubleValue() > 0) {
                intervals.add(n.doubleValue());
            }
        }
        Double avg = intervals.isEmpty() ? null
                : round1(intervals.stream().mapToDouble(Double::doubleValue).average().orElse(0));

        String label;
        String reason;
        if (!override.isEmpty()) {
            label = "维护中";
            reason = "人工置为「" + override + "」";
        } else if (gap == null) {
            label = "离线";
            reason = "从未收到心跳";
        } else if (gap > timeout) {
            label = "离线";
            reason = "已 " + round1(gap / 60) + " 分钟无心跳（阈值 " + (timeout / 60) + " 分钟）";
        } else if (avg != null && avg > 90) {
            label = "告警中";
            reason = "心跳间隔偏大，近 " + intervals.size() + " 次平均 " + avg + "s";
        } else {
            label = "运行中";
            reason = round1(gap) + " 秒前收到心跳";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", label);
        out.put("reason", reason);
        out.put("statusReason", reason);
        out.put("gapSec", gap == null ? null : round1(gap));
        out.put("timeoutSec", timeout);
        out.put("avgIntervalSec", avg);
        Object hbCount = hb.get("count");
        out.put("heartbeatCount", hbCount instanceof Number n && n.longValue() > 0
                ? hbCount : a.get("heartbeatCount"));
        return out;
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    static List<Object> listOr(Object v) {
        if (v instanceof List<?> l) {
            return new ArrayList<>(l);
        }
        if (v == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(Jsonb.list(v));
    }
}
