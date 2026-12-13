package com.nari.ruilog.ingest.es;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.util.Json;

/**
 * ES 7 / ES 8 最小客户端（纯 HTTP）：连接参数由 SEARCH_* 环境变量解析。
 *
 * <p>只做平台真实用到的能力：mapping 探测、terms 聚合、bulk、索引与别名元数据。
 * 不引 ES SDK——交付包里少一层依赖，行为也与 Python 版 es_gateway.py 对齐。
 */
@Component
public class EsClient {

    private static final Logger log = LoggerFactory.getLogger(EsClient.class);

    public static final String DETAIL_RETENTION_POLICY = "ruilog-detail-retention";

    private final String baseUrl;
    private final String authHeader;
    private final HttpClient http;
    private final Duration timeout;

    public EsClient() {
        this.baseUrl = resolveUrl();
        this.authHeader = resolveAuth();
        this.timeout = Duration.ofSeconds((long) Env.getDouble("SEARCH_TIMEOUT", 30));
        this.http = buildClient();
    }

    private static String resolveUrl() {
        String url = Env.first("SEARCH_URL", "OPENSEARCH_URL");
        return url.isEmpty() ? "http://elasticsearch:9200" : url.replaceAll("/+$", "");
    }

    private static String resolveAuth() {
        String apiKey = Env.first("SEARCH_API_KEY", "OPENSEARCH_API_KEY");
        if (!apiKey.isEmpty()) {
            return "ApiKey " + apiKey;
        }
        String user = Env.first("SEARCH_USER", "OPENSEARCH_USER");
        String password = Env.first("SEARCH_PASSWORD", "OPENSEARCH_PASSWORD");
        if (!user.isEmpty()) {
            String raw = user + ":" + password;
            return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }
        return "";
    }

