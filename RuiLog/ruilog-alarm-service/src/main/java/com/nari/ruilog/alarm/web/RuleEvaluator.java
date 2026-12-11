package com.nari.ruilog.alarm.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.nari.ruilog.alarm.es.EsClient;
import com.nari.ruilog.common.web.BizException;

/**
 * 单条规则的实时判定 + 关联检索语句生成。
 *
 * <p>判定只做两件事：窗口内计数是否过阈值、取首批/末次命中时间与样例日志。
 * 事件的人工状态（已恢复/维护中）不在这里，由控制器查 alarm_event_states 覆盖，
 * 这样 ES 里的事实与人工处置记录互不污染。
 */
class RuleEvaluator {

    private static final Logger log = LoggerFactory.getLogger(RuleEvaluator.class);

    static final Map<String, String> LOG_CLASS_LABELS = new LinkedHashMap<>();

    static {
        LOG_CLASS_LABELS.put("system", "系统日志");
        LOG_CLASS_LABELS.put("middleware", "中间件日志");
        LOG_CLASS_LABELS.put("database", "数据库日志");
        LOG_CLASS_LABELS.put("business", "业务日志");
        LOG_CLASS_LABELS.put("network", "网络日志");
        LOG_CLASS_LABELS.put("container", "容器日志");
    }

    private static final Set<String> NUMERIC_TYPES = Set.of(
            "integer", "long", "short", "byte", "float", "double", "scaled_float", "half_float");
    private static final Set<String> CONTENT_TYPES = Set.of("text", "match_only_text", "wildcard");
    private static final Set<String> DIM_TYPES = Set.of("keyword");
    private static final Set<String> TEXT_TYPES = union(CONTENT_TYPES, DIM_TYPES);
    private static final Set<String> SCALAR_TYPES = union(NUMERIC_TYPES, DIM_TYPES);

    static {
        SCALAR_TYPES.addAll(Set.of("boolean", "ip", "date"));
    }

    private static final Map<String, List<String>> ROLE_CANDIDATES = new LinkedHashMap<>();

    static {
        ROLE_CANDIDATES.put("time", List.of("@timestamp", "timestamp", "time", "ts", "event_time", "log_time"));
        ROLE_CANDIDATES.put("level", List.of("level", "severity", "log_level", "loglevel", "logLevel"));
        ROLE_CANDIDATES.put("source", List.of("source", "service", "service_name", "app", "app_name",
                "logger", "component"));
        ROLE_CANDIDATES.put("status", List.of("status", "status_code", "http_status", "response_code", "code"));
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> out = new LinkedHashSet<>(a);
        out.addAll(b);
        return out;
    }

    private final EsClient es;

    RuleEvaluator(EsClient es) {
        this.es = es;
    }

    // ------------------------------------------------------------------
    // 判定
    // ------------------------------------------------------------------
    List<Object> mustForRule(Map<String, Object> rule, long gte, long lte) {
        List<Object> must = new ArrayList<>();
        must.add(Map.of("range", Map.of("@timestamp", Map.of("gte", gte, "lte", lte))));
        // 日志类型 / 来源类型：四类采集上线后可按类型圈定，未设置则保持全类型（向后兼容）
        eachSet(rule, "match_log_class", v -> must.add(Map.of("term", Map.of("log_class", v))));
        eachSet(rule, "match_source_type", v -> must.add(Map.of("term", Map.of("source_type", v))));
        eachSet(rule, "match_level", v -> must.add(Map.of("term", Map.of("level", v))));
        eachSet(rule, "match_source", v -> must.add(Map.of("term", Map.of("source", v))));
        if (rule.get("match_status_gte") != null) {
            must.add(Map.of("range", Map.of("status", Map.of("gte", rule.get("match_status_gte")))));
        }
        eachSet(rule, "keyword", v -> must.add(Map.of("multi_match",
                Map.of("query", v, "fields", List.of("message", "raw")))));
        return must;
    }

