package com.nari.ruilog.search.es;

import com.nari.ruilog.common.config.Config;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nari.ruilog.common.web.BizException;

import com.fasterxml.jackson.core.type.TypeReference;

/**
 * ES 7/8 统一访问层（纯 HTTP，与 Python 版 es_gateway 口径一致）。
 *
 * 配置：SEARCH_URL 优先，其次 SEARCH_SCHEME/SEARCH_HOST/SEARCH_PORT，再回退 OPENSEARCH_*；
 * 认证支持 SEARCH_USER/SEARCH_PASSWORD 与 SEARCH_API_KEY；
 * SEARCH_INSECURE=1 时跳过证书校验（内网自签场景，仅调试用）。
 */
@Component
public class EsClient {

    private static final Logger log = LoggerFactory.getLogger(EsClient.class);
    public static final String DETAIL_RETENTION_POLICY = "ruilog-detail-retention";

    private final String baseUrl;
    private final String authorization;
    private final Duration timeout;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();
    private volatile String cachedVersion;

    public EsClient() {
        this.baseUrl = resolveUrl();
        this.authorization = resolveAuthorization();
        long seconds = 30;
        String t = env("SEARCH_TIMEOUT");
        if (!t.isEmpty()) {
            try {
                seconds = Long.parseLong(t);
            } catch (NumberFormatException ignored) {
                // 配置非法时按默认 30s
            }
        }
        this.timeout = Duration.ofSeconds(Math.max(seconds, 1));
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(5, seconds)))
                .sslContext(insecure() ? trustAll() : defaultSsl())
                .build();
        log.info("ES 入口 {}（认证：{}）", baseUrl, authorization == null ? "无" : "已配置");
    }

    // ------------------------------------------------------------------ 配置

    private static String env(String name) {
        return Config.get(name);
    }

    private static String firstEnv(String... names) {
        for (String n : names) {
            String v = env(n);
            if (!v.isEmpty()) {
                return v;
            }
        }
        return "";
    }

    private static String resolveUrl() {
        String url = firstEnv("SEARCH_URL", "OPENSEARCH_URL");
        if (!url.isEmpty()) {
            return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        }
        String scheme = firstEnv("SEARCH_SCHEME", "OPENSEARCH_SCHEME");
        if (scheme.isEmpty()) {
            scheme = "http";
        }
        String host = firstEnv("SEARCH_HOST", "OPENSEARCH_HOST");
        if (host.isEmpty()) {
            host = "elasticsearch";
        }
        String port = firstEnv("SEARCH_PORT", "OPENSEARCH_PORT");
        if (port.isEmpty()) {
            port = "9200";
        }
        return scheme + "://" + host + ":" + port;
    }

    private static String resolveAuthorization() {
        String apiKey = firstEnv("SEARCH_API_KEY");
        if (!apiKey.isEmpty()) {
            String token = apiKey;
            if (apiKey.contains(":") && !apiKey.startsWith("==")) {
                token = Base64.getEncoder().encodeToString(apiKey.getBytes(StandardCharsets.UTF_8));
            }
            return "ApiKey " + token;
        }
        String user = firstEnv("SEARCH_USER", "OPENSEARCH_USER");
        String pwd = firstEnv("SEARCH_PASSWORD", "OPENSEARCH_PASSWORD");
        if (!user.isEmpty() && !pwd.isEmpty()) {
            String raw = user + ":" + pwd;
            return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }
        return null;
    }

    private static boolean insecure() {
        String v = firstEnv("SEARCH_INSECURE").toLowerCase();
        return v.equals("1") || v.equals("true") || v.equals("yes") || v.equals("on");
    }

    private static SSLContext defaultSsl() {
        try {
            return SSLContext.getDefault();
        } catch (Exception ex) {
            return null;
        }
    }

    private static SSLContext trustAll() {
        try {
            TrustManager[] managers = new TrustManager[]{new X509TrustManager() {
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
            }};
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, managers, new SecureRandom());
            return ctx;
        } catch (Exception ex) {
            return defaultSsl();
        }
    }

    public String baseUrl() {
        return baseUrl;
    }

    public String authHeader() {
        return authorization;
    }

    // ------------------------------------------------------------------ 基础请求

    public JsonNode request(String method, String path, Object body, Map<String, String> params) {
        StringBuilder url = new StringBuilder(baseUrl).append(path.startsWith("/") ? path : "/" + path);
        if (params != null && !params.isEmpty()) {
            StringJoiner joiner = new StringJoiner("&", "?", "");
            params.forEach((k, v) -> joiner.add(URLEncoder.encode(k, StandardCharsets.UTF_8) + "="
                    + URLEncoder.encode(v, StandardCharsets.UTF_8)));
            url.append(joiner);
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url.toString()))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json");
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        String payload = null;
        if (body != null) {
            try {
                payload = body instanceof String s ? s : mapper.writeValueAsString(body);
            } catch (Exception ex) {
                throw new IllegalStateException("ES 请求体序列化失败", ex);
            }
        }
        builder.method(method, payload == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));

        try {
            HttpResponse<String> resp = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 400) {
                throw new SearchError(method + " " + path + " -> HTTP " + resp.statusCode()
                        + ": " + truncate(resp.body(), 400), resp.statusCode());
            }
            String text = resp.body();
            if (text == null || text.isBlank()) {
                return mapper.createObjectNode();
            }
            return mapper.readTree(text);
        } catch (SearchError ex) {
            throw ex;
        } catch (Exception ex) {
            throw new SearchError(method + " " + path + " 请求失败: "
                    + ex.getClass().getSimpleName() + " " + truncate(String.valueOf(ex.getMessage()), 160));
        }
    }

    public JsonNode get(String path, Map<String, String> params) {
        return request("GET", path, null, params);
    }

    public JsonNode post(String path, Object body, Map<String, String> params) {
        return request("POST", path, body, params);
    }

    public JsonNode put(String path, Object body) {
        return request("PUT", path, body, null);
    }

    public JsonNode delete(String path) {
        return request("DELETE", path, null, null);
    }

    /** HEAD 存在性判断，404 视为不存在。 */
    public boolean exists(String path) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(timeout).method("HEAD", HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        try {
            HttpResponse<Void> resp = http.send(builder.build(), HttpResponse.BodyHandlers.discarding());
            return resp.statusCode() == 200;
        } catch (Exception ex) {
            throw new SearchError("HEAD " + path + " 请求失败: " + truncate(String.valueOf(ex.getMessage()), 160));
        }
    }

    public boolean ping() {
        try {
            get("/", null);
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    /** 统一把驱动异常转成 503，前端能显示「Elasticsearch 不可用」。 */
    public static BizException unavailable(Exception ex) {
        String detail = truncate(String.valueOf(ex.getMessage()), 160);
        return new BizException(503, "Elasticsearch 不可用：" + ex.getClass().getSimpleName() + " " + detail);
    }

    public static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }


    /** 检索统一出口：Map 进 Map 出，调用方不必处理 JsonNode。 */
    public Map<String, Object> search(String index, Map<String, Object> body) {
        JsonNode node = post("/" + index + "/_search", body, null);
        return mapper.convertValue(node, new TypeReference<Map<String, Object>>() {
        });
    }

    /** ES 版本号（如 7.10.2 / 8.5.3），拿不到返回空串；结果缓存，避免每次游标翻页都探测。 */
    public String version() {
        String cached = cachedVersion;
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }
        try {
            JsonNode node = get("/", null);
            String version = node.path("version").path("number").asText("");
            if (!version.isEmpty()) {
                cachedVersion = version;
            }
            return version;
        } catch (Exception ex) {
            log.debug("探测 ES 版本失败：{}", ex.getMessage());
            return "";
        }
    }

    /**
     * 打开 Point-in-Time（ES ≥ 7.10）。PIT 搜索必须走 /_search 而不能带索引路径，
     * 返回的 pit_id 每次响应都可能变化，调用方需要持续使用最新值。
     *
     * <p>兼容性：ES 7.10+/8.x 正常返回 {"id":"..."}；同时兼容个别版本或代理返回裸文本 id 的情况。
     */
    public String openPit(String index, String keepAlive) {
        String alive = keepAlive == null || keepAlive.isBlank() ? "2m" : keepAlive;
        String path = "/" + index + "/_pit";
        String query = "?keep_alive=" + URLEncoder.encode(alive, StandardCharsets.UTF_8);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path + query))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        String text;
        try {
            HttpResponse<String> resp = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 400) {
                throw new SearchError("POST " + path + " -> HTTP " + resp.statusCode()
                        + ": " + truncate(resp.body(), 400), resp.statusCode());
            }
            text = resp.body() == null ? "" : resp.body().trim();
        } catch (SearchError ex) {
            throw ex;
        } catch (Exception ex) {
            throw new SearchError("POST " + path + " 请求失败: "
                    + ex.getClass().getSimpleName() + " " + truncate(String.valueOf(ex.getMessage()), 160));
        }
        String id = "";
        if (text.startsWith("{")) {
            try {
                id = mapper.readTree(text).path("id").asText("");
            } catch (Exception ex) {
                throw new SearchError("解析 PIT 响应失败: " + truncate(ex.getMessage(), 160));
            }
        } else if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
            id = text.substring(1, text.length() - 1);
        } else {
            id = text;
        }
        if (id.isEmpty()) {
            throw new SearchError("ES 打开 PIT 未返回 id");
        }
        return id;
    }

    public Map<String, Object> searchPit(Map<String, Object> body) {
        JsonNode node = post("/_search", body, null);
        return mapper.convertValue(node, new TypeReference<Map<String, Object>>() {
        });
    }

    /** 关闭 PIT；过期或已被关闭时忽略错误，避免影响主流程。 */
    public void closePitQuietly(String pitId) {
        if (pitId == null || pitId.isBlank()) {
            return;
        }
        try {
            request("DELETE", "/_pit", Map.of("id", pitId), null);
        } catch (Exception ex) {
            log.debug("关闭 PIT 失败（可忽略）：{}", ex.getMessage());
        }
    }

    /** scroll 通道：批量导出不上 from/size 深翻页，也不依赖 ES 7/8 的 PIT 版本差异。 */
    public Map<String, Object> scrollStart(String index, Map<String, Object> body, String keepAlive) {
        JsonNode node = post("/" + index + "/_search", body, params("scroll", keepAlive));
        return mapper.convertValue(node, new TypeReference<Map<String, Object>>() {
        });
    }

    public Map<String, Object> scrollNext(String scrollId, String keepAlive) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scroll", keepAlive);
        body.put("scroll_id", scrollId);
        JsonNode node = post("/_search/scroll", body, null);
        return mapper.convertValue(node, new TypeReference<Map<String, Object>>() {
        });
    }

    public void scrollClear(String scrollId) {
        if (scrollId != null && !scrollId.isBlank()) {
            request("DELETE", "/_search/scroll", Map.of("scroll_id", java.util.List.of(scrollId)), null);
        }
    }

    /** PPL/直方图需要知道 HTTP 状态码时用它（400 与 502 的语义要区分）。 */
    public Map<String, Object> searchRaw(String index, Map<String, Object> body) {
        return search(index, body);
    }

    public static Map<String, String> params(String... kv) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put(kv[i], kv[i + 1]);
        }
        return map;
    }

    /** 检索层错误：带 HTTP 状态码。 */
    public static class SearchError extends RuntimeException {
        private final int status;

        public SearchError(String message) {
            this(message, 0);
        }

        public SearchError(String message, int status) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
