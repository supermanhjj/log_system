package com.nari.ruilog.common.config;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Nacos 2.x 配置读取（对应 Python 版 services/_nacos_bootstrap.py）。
 *
 * <p>只在 {@code CONFIG_SOURCE=nacos} 时启用；默认 env 模式完全不经过这里。
 *
 * <p>Nacos 侧约定一个 Data ID（缺省 ruilog-application）：
 * <pre>
 * common:               所有服务共享
 * services.&lt;service&gt;:   当前服务专属，同名键覆盖 common
 * </pre>
 * 键名直接用环境变量名，加载后拍平成键值，现场不需要为 Java 版重写配置。
 */
public final class NacosConfigLoader {

    private static final Logger log = LoggerFactory.getLogger(NacosConfigLoader.class);

    /** 这些键只描述"怎么连 Nacos"，不允许被 Nacos 里的内容覆盖。 */
    private static final Set<String> PROTECTED = Set.of(
            "CONFIG_SOURCE", "SERVICE_NAME", "POD_NAMESPACE",
            "NACOS_SERVER_ADDR", "NACOS_CONTEXT_PATH", "NACOS_NAMESPACE", "NACOS_GROUP",
            "NACOS_DATA_ID", "NACOS_USERNAME", "NACOS_PASSWORD", "NACOS_AUTH_ENABLED",
            "NACOS_TENANT", "NACOS_TIMEOUT", "NACOS_TLS_VERIFY");

    private static final ObjectMapper JSON = new ObjectMapper();

    private NacosConfigLoader() {
    }

    /** 读取并拍平配置；失败抛 IllegalStateException，让 Pod 直接起不来而不是带着空配置跑。 */
    public static Map<String, String> load() {
        String service = env("SERVICE_NAME", "");
        if (service.isEmpty()) {
            throw new IllegalStateException("Nacos 模式必须设置 SERVICE_NAME");
        }
        String namespace = env("NACOS_NAMESPACE", "");
        String dataId = env("NACOS_DATA_ID", "ruilog-application");
        String group = env("NACOS_GROUP", "DEFAULT_GROUP");
        // v1 /cs/configs 的命名空间参数名是 tenant（历史叫法），缺省即 public
        String tenant = env("NACOS_TENANT", namespace);
        String user = env("NACOS_USERNAME", "");
        String password = env("NACOS_PASSWORD", "");
        boolean auth = !"0".equals(lower(env("NACOS_AUTH_ENABLED", user.isEmpty() ? "0" : "1")));

        RuntimeException last = null;
        for (String base : bases()) {
            try {
                String token = auth && !user.isEmpty() ? login(base, user, password) : null;
                String text = fetchText(base, token, dataId, group, tenant, user, password);
                Map<String, String> merged = merge(parseYaml(text), service);
                log.info("[nacos] 从 {} 读取 {}/{}/{}，服务 {}，{} 项", base, dataId, group,
                        tenant.isEmpty() ? "public" : tenant, service, merged.size());
                return merged;
            } catch (RuntimeException ex) {
                last = ex;
                log.warn("[nacos] 连接 {} 失败：{}", base, ex.getMessage());
            }
        }
        throw new IllegalStateException("Nacos 配置读取失败：" + (last == null ? "无可用地址" : last.getMessage()), last);
    }

    public static List<String> bases() {
        return bases(env("NACOS_SERVER_ADDR", ""));
    }

