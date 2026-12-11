package com.nari.ruilog.dashboard.ch;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * ClickHouse 聚合引擎客户端（Python ch_client.py 移植）。
 *
 * <p>双引擎分工：ES 负责明细全文检索；CH 负责高基数聚合（总览/趋势/级别分布）。
 * {@code AGG_ENGINE=ch} 时切到 CH，任何失败由调用方回退 ES——聚合引擎坏了不能连带首页 500。
 *
 * <p>走 HTTP 8123：不依赖 native 端口，云上托管 CH 也支持；SQL 一律带 tenant_id 行级隔离，
 * 明细查 {@code FINAL} 以对齐 ReplacingMergeTree 去重语义。
 */
@Component
public class ChClient {

    private static final Logger log = LoggerFactory.getLogger(ChClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    /** terms 字段白名单：字段名直接拼 SQL，不放行未知字段，也绝不"猜一个默认字段"。 */
    private static final Set<String> TERMS_FIELDS = Set.of(
            "level", "source", "host", "status", "tenant_id",
            "log_class", "source_type", "app", "instance", "facility", "severity");

    private final boolean useCh;
    private final String url;
    private final String db;
    private final String user;
    private final String pass;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    public ChClient() {
        String engine = env("AGG_ENGINE", "os").toLowerCase();
        this.useCh = "ch".equals(engine);
        this.url = env("CLICKHOUSE_HTTP_URL",
                "http://" + env("CLICKHOUSE_HOST", "clickhouse") + ":" + env("CLICKHOUSE_PORT", "8123"));
        this.db = env("CLICKHOUSE_DB", "ruilog");
        this.user = env("CLICKHOUSE_USER", "ruilog");
        this.pass = env("CLICKHOUSE_PASSWORD", "ruilogpass");
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.trim().isEmpty() ? fallback : v.trim();
    }

    public String engine() {
        return useCh ? "ch" : "os";
    }

    public boolean useCh() {
        return useCh;
    }

    private static String tenantCond(String tenant) {
        if (tenant == null || tenant.isEmpty() || "all".equals(tenant) || "*".equals(tenant)) {
            return "1=1";
        }
        return "tenant_id = '" + tenant.replace("'", "''") + "'";
    }

    private static String tsCond(long gteMs, long lteMs) {
        return "ts >= toDateTime64('" + TS_FMT.format(Instant.ofEpochMilli(gteMs)) + "', 3, 'UTC')"
                + " AND ts <= toDateTime64('" + TS_FMT.format(Instant.ofEpochMilli(lteMs)) + "', 3, 'UTC')";
    }

    private List<Map<String, Object>> query(String sql) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("X-ClickHouse-User", user)
                    .header("X-ClickHouse-Key", pass)
                    .POST(HttpRequest.BodyPublishers.ofString(sql + " FORMAT JSONEachRow"))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new IllegalStateException("CH HTTP " + resp.statusCode() + ": "
                        + truncate(resp.body(), 300));
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (String line : resp.body().split("\n")) {
                if (!line.trim().isEmpty()) {
                    rows.add(MAPPER.readValue(line,
                            new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {
                            }));
                }
            }
            return rows;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("clickhouse query interrupted", ex);
        } catch (Exception ex) {
            throw new IllegalStateException("clickhouse query error: " + ex.getMessage(), ex);
        }
    }

    private static String truncate(String s, int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max));
    }

    public long countDocs(String tenant, long gteMs, long lteMs, String extra) {
        String where = tenantCond(tenant) + " AND " + tsCond(gteMs, lteMs);
        if (extra != null && !extra.isBlank()) {
            where += " AND (" + extra + ")";
        }
        List<Map<String, Object>> rows = query("SELECT count() AS c FROM " + db + ".logs FINAL WHERE " + where);
        return rows.isEmpty() ? 0 : toLong(rows.get(0).get("c"));
    }

    public Map<String, Long> termsOn(String tenant, String field, long gteMs, long lteMs, int size) {
        if (!TERMS_FIELDS.contains(field)) {
            // 抛错让调用方回退 ES（那边能对任意 keyword 聚合），而不是返回错数据
            throw new IllegalArgumentException("unsupported terms field for clickhouse: " + field);
        }
        String where = tenantCond(tenant) + " AND " + tsCond(gteMs, lteMs);
        List<Map<String, Object>> rows = query("SELECT " + field + " AS k, count() AS c FROM " + db
                + ".logs FINAL WHERE " + where + " GROUP BY " + field + " ORDER BY c DESC LIMIT " + size);
        Map<String, Long> out = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            out.put(String.valueOf(r.get("k")), toLong(r.get("c")));
        }
        return out;
    }

    public List<Map<String, Object>> histogram(String tenant, long gteMs, long lteMs,
                                               int intervalSec, String extra) {
        String where = tenantCond(tenant) + " AND " + tsCond(gteMs, lteMs);
        if (extra != null && !extra.isBlank()) {
            where += " AND (" + extra + ")";
        }
        int step = Math.max(1, intervalSec);
        List<Map<String, Object>> rows = query("SELECT toUnixTimestamp(toStartOfInterval(ts, INTERVAL "
                + step + " SECOND)) * 1000 AS t, count() AS c FROM " + db + ".logs FINAL WHERE " + where
                + " GROUP BY t ORDER BY t ASC");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("ts", toLong(r.get("t")));
            item.put("count", toLong(r.get("c")));
            out.add(item);
        }
        return out;
    }

    private static long toLong(Object v) {
        return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
    }

    /** 健康检查：AGG_ENGINE=os 时不为健康检查探测 CH，避免未部署 CH 的环境多一次超时。 */
    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("engine", engine());
        out.put("configured", useCh);
        if (!useCh) {
            out.put("chReachable", null);
            return out;
        }
        try {
            List<Map<String, Object>> rows = query("SELECT version() AS v");
            out.put("chReachable", true);
            out.put("version", rows.isEmpty() ? null : rows.get(0).get("v"));
        } catch (RuntimeException ex) {
            log.warn("ClickHouse 健康检查失败：{}", ex.getMessage());
            out.put("chReachable", false);
            out.put("error", ex.getMessage());
        }
        return out;
    }
}
