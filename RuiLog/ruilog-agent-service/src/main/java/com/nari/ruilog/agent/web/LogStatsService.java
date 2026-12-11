package com.nari.ruilog.agent.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nari.ruilog.agent.es.EsClient;

/**
 * 采集速率 / 采集覆盖不是 Agent 自报（当前心跳不带吞吐），而是对 ES 真实日志聚合反推，
 * 并在返回里明确标注口径。字段角色按索引真实 mapping 探测，可按 Agent 用 field_map 覆盖。
 */
@Component
public class LogStatsService {

    private static final Logger log = LoggerFactory.getLogger(LogStatsService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long RATE_CACHE_MS = 15_000;

    private static final Map<String, List<String>> ROLE_CANDIDATES = new LinkedHashMap<>();

    static {
        ROLE_CANDIDATES.put("time",
                List.of("@timestamp", "timestamp", "time", "ts", "event_time", "log_time"));
        ROLE_CANDIDATES.put("source",
                List.of("source", "service", "service_name", "app", "app_name", "logger", "component"));
        ROLE_CANDIDATES.put("host",
                List.of("host", "hostname", "host_name", "node", "instance"));
    }

    private final EsClient es;
    private volatile Map<String, String> fieldsCache;
    private final Map<String, Object[]> rateCache = new LinkedHashMap<>();

    public LogStatsService(EsClient es) {
        this.es = es;
    }

    public synchronized Map<String, String> indexFields() {
        if (fieldsCache != null && !fieldsCache.isEmpty()) {
            return fieldsCache;
        }
        Map<String, String> cache = new LinkedHashMap<>();
        try {
            JsonNode raw = es.get("/logs-*/_mapping", null);
            raw.fields().forEachRemaining(index -> {
                JsonNode props = index.getValue().path("mappings").path("properties");
                props.fields().forEachRemaining(f -> {
                    JsonNode meta = f.getValue();
                    String type = meta.path("type").asText("");
                    if (!type.isEmpty()) {
                        cache.putIfAbsent(f.getKey(), type);
                    }
                    JsonNode sub = meta.path("fields");
                    sub.fields().forEachRemaining(sf -> {
                        String st = sf.getValue().path("type").asText("");
                        if (!st.isEmpty()) {
                            cache.putIfAbsent(f.getKey() + "." + sf.getKey(), st);
                        }
                    });
                });
            });
        } catch (Exception ex) {
            log.warn("索引字段映射获取失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
        fieldsCache = cache;
        return cache;
    }

    public Map<String, String> rolesFor(Map<String, Object> fieldMap) {
        Map<String, String> fields = indexFields();
        Map<String, Object> ov = fieldMap == null ? Map.of() : fieldMap;
        Map<String, String> roles = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : ROLE_CANDIDATES.entrySet()) {
            String role = e.getKey();
            String manual = AgentView.str(ov.get(role));
            if (manual.isEmpty()) {
                manual = AgentView.str(ov.get(role + "_field"));
            }
            manual = manual.trim();
            if (!manual.isEmpty() && fields.containsKey(manual)) {
                roles.put(role, manual);
                continue;
            }
            String found = null;
            for (String c : e.getValue()) {
                if (fields.containsKey(c) && (!"time".equals(role) || "date".equals(fields.get(c)))) {
                    found = c;
                    break;
                }
            }
            if (found == null && "time".equals(role)) {
                for (Map.Entry<String, String> f : fields.entrySet()) {
                    if ("date".equals(f.getValue()) && !f.getKey().contains(".")) {
                        found = f.getKey();
                        break;
                    }
                }
            }
            roles.put(role, found);
        }
        return roles;
    }

    /** text 字段要聚合成 .keyword；mapping 里没有子字段就返回 null（不猜）。 */
    private String aggField(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        Map<String, String> fields = indexFields();
        String t = fields.get(name);
        if (t == null) {
            return null;
        }
        if (!Set.of("keyword", "date", "integer", "long", "ip", "boolean").contains(t)) {
            return fields.containsKey(name + ".keyword") ? name + ".keyword" : null;
        }
        return name;
    }

    public Map<String, Object> logStats(List<String> hostValues, List<String> sourceKeys,
                                        Map<String, Object> fieldMap) {
        Map<String, String> roles = rolesFor(fieldMap);
        String tf = roles.get("time");
        String hf = aggField(roles.get("host"));
        String sf = aggField(roles.get("source"));
        String cacheKey = String.valueOf(List.of(hostValues, sourceKeys, String.valueOf(tf),
                String.valueOf(hf), String.valueOf(sf)));
        synchronized (rateCache) {
            Object[] cached = rateCache.get(cacheKey);
            if (cached != null && System.currentTimeMillis() - (long) cached[0] < RATE_CACHE_MS) {
                @SuppressWarnings("unchecked")
                Map<String, Object> data = (Map<String, Object>) cached[1];
                return data;
            }
        }
        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("rate", 0.0);
        empty.put("last5min", 0);
        empty.put("last24h", 0);
        empty.put("hosts", new LinkedHashMap<>());
        empty.put("sources", new LinkedHashMap<>());
        empty.put("note", "无可用的时间字段，无法反推采集速率");
        if (tf == null || tf.isEmpty()) {
            return empty;
        }
        long now = System.currentTimeMillis();
        Map<String, Object> aggs = new LinkedHashMap<>();
        if (hf != null) {
            aggs.put("hosts", Map.of("terms", Map.of("field", hf, "size", 20)));
        }
        if (sf != null) {
            aggs.put("sources", Map.of("terms", Map.of("field", sf, "size", 20)));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", 0);
        body.put("query", filter(tf, hostValues, sourceKeys, hf, sf, now - 24 * 3600 * 1000L, now));
        body.put("aggs", aggs);
        Map<String, Object> data = new LinkedHashMap<>();
        try {
            Map<String, Object> r24 = es.search("logs-*", body);
            long n5 = es.count("logs-*",
                    Map.of("query", filter(tf, hostValues, sourceKeys, hf, sf,
                            now - 5 * 60 * 1000L, now)));
            data.put("rate", Math.round(n5 / 300.0 * 100) / 100.0);
            data.put("last5min", n5);
            data.put("last24h", totalHits(r24));
            data.put("hosts", buckets(mapOf(r24.get("aggregations")).get("hosts")));
            data.put("sources", buckets(mapOf(r24.get("aggregations")).get("sources")));
            data.put("timeField", tf);
            data.put("hostField", hf);
            data.put("sourceField", sf);
            data.put("scope", (hostValues != null && !hostValues.isEmpty())
                    || (sourceKeys != null && !sourceKeys.isEmpty())
                    ? "按 host/source 过滤" : "当前采集端覆盖全部日志");
            data.put("note", "平台侧按 Elasticsearch 近 5 分钟真实日志量 / 300s 反推，非 Agent 自报");
        } catch (Exception ex) {
            data.putAll(empty);
            data.put("note", "Elasticsearch 聚合失败：" + truncate(String.valueOf(ex.getMessage()), 160));
        }
        synchronized (rateCache) {
            rateCache.put(cacheKey, new Object[] {System.currentTimeMillis(), data});
        }
        return data;
    }

    public List<Map<String, Object>> sampleLogs(List<String> hostValues, List<String> sourceKeys,
                                                Map<String, Object> fieldMap, int size) {
        Map<String, String> roles = rolesFor(fieldMap);
        String tf = roles.get("time");
        if (tf == null || tf.isEmpty()) {
            return List.of();
        }
        String hf = aggField(roles.get("host"));
        String sf = aggField(roles.get("source"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", size);
        body.put("query", filter(tf, hostValues, sourceKeys, hf, sf,
                System.currentTimeMillis() - 24 * 3600 * 1000L, null));
        body.put("sort", List.of(Map.of(tf, Map.of("order", "desc"))));
        try {
            Map<String, Object> resp = es.search("logs-*", body);
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object h : listOf(mapOf(resp.get("hits")).get("hits"))) {
                Map<String, Object> hit = mapOf(h);
                Map<String, Object> src = mapOf(hit.get("_source"));
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("time", AgentView.toLocal(src.get(tf)));
                Object raw = src.get("raw");
                item.put("raw", raw == null || String.valueOf(raw).isEmpty()
                        ? writeJson(src) : raw);
                item.put("source", src);
                out.add(item);
            }
            return out;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static Map<String, Object> filter(String tf, List<String> hostValues, List<String> sourceKeys,
                                              String hf, String sf, long gte, Long lte) {
        Map<String, Object> range = new LinkedHashMap<>();
        range.put("gte", gte);
        if (lte != null) {
            range.put("lte", lte);
        }
        List<Object> must = new ArrayList<>();
        must.add(Map.of("range", Map.of(tf, range)));
        if (hostValues != null && !hostValues.isEmpty() && hf != null) {
            must.add(Map.of("terms", Map.of(hf, hostValues)));
        }
        if (sourceKeys != null && !sourceKeys.isEmpty() && sf != null) {
            must.add(Map.of("terms", Map.of(sf, sourceKeys)));
        }
        return Map.of("bool", Map.of("must", must));
    }

    private static long totalHits(Map<String, Object> resp) {
        Object total = mapOf(resp.get("hits")).get("total");
        if (total instanceof Map<?, ?> m) {
            Object v = m.get("value");
            return v instanceof Number n ? n.longValue() : 0;
        }
        return total instanceof Number n ? n.longValue() : 0;
    }

    private static Map<String, Object> buckets(Object agg) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Object b : listOf(mapOf(agg).get("buckets"))) {
            Map<String, Object> bucket = mapOf(b);
            out.put(AgentView.str(bucket.get("key")), bucket.get("doc_count"));
        }
        return out;
    }

    private static String truncate(String text, int max) {
        String t = text == null ? "" : text;
        return t.length() > max ? t.substring(0, max) : t;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> listOf(Object v) {
        return v instanceof List<?> l ? (List<Object>) l : new ArrayList<>();
    }

    private static String writeJson(Object v) {
        try {
            return MAPPER.writeValueAsString(v);
        } catch (Exception ex) {
            return String.valueOf(v);
        }
    }

    /** Agent 的负责范围变了，15s 速率缓存必须立刻作废，否则页面还显示旧口径。 */
    public void clearRateCache() {
        synchronized (rateCache) {
            rateCache.clear();
        }
    }

    Set<String> knownFields() {
        return new LinkedHashSet<>(indexFields().keySet());
    }
}
