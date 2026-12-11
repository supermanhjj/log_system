package com.nari.ruilog.ingest.storage;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.schema.LogSchema;
import com.nari.ruilog.ingest.util.Json;
import com.nari.ruilog.ingest.util.Times;

/**
 * ClickHouse 明细写入（Python ch_writer.py 移植）：ES 存明细做检索、CH 存明细做聚合。
 *
 * <p>不用原生 9000 端口驱动，走 HTTP 8123 + JSONEachRow，与读路径同一套协议——
 * 云上安全组只放一个端口就够。event_id 与 ES/Kafka 同口径，ReplacingMergeTree 天然去重。
 */
@Component
public class ChWriter {

    private static final String HOST = Env.get("CLICKHOUSE_HOST", "");
    private static final String PORT = Env.get("CLICKHOUSE_PORT", "8123");
    private static final String DATABASE = Env.get("CLICKHOUSE_DB", "ruilog");
    private static final String USER = Env.get("CLICKHOUSE_USER", "ruilog");
    private static final String PASSWORD = Env.get("CLICKHOUSE_PASSWORD", "");
    private static final String TABLE = "logs";
    private static final DateTimeFormatter CH_TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();

    public boolean enabled() {
        return !HOST.isEmpty() && "ch".equals(Env.get("AGG_ENGINE", "os").toLowerCase(Locale.ROOT));
    }

    private String baseUrl() {
        String url = Env.get("CLICKHOUSE_HTTP_URL", "");
        return url.isEmpty() ? "http://" + HOST + ":" + PORT : url.replaceAll("/+$", "");
    }

    private static String ts(Object value) {
        if (value instanceof Number n) {
            return CH_TS.format(Instant.ofEpochMilli(n.longValue()));
        }
        Object iso = Times.toIsoUtc(value);
        if (iso != null) {
            try {
                return CH_TS.format(Instant.parse(String.valueOf(iso)));
            } catch (RuntimeException ignored) {
                // 落到当前时间
            }
        }
        return CH_TS.format(Instant.now());
    }

    private static Map<String, Object> row(Map<String, Object> d, String tenant) {
        Object attrs = d.get("attrs");
        String attrsText = attrs == null ? "{}" : (attrs instanceof String s ? s : Json.write(attrs));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("event_id", LogSchema.str(d.get("event_id")).isEmpty()
                ? eventId(d, tenant) : LogSchema.str(d.get("event_id")));
        row.put("tenant_id", tenant);
        row.put("ts", ts(d.get("@timestamp")));
        row.put("level", LogSchema.str(d.get("level")));
        row.put("source", LogSchema.str(d.get("source")));
        row.put("host", LogSchema.str(d.get("host")));
        row.put("log_class", LogSchema.str(d.get("log_class")));
        row.put("source_type", LogSchema.str(d.get("source_type")));
        row.put("app", LogSchema.str(d.get("app")));
        row.put("instance", LogSchema.str(d.get("instance")));
        row.put("facility", LogSchema.str(d.get("facility")));
        row.put("severity", LogSchema.toInt(d.get("severity"), 0));
        row.put("trace_id", LogSchema.firstNonEmpty(d.get("trace_id"), d.get("traceId")));
        row.put("status", LogSchema.toInt(d.get("status"), 0));
        row.put("message", LogSchema.str(d.get("message")));
        row.put("attrs", attrsText);
        row.put("ver", 1);
        return row;
    }

    private static String eventId(Map<String, Object> d, String tenant) {
        String raw = String.join("|",
                tenant,
                LogSchema.str(d.get("@timestamp")),
                LogSchema.firstNonEmpty(d.get("trace_id"), d.get("traceId")),
                LogSchema.str(d.get("source")),
                LogSchema.str(d.get("host")),
                LogSchema.str(d.get("message")),
                LogSchema.str(d.get("seq")));
        return com.nari.ruilog.ingest.mq.MqRouter.sha1(raw).substring(0, 20);
    }

    public int publish(List<Map<String, Object>> docs, String tenant) {
        if (!enabled() || docs == null || docs.isEmpty()) {
            return 0;
        }
        StringBuilder payload = new StringBuilder();
        for (Map<String, Object> d : docs) {
            payload.append(Json.write(row(d, tenant))).append('\n');
        }
        String query = "INSERT INTO " + DATABASE + "." + TABLE + " FORMAT JSONEachRow";
        String url = baseUrl() + "/?query=" + java.net.URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&date_time_input_format=best_effort";
        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8));
        if (!USER.isEmpty()) {
            String auth = Base64.getEncoder().encodeToString(
                    (USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
            builder.header("Authorization", "Basic " + auth);
        }
        try {
            HttpResponse<String> resp = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 300) {
                throw new IllegalStateException("ClickHouse 写入失败 HTTP " + resp.statusCode()
                        + "：" + LogSchema.truncate(resp.body(), 200));
            }
            return docs.size();
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("ClickHouse 写入失败：" + ex.getMessage(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ClickHouse 写入被中断", ex);
        }
    }

    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (HOST.isEmpty()) {
            out.put("enabled", false);
            out.put("reason", "未配置 CLICKHOUSE_HOST");
            return out;
        }
        out.put("enabled", enabled());
        out.put("url", baseUrl());
        try {
            String url = baseUrl() + "/?query=" + java.net.URLEncoder.encode("SELECT version()",
                    StandardCharsets.UTF_8);
            HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(url))
                    .timeout(Duration.ofSeconds(3)).GET();
            if (!USER.isEmpty()) {
                String auth = Base64.getEncoder().encodeToString(
                        (USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
                builder.header("Authorization", "Basic " + auth);
            }
            HttpResponse<String> resp = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 300) {
                out.put("error", "HTTP " + resp.statusCode());
            } else {
                out.put("version", resp.body().trim());
            }
        } catch (Exception ex) {
            out.put("error", ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
        return out;
    }
}