    private HttpClient buildClient() {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(5, timeout.toSeconds())));
        boolean insecure = Env.flag("SEARCH_INSECURE", false);
        if (insecure) {
            try {
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, new TrustManager[] {new X509TrustManager() {
                    @Override
                    public void checkClientTrusted(X509Certificate[] chain, String authType) {
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] chain, String authType) {
                    }

                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }
                }}, new SecureRandom());
                builder.sslContext(ctx);
            } catch (Exception ex) {
                log.warn("SEARCH_INSECURE 生效失败，将按默认证书校验：{}", ex.getMessage());
            }
        }
        return builder.build();
    }

    public record Response(int status, Map<String, Object> body) {
    }

    public static class EsException extends RuntimeException {
        private final int status;

        public EsException(String message, int status) {
            super(message);
            this.status = status;
        }

        public int getStatus() {
            return status;
        }
    }

    public String baseUrl() {
        return baseUrl;
    }

    public Response request(String method, String path, Object body, String rawBody,
                            Map<String, String> params, int... ignoreStatuses) {
        return request(method, path, body, rawBody, params, "application/x-ndjson", ignoreStatuses);
    }

    /** 普通 JSON API（索引模板、ILM 等）必须用 application/json；bulk 才用 x-ndjson。 */
    public Response requestJson(String method, String path, Object body, Map<String, String> params) {
        return request(method, path, body, null, params, "application/json");
    }

    private Response request(String method, String path, Object body, String rawBody,
                             Map<String, String> params, String contentType, int... ignoreStatuses) {
        StringBuilder url = new StringBuilder(baseUrl).append(path);
        if (params != null && !params.isEmpty()) {
            StringBuilder qs = new StringBuilder();
            for (Map.Entry<String, String> e : params.entrySet()) {
                if (e.getValue() == null) {
                    continue;
                }
                qs.append(qs.isEmpty() ? '?' : '&')
                        .append(java.net.URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(java.net.URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            url.append(qs);
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url.toString().replace(" ", "%20")))
                .timeout(timeout);
        if (!authHeader.isEmpty()) {
            builder.header("Authorization", authHeader);
        }
        String payload = rawBody;
        if (payload == null && body != null) {
            payload = Json.write(body);
        }
        if (payload == null || "GET".equals(method) || "HEAD".equals(method)) {
            if (payload != null && !"GET".equals(method)) {
                builder.header("Content-Type", contentType);
                builder.method(method, HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }
        } else {
            builder.header("Content-Type", contentType);
            builder.method(method, HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        }

        HttpResponse<String> resp;
        try {
            resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new EsException("Elasticsearch 连接失败：" + ex.getClass().getSimpleName()
                    + ": " + ex.getMessage(), 0);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new EsException("Elasticsearch 请求被中断", 0);
        }
        int status = resp.statusCode();
        Map<String, Object> parsed = new LinkedHashMap<>();
        String text = resp.body();
        if (text != null && !text.isBlank()) {
            Object any = Json.readAny(text);
            if (any instanceof Map<?, ?>) {
                parsed = Json.mapOf(any);
            } else if (any != null) {
                parsed.put("_body", any);
            }
        }
        for (int ignore : ignoreStatuses) {
            if (status == ignore) {
                return new Response(status, new LinkedHashMap<>());
            }
        }
        if (status >= 300) {
            String reason = parsed.containsKey("error") ? Json.write(parsed.get("error")) : text;
            throw new EsException("Elasticsearch " + method + " " + path + " 返回 " + status + "：" + reason, status);
        }
        return new Response(status, parsed);
    }

    public Map<String, Object> info() {
        return request("GET", "/", null, null, null).body();
    }

    public boolean ping() {
        try {
            request("GET", "/", null, null, null);
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    public Map<String, Object> search(String index, Map<String, Object> body) {
        return request("POST", "/" + index + "/_search", body, null, null).body();
    }

    public Map<String, Object> getMapping(String index) {
        return request("GET", "/" + index + "/_mapping", null, null, null).body();
    }

    public Map<String, Object> getAlias(String alias, boolean ignore404) {
        return request("GET", "/_alias/" + alias, null, null, null, ignore404 ? new int[] {404} : new int[0]).body();
    }

    public boolean existsIndex(String index) {
        try {
            return request("HEAD", "/" + index, null, null, null, 404).status() == 200;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * 判断目标名是不是 data stream。
     *
     * <p>ES 7.16+ 自带一条 x-pack 管理的 {@code logs} 索引模板（pattern {@code logs-*-*}，
     * 带 data_stream），PUT 同名索引会被建成 data stream；data stream 不接受写别名，
     * 也不接受 index 动作，只接受 create。ES 8.5 与 7.10 不会这样处理。
     */
    public boolean existsDataStream(String name) {
        try {
            // data stream API 不支持 HEAD（返回 405），只能用 GET 并容忍 404。
            return request("GET", "/_data_stream/" + name, null, null, null, 404).status() == 200;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    public boolean existsAlias(String alias) {
        try {
            return request("HEAD", "/_alias/" + alias, null, null, null, 404).status() == 200;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    public Map<String, Object> createIndex(String index, Map<String, Object> body) {
        return request("PUT", "/" + index, body, null, null).body();
    }

    public Map<String, Object> deleteIndex(String index, boolean ignoreUnavailable) {
        Map<String, String> params = new LinkedHashMap<>();
        if (ignoreUnavailable) {
            params.put("ignore_unavailable", "true");
        }
        return request("DELETE", "/" + index, null, null, params, 404).body();
    }

    public Map<String, Object> updateAliases(Map<String, Object> body) {
        return request("POST", "/_aliases", body, null, null).body();
    }

    public record BulkResult(int ok, List<Map<String, Object>> errors) {
    }

    /** 只走 POST /_bulk，不传 type（ES8 会拒绝）。语义与 Python es_gateway.bulk 一致。 */
    public BulkResult bulk(List<Map<String, Object>> actions) {
        return bulk(actions, true);
    }

    public BulkResult bulk(List<Map<String, Object>> actions, boolean raiseOnError) {
        if (actions == null || actions.isEmpty()) {
            return new BulkResult(0, List.of());
        }
        StringBuilder lines = new StringBuilder();
        for (Map<String, Object> a : actions) {
            String op = a.get("_op_type") == null ? "" : String.valueOf(a.get("_op_type")).toLowerCase();
            Map<String, Object> meta = new LinkedHashMap<>();
            for (String k : List.of("_index", "_id", "routing")) {
                if (a.containsKey(k) && a.get(k) != null) {
                    meta.put(k, a.get(k));
                }
            }
            if ("delete".equals(op)) {
                lines.append(Json.write(Map.of("delete", meta))).append('\n');
            } else if ("update".equals(op)) {
                lines.append(Json.write(Map.of("update", meta))).append('\n');
                Map<String, Object> payload = new LinkedHashMap<>();
                for (String k : List.of("doc", "upsert", "script", "doc_as_upsert")) {
                    if (a.containsKey(k)) {
                        payload.put(k, a.get(k));
                    }
                }
                lines.append(Json.write(payload)).append('\n');
            } else {
                // 没有 _id 的写入用 create：语义与 index 等价（自动生成 _id），
                // 且能写进 ES 7.16+ 内置 logs 模板自动建成的 data stream（data stream 只接受 create）。
                String key = "create".equals(op) || (!"index".equals(op) && !meta.containsKey("_id"))
                        ? "create" : "index";
                lines.append(Json.write(Map.of(key, meta))).append('\n');
                lines.append(Json.write(a.getOrDefault("_source", Map.of()))).append('\n');
            }
        }
        Response resp = request("POST", "/_bulk", null, lines.toString(), null);
        List<Object> items = Json.listOf(resp.body().get("items"));
        List<Map<String, Object>> errors = new ArrayList<>();
        for (Object it : items) {
            Map<String, Object> item = Json.mapOf(it);
            for (Map.Entry<String, Object> e : item.entrySet()) {
                Map<String, Object> res = Json.mapOf(e.getValue());
                int status = toInt(res.get("status"), 200);
                if (status >= 300) {
                    Object err = res.get("error");
                    Object reason = err instanceof Map<?, ?> em ? em.get("reason") : err;
                    Map<String, Object> one = new LinkedHashMap<>();
                    one.put("index", res.get("_index"));
                    one.put("id", res.get("_id"));
                    one.put("status", res.get("status"));
                    one.put("error", reason);
                    errors.add(one);
                }
            }
        }
        if (!errors.isEmpty() && raiseOnError) {
            throw new EsException("bulk 部分失败 " + errors.size() + "/" + items.size() + "：" + errors.get(0),
                    toInt(errors.get(0).get("status"), 500));
        }
        return new BulkResult(items.size() - errors.size(), errors);
    }

    private static int toInt(Object value, int fallback) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return (int) Double.parseDouble(String.valueOf(value));
        } catch (RuntimeException ex) {
            return fallback;
        }
    }
}