    private static void eachSet(Map<String, Object> rule, String key, java.util.function.Consumer<Object> fn) {
        Object v = rule.get(key);
        if (v != null && !"".equals(v)) {
            fn.accept(v);
        }
    }

    /** 不触发返回 null；触发返回事件雏形（不含人工状态）。 */
    Map<String, Object> evaluate(Map<String, Object> rule, String idx, long now) {
        int windowMinutes = intOf(rule.get("window_minutes"), 5);
        int threshold = intOf(rule.get("threshold"), 1);
        long gte = now - windowMinutes * 60_000L;
        List<Object> must = mustForRule(rule, gte, now);
        Map<String, Object> query = Map.of("bool", Map.of("must", must));

        long cnt;
        try {
            cnt = es.count(idx, Map.of("query", query));
        } catch (RuntimeException ex) {
            log.error("告警分析失败：规则「{}」统计索引 {} 出错，原因 {}",
                    rule.get("name"), idx, ex.getMessage());
            throw new BizException(502, "opensearch count error: " + ex.getMessage());
        }
        if (cnt < threshold) {
            return null;
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", 0);
        body.put("query", query);
        body.put("aggs", Map.of(
                "first", Map.of("min", Map.of("field", "@timestamp")),
                "last", Map.of("max", Map.of("field", "@timestamp")),
                "sources", Map.of("terms", Map.of("field", "source", "size", 5)),
                "hosts", Map.of("terms", Map.of("field", "host", "size", 5))));
        Map<String, Object> sampleBody = new LinkedHashMap<>();
        sampleBody.put("size", 1);
        sampleBody.put("query", query);
        sampleBody.put("sort", List.of(Map.of("@timestamp", Map.of("order", "desc"))));
        sampleBody.put("_source", List.of("@timestamp", "log_class", "source_type", "level", "source", "host",
                "traceId", "message", "status", "raw", "log"));

        Map<String, Object> agg;
        Map<String, Object> sample;
        try {
            agg = es.search(idx, body);
            sample = es.search(idx, sampleBody);
        } catch (RuntimeException ex) {
            log.error("告警分析失败：规则「{}」取样例日志出错，原因 {}", rule.get("name"), ex.getMessage());
            throw new BizException(502, "opensearch search error: " + ex.getMessage());
        }

        Map<String, Object> aggs = mapOf(agg.get("aggregations"));
        Long firstMs = aggValue(aggs.get("first"));
        Long lastMs = aggValue(aggs.get("last"));
        Map<String, Object> src = firstHit(sample);

        // 事件"关联数据源"展示：按类型圈定的规则显示类型名，否则回落到数据源名/全部
        String scope = str(rule.get("match_source"));
        if (scope.isEmpty()) {
            scope = "全部数据源";
        }
        if (!str(rule.get("match_log_class")).isEmpty()) {
            String lc = str(rule.get("match_log_class"));
            scope = LOG_CLASS_LABELS.getOrDefault(lc, lc);
            if (!str(rule.get("match_source_type")).isEmpty()) {
                scope = scope + " · " + rule.get("match_source_type");
            }
        }

        Map<String, Object> alert = new LinkedHashMap<>();
        alert.put("ruleId", rule.get("id"));
        alert.put("name", rule.get("name"));
        alert.put("level", rule.get("level"));
        alert.put("source", scope);
        alert.put("windowMinutes", rule.get("window_minutes"));
        alert.put("threshold", rule.get("threshold"));
        // 判定条件原样回传：前端"查看关联日志"要据此组织等价 PPL，保证关联日志=触发集合
        alert.put("matchLogClass", rule.get("match_log_class"));
        alert.put("matchSourceType", rule.get("match_source_type"));
        alert.put("matchLevel", rule.get("match_level"));
        alert.put("matchStatusGte", rule.get("match_status_gte"));
        alert.put("keyword", rule.get("keyword"));
        alert.put("count", cnt);
        alert.put("firstSeen", firstMs == null ? null : AlarmTime.localOfEpoch(firstMs));
        alert.put("firstSeenTs", firstMs);
        alert.put("lastSeen", lastMs == null ? null : AlarmTime.localOfEpoch(lastMs));
        alert.put("lastSeenTs", lastMs);
        alert.put("durationSec", Math.max(0, (now - (firstMs == null ? now : firstMs)) / 1000));
        alert.put("matchedSources", keysOf(mapOf(aggs.get("sources")).get("buckets")));
        alert.put("matchedHosts", keysOf(mapOf(aggs.get("hosts")).get("buckets")));

        Map<String, Object> smp = new LinkedHashMap<>();
        smp.put("time", AlarmTime.toLocal(src.get("@timestamp")));
        smp.put("logClass", src.get("log_class"));
        smp.put("sourceType", src.get("source_type"));
        smp.put("level", src.get("level"));
        smp.put("source", src.get("source"));
        smp.put("host", src.get("host"));
        smp.put("traceId", src.get("traceId"));
        smp.put("status", src.get("status"));
        smp.put("message", src.get("message"));
        // 不同采集器正文字段不同：业务日志写 raw，syslog/文件采集写 log，兜底解析后 message
        Object raw = src.get("raw");
        if (raw == null || "".equals(raw)) {
            raw = src.get("log");
        }
        if (raw == null || "".equals(raw)) {
            raw = src.get("message");
        }
        smp.put("raw", raw == null ? "" : raw);
        alert.put("sample", smp);

        log.info("告警触发：按规则「{}」在 {} 分钟内命中 {} 条（阈值 {}），级别 {}，范围 {}",
                rule.get("name"), windowMinutes, cnt, threshold, rule.get("level"), scope);
        return alert;
    }

    private static Long aggValue(Object node) {
        Map<String, Object> m = mapOf(node);
        Object v = m.get("value");
        return v instanceof Number n ? n.longValue() : null;
    }

    private static Map<String, Object> firstHit(Map<String, Object> resp) {
        List<Object> hits = listOf(mapOf(resp.get("hits")).get("hits"));
        return hits.isEmpty() ? new LinkedHashMap<>() : mapOf(mapOf(hits.get(0)).get("_source"));
    }

    private static List<String> keysOf(Object buckets) {
        List<String> out = new ArrayList<>();
        for (Object b : listOf(buckets)) {
            out.add(String.valueOf(mapOf(b).get("key")));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 关联检索 PPL：规则条件 × 索引真实 mapping
    // ------------------------------------------------------------------
    Map<String, Object> buildRelatedPql(Map<String, Object> rule, Map<String, Object> ev, String tenant) {
        String idx = AlarmController.indexFor(tenant);
        Map<String, String> fields = indexFields(idx);
        List<String> applied = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> conds = new ArrayList<>();

        String timeF = pickRole(fields, "time", Set.of("date"));
        String levelF = pickRole(fields, "level", TEXT_TYPES);
        String sourceF = pickRole(fields, "source", TEXT_TYPES);
        String statusF = pickRole(fields, "status", NUMERIC_TYPES);
        // 关键字只匹配正文文本列，与后端 multi_match(message, raw) 语义一致
        List<String> textFs = new ArrayList<>();
        for (Map.Entry<String, String> e : fields.entrySet()) {
            if (CONTENT_TYPES.contains(e.getValue()) && !e.getKey().contains(".")) {
                textFs.add(e.getKey());
            }
        }
        if (textFs.isEmpty()) {
            for (Map.Entry<String, String> e : fields.entrySet()) {
                if (DIM_TYPES.contains(e.getValue()) && !e.getKey().contains(".")) {
                    textFs.add(e.getKey());
                }
            }
        }

        long windowMs = intOf(rule.get("window_minutes"), 5) * 60_000L;
        long now = System.currentTimeMillis();
        long toMs = now + 60_000L;
        Long firstTs = ev.get("firstSeenTs") instanceof Number n ? n.longValue() : null;
        long fromMs = Math.min(firstTs == null ? now - windowMs : firstTs, now - windowMs) - 60_000L;
        if (timeF != null) {
            conds.add(timeF + " >= timestamp('" + AlarmTime.isoLocal(fromMs) + "')");
            conds.add(timeF + " <= timestamp('" + AlarmTime.isoLocal(toMs) + "')");
            applied.add("时间窗口(" + timeF + ")");
        } else {
            skipped.add("时间窗口(索引无 date 字段)");
        }

        if (!str(rule.get("match_log_class")).isEmpty()) {
            add(conds, applied, skipped, "log_class='" + esc(rule.get("match_log_class")) + "'",
                    "日志类型(log_class)", fields.containsKey("log_class") ? "log_class" : null);
        }
        if (!str(rule.get("match_source_type")).isEmpty()) {
            add(conds, applied, skipped, "source_type='" + esc(rule.get("match_source_type")) + "'",
                    "来源类型(source_type)", fields.containsKey("source_type") ? "source_type" : null);
        }
        if (!str(rule.get("match_source")).isEmpty()) {
            add(conds, applied, skipped, sourceF + "='" + esc(rule.get("match_source")) + "'",
                    "来源(" + orDefault(sourceF, "source") + ")", sourceF);
        }
        if (!str(rule.get("match_level")).isEmpty()) {
            add(conds, applied, skipped, levelF + "='" + esc(rule.get("match_level")) + "'",
                    "级别(" + orDefault(levelF, "level") + ")", levelF);
        }
        if (rule.get("match_status_gte") != null) {
            add(conds, applied, skipped, statusF + " >= " + intOf(rule.get("match_status_gte"), 0),
                    "状态码≥" + rule.get("match_status_gte") + "(" + orDefault(statusF, "status") + ")", statusF);
        }
        if (!str(rule.get("keyword")).isEmpty()) {
            String kw = str(rule.get("keyword"));
            if (!textFs.isEmpty()) {
                List<String> likes = new ArrayList<>();
                for (String f : textFs) {
                    likes.add("like(" + f + ", '%" + esc(kw) + "%')");
                }
                conds.add(likes.size() == 1 ? likes.get(0) : "(" + String.join(" or ", likes) + ")");
                applied.add("关键字(" + String.join(",", textFs) + ")");
            } else {
                skipped.add("关键字(索引无文本字段)");
            }
        }

        // 输出列完全由真实 mapping 推导：date 优先 → 标量 → 文本，排除超长 raw，最多 10 列
        List<String> cols = new ArrayList<>();
        for (int pass = 0; pass < 3; pass++) {
            for (Map.Entry<String, String> e : fields.entrySet()) {
                String f = e.getKey();
                String t = e.getValue();
                if ("raw".equals(f) || f.contains(".") || cols.contains(f)) {
                    continue;
                }
                boolean hit = switch (pass) {
                    case 0 -> "date".equals(t);
                    case 1 -> SCALAR_TYPES.contains(t) && !"date".equals(t);
                    default -> TEXT_TYPES.contains(t);
                };
                if (hit) {
                    cols.add(f);
                }
            }
            if (cols.size() > 10) {
                break;
            }
        }
        cols = new ArrayList<>(cols.subList(0, Math.min(10, cols.size())));
        // 关键列钉在最前：10 个槽位容易被维度列吃满，而排查最需要 时间+级别+类型+来源+主机+正文
        List<String> pinned = new ArrayList<>();
        for (String f : List.of("@timestamp", "level", "log_class", "source_type", "source", "host", "app")) {
            if (fields.containsKey(f)) {
                pinned.add(f);
            }
        }
        if (!textFs.isEmpty()) {
            pinned.add(textFs.get(0));
        }
        List<String> ordered = new ArrayList<>(pinned);
        for (String f : cols) {
            if (!ordered.contains(f)) {
                ordered.add(f);
            }
        }
        cols = new ArrayList<>(ordered.subList(0, Math.min(10, ordered.size())));
        if (cols.isEmpty()) {
            List<String> all = new ArrayList<>();
            for (String f : fields.keySet()) {
                if (!f.contains(".")) {
                    all.add(f);
                }
            }
            cols = new ArrayList<>(all.subList(0, Math.min(10, all.size())));
        }

        StringBuilder stmt = new StringBuilder("source=").append(idx);
        if (!conds.isEmpty()) {
            stmt.append(" | where ").append(String.join(" and ", conds));
        }
        if (!cols.isEmpty()) {
            stmt.append(" | fields ").append(String.join(", ", cols));
        }
        stmt.append(" | head 100");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pql", stmt.toString());
        out.put("from", fromMs);
        out.put("to", toMs);
        out.put("index", idx);
        out.put("fields", fields);
        out.put("columns", cols);
        out.put("applied", applied);
        out.put("skipped", skipped);
        out.put("note", skipped.isEmpty() ? "已按规则条件与索引真实字段生成"
                : "部分条件因索引字段缺失/类型不匹配已跳过：" + String.join("；", skipped));
        return out;
    }

    private static void add(List<String> conds, List<String> applied, List<String> skipped,
                            String cond, String label, String field) {
        if (field != null && !field.isEmpty()) {
            conds.add(cond);
            applied.add(label);
        } else {
            skipped.add(label);
        }
    }

    /** 探测索引真实字段 → {字段名: 类型}；logs-* 通配时合并所有索引的字段。 */
    Map<String, String> indexFields(String idx) {
        Map<String, String> fields = new LinkedHashMap<>();
        JsonNode raw;
        try {
            raw = es.get("/" + idx + "/_mapping", null);
        } catch (RuntimeException ex) {
            log.warn("索引字段映射获取失败（{}）：{}", idx, ex.getMessage());
            return fields;
        }
        if (raw == null || !raw.isObject()) {
            return fields;
        }
        raw.fields().forEachRemaining(indexEntry -> {
            JsonNode props = indexEntry.getValue().path("mappings").path("properties");
            if (!props.isObject()) {
                return;
            }
            props.fields().forEachRemaining(prop -> {
                String name = prop.getKey();
                JsonNode meta = prop.getValue();
                String type = meta.path("type").asText("");
                if (!type.isEmpty()) {
                    fields.putIfAbsent(name, type);
                }
                JsonNode subs = meta.path("fields");
                if (subs.isObject()) {
                    subs.fields().forEachRemaining(sub -> {
                        String st = sub.getValue().path("type").asText("");
                        if (!st.isEmpty()) {
                            fields.putIfAbsent(name + "." + sub.getKey(), st);
                        }
                    });
                }
            });
        });
        return fields;
    }

    private static String pickRole(Map<String, String> fields, String role, Set<String> types) {
        for (String c : ROLE_CANDIDATES.getOrDefault(role, List.of())) {
            String t = fields.get(c);
            if (t != null && (types == null || types.contains(t))) {
                return c;
            }
        }
        // 候选名都没命中时按类型回退：不把字段名写死，兼容自定义命名的日志
        if ("time".equals(role)) {
            return fields.entrySet().stream()
                    .filter(e -> "date".equals(e.getValue()) && !e.getKey().contains("."))
                    .map(Map.Entry::getKey).findFirst().orElse(null);
        }
        if ("status".equals(role)) {
            List<String> nums = fields.entrySet().stream()
                    .filter(e -> NUMERIC_TYPES.contains(e.getValue()) && !e.getKey().contains("."))
                    .map(Map.Entry::getKey).toList();
            return nums.size() == 1 ? nums.get(0) : null;   // 多个数值字段无法判定时放弃该条件
        }
        return null;
    }

    private static String esc(Object v) {
        return String.valueOf(v).replace("\\", "\\\\").replace("'", "\\'");
    }

    private static String orDefault(String v, String fallback) {
        return v == null || v.isEmpty() ? fallback : v;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------
    static int intOf(Object v, int fallback) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null || "".equals(v) ? fallback : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> mapOf(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    static List<Object> listOf(Object v) {
        return v instanceof List<?> l ? (List<Object>) l : new ArrayList<>();
    }

    static Optional<Map.Entry<String, Object>> firstEntry(Map<String, Object> m) {
        return m.entrySet().stream().findFirst();
    }
}