    /** 地址归一化：补协议、去掉尾部斜杠、没有上下文路径时补 /nacos；多地址按顺序回落。 */
    static List<String> bases(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalStateException("NACOS_SERVER_ADDR 未设置");
        }
        Set<String> out = new LinkedHashSet<>();
        for (String item : raw.split(",")) {
            String base = item.trim();
            if (base.isEmpty()) {
                continue;
            }
            if (!base.contains("://")) {
                base = "http://" + base;
            }
            base = base.replaceAll("/+$", "");
            URI uri = URI.create(base);
            String path = uri.getPath() == null ? "" : uri.getPath();
            if (path.isEmpty() || "/".equals(path)) {
                base = base + "/nacos";
            }
            out.add(base.replaceAll("/+$", ""));
        }
        if (out.isEmpty()) {
            throw new IllegalStateException("NACOS_SERVER_ADDR 为空");
        }
        return new ArrayList<>(out);
    }

    private static String login(String base, String user, String password) {
        String body = "username=" + enc(user) + "&password=" + enc(password);
        HttpResponse<String> resp = send(base + "/v1/auth/login", body);
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("Nacos 登录失败 HTTP " + resp.statusCode());
        }
        String token = text(resp.body(), "accessToken");
        if (token.isEmpty()) {
            token = text(resp.body(), "token");
        }
        if (token.isEmpty()) {
            throw new IllegalStateException("Nacos 登录成功但未返回 accessToken");
        }
        return token;
    }

    private static String fetchText(String base, String token, String dataId, String group,
                                    String tenant, String user, String password) {
        StringBuilder url = new StringBuilder(base).append("/v1/cs/configs")
                .append("?dataId=").append(enc(dataId))
                .append("&group=").append(enc(group));
        if (tenant != null && !tenant.isEmpty() && !"public".equals(tenant)) {
            url.append("&tenant=").append(enc(tenant));
        }
        if (token != null && !token.isEmpty()) {
            url.append("&accessToken=").append(enc(token));
        }
        HttpResponse<String> resp = send(url.toString(), null);
        if ((resp.statusCode() == 401 || resp.statusCode() == 403) && (token == null || token.isEmpty())
                && !user.isEmpty()) {
            // 部分自建 Nacos 允许用户名/密码直接带在配置查询上
            resp = send(url + "&username=" + enc(user) + "&password=" + enc(password), null);
        }
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("读取配置失败 HTTP " + resp.statusCode()
                    + "（" + dataId + "/" + group + "）");
        }
        String body = resp.body();
        String trimmed = body == null ? "" : body.trim();
        if (trimmed.startsWith("{")) {
            try {
                Map<?, ?> payload = JSON.readValue(trimmed, Map.class);
                Object content = payload.get("content");
                if (content instanceof String s) {
                    return s;
                }
            } catch (IOException ignore) {
                // 不是 JSON 包装，按原文当 YAML
            }
        }
        return body == null ? "" : body;
    }

    private static HttpResponse<String> send(String url, String formBody) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeout()))
                    .header("Accept", "text/plain, application/yaml, application/json");
            if (formBody == null) {
                builder.GET();
            } else {
                builder.header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(formBody));
            }
            return client().send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new IllegalStateException("请求 " + url + " 失败：" + ex.getMessage(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("请求 " + url + " 被中断", ex);
        }
    }

    private static HttpClient client() {
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(timeout()));
        if ("0".equals(lower(env("NACOS_TLS_VERIFY", "1")))
                || "false".equals(lower(env("NACOS_TLS_VERIFY", "1")))) {
            builder.sslContext(trustAll());
        }
        return builder.build();
    }

    private static SSLContext trustAll() {
        try {
            TrustManager[] managers = {new X509TrustManager() {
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
            ctx.init(null, managers, new java.security.SecureRandom());
            return ctx;
        } catch (Exception ex) {
            throw new IllegalStateException("初始化 TLS 上下文失败：" + ex.getMessage(), ex);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parseYaml(String text) {
        Object data;
        try {
            data = new Yaml().load(text == null ? "" : text);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Nacos 配置不是合法 YAML：" + ex.getMessage(), ex);
        }
        if (data == null) {
            throw new IllegalStateException("Nacos 配置为空");
        }
        if (!(data instanceof Map)) {
            throw new IllegalStateException("Nacos YAML 顶层必须是 map");
        }
        return (Map<String, Object>) data;
    }

    @SuppressWarnings("unchecked")
    static Map<String, String> merge(Map<String, Object> config, String service) {
        Object commonRaw = config.get("common");
        Object servicesRaw = config.get("services");
        if (!(commonRaw instanceof Map) || !(servicesRaw instanceof Map)) {
            throw new IllegalStateException("Nacos YAML 需要 common 和 services 两个 map");
        }
        Map<String, Object> common = (Map<String, Object>) commonRaw;
        Map<String, Object> services = (Map<String, Object>) servicesRaw;
        Object specificRaw = services.get(service);
        Map<String, Object> specific = new LinkedHashMap<>();
        if (specificRaw instanceof Map) {
            specific = (Map<String, Object>) specificRaw;
        } else if (specificRaw != null) {
            throw new IllegalStateException("services." + service + " 必须是 map");
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map<String, Object> source : List.of(common, specific)) {
            for (Map.Entry<String, Object> e : source.entrySet()) {
                String key = e.getKey();
                if (key == null || PROTECTED.contains(key)) {
                    continue;
                }
                result.put(key, stringify(e.getValue(), key));
            }
        }
        return result;
    }

    private static String stringify(Object value, String key) {
        if (value == null) {
            return "";
        }
        if (value instanceof Boolean b) {
            return b ? "true" : "false";
        }
        if (value instanceof String || value instanceof Number) {
            return String.valueOf(value);
        }
        throw new IllegalStateException("Nacos 配置 " + key + " 必须是标量，不能是 map/list");
    }

    /** 从 JSON 里取一个字符串字段，取不到返回空串。 */
    private static String text(String json, String field) {
        if (json == null || json.isEmpty()) {
            return "";
        }
        try {
            Map<?, ?> map = JSON.readValue(json, Map.class);
            Object v = map.get(field);
            return v == null ? "" : String.valueOf(v);
        } catch (IOException ex) {
            return "";
        }
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        if (v == null) {
            return fallback;
        }
        v = v.trim();
        return v.isEmpty() ? fallback : v;
    }

    private static int timeout() {
        try {
            return Math.max(1, Integer.parseInt(env("NACOS_TIMEOUT", "10")));
        } catch (NumberFormatException ex) {
            return 10;
        }
    }

    private static String lower(String v) {
        return v == null ? "" : v.toLowerCase(Locale.ROOT);
    }

    private static String enc(String v) {
        return URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8);
    }
}
