package com.nari.ruilog.common.web;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 就绪探针：给 K8s readinessProbe 用，依赖不可用时返回 503，让 Pod 自动摘流。
 *
 * <p>与 /health 分工：/health 是给人看的详细快照（永远 200），/health/ready 只回答
 * "现在能不能接业务流量"。检查项：数据库连通性、数据库初始化是否完成（建表失败必须摘流）、
 * Elasticsearch 集群状态（red 才算不可用，单节点 yellow 是正常状态）。结果缓存 5 秒，
 * 并用 single-flight 合并并发探针，避免一次冷启动/依赖抖动同时打多次检查。
 */
@RestController
public class ReadyController {

    private static final Logger log = LoggerFactory.getLogger(ReadyController.class);
    private static final long CACHE_MS = 5_000L;

    private final ObjectProvider<JdbcTemplate> jdbcProvider;
    private final ObjectProvider<DataSource> dataSourceProvider;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2)).build();

    private final Object probeLock = new Object();
    private volatile long checkedAt;
    private volatile Map<String, Object> lastResult = Map.of("status", "unknown");

    public ReadyController(ObjectProvider<JdbcTemplate> jdbcProvider,
                           ObjectProvider<DataSource> dataSourceProvider) {
        this.jdbcProvider = jdbcProvider;
        this.dataSourceProvider = dataSourceProvider;
    }

    @GetMapping("/health/ready")
    public ResponseEntity<Map<String, Object>> ready() {
        long now = System.currentTimeMillis();
        long stamp = checkedAt;
        if (stamp > 0 && now - stamp <= CACHE_MS) {
            Map<String, Object> cached = lastResult;
            if (cached.get("status") != null && !"unknown".equals(cached.get("status"))) {
                return respond(cached);
            }
        }
        synchronized (probeLock) {
            // 双重检查：并发探针只让第一个真正执行 check()，其余等待后直接读缓存。
            now = System.currentTimeMillis();
            stamp = checkedAt;
            if (stamp > 0 && now - stamp <= CACHE_MS) {
                Map<String, Object> cached = lastResult;
                if (cached.get("status") != null && !"unknown".equals(cached.get("status"))) {
                    return respond(cached);
                }
            }
            Map<String, Object> result = check();
            lastResult = result;
            // 检查耗时较长时必须用完成时刻作为缓存起点，否则结果可能刚写入就已过期。
            checkedAt = System.currentTimeMillis();
            return respond(result);
        }
    }

    private static ResponseEntity<Map<String, Object>> respond(Map<String, Object> body) {
        boolean ok = Boolean.TRUE.equals(body.get("ready"));
        return ResponseEntity.status(ok ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }

    Map<String, Object> check() {
        Map<String, Object> deps = new LinkedHashMap<>();
        boolean ready = true;

        deps.put("database", checkDatabase());
        ready &= Boolean.TRUE.equals(((Map<?, ?>) deps.get("database")).get("ok"));

        Map<String, Object> es = checkEs();
        if (es != null) {
            deps.put("elasticsearch", es);
            ready &= Boolean.TRUE.equals(es.get("ok"));
        }

        Map<String, Object> bootstrap = com.nari.ruilog.common.db.BootstrapState.describe();
        deps.put("bootstrap", bootstrap);
        if (com.nari.ruilog.common.db.BootstrapState.failed()
                || com.nari.ruilog.common.db.BootstrapState.serviceFailed()) {
            // 建表/关键种子没成功，接了流量也只会 500，必须摘流
            ready = false;
        }
        Map<String, Object> services = com.nari.ruilog.common.db.BootstrapState.services();

        Map<String, Object> searchTemplate = checkSearchTemplate();
        if (searchTemplate != null) {
            deps.put("searchTemplate", searchTemplate);
            ready &= Boolean.TRUE.equals(searchTemplate.get("ok"));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        boolean hasDegraded = services.values().stream()
                .filter(java.util.Map.class::isInstance)
                .map(java.util.Map.class::cast)
                .anyMatch(row -> row.get("degraded") != null);
        out.put("status", ready ? (hasDegraded ? "degraded" : "ok") : "not-ready");
        out.put("ready", ready);
        out.put("deps", deps);
        out.put("checkedAt", java.time.Instant.now().toString());
        return out;
    }

    private Map<String, Object> checkDatabase() {
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        try {
            DataSource ds = dataSourceProvider.getIfAvailable();
            if (ds != null) {
                com.nari.ruilog.common.db.DbCapabilities.ensure(ds);
                out.putAll(com.nari.ruilog.common.db.DbCapabilities.describe());
            }
            JdbcTemplate jdbc = jdbcProvider.getIfAvailable();
            if (jdbc != null) {
                Integer one = jdbc.queryForObject("SELECT 1", Integer.class);
                out.put("ok", one != null && one == 1);
            } else {
                if (ds == null) {
                    out.put("ok", true);
                    out.put("skipped", "no datasource");
                    return out;
                }
                try (Connection c = ds.getConnection()) {
                    out.put("ok", c.isValid(2));
                }
            }
        } catch (Exception ex) {
            out.put("ok", false);
            out.put("error", ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
        out.put("costMs", Math.round((System.nanoTime() - t0) / 1_000_000.0 * 10) / 10.0);
        return out;
    }

    /** 配置来源：Nacos 快照优先，其次环境变量（PaaS 形态没有 Nacos）。 */
    private static String cfg(String key, String def) {
        String v = com.nari.ruilog.common.config.RuntimeConfig.get(key);
        if (v != null && !v.isBlank()) {
            return v;
        }
        v = System.getenv(key);
        return v == null || v.isBlank() ? def : v;
    }

    /** 没有配置 SEARCH_URL 的服务（auth/system 等）跳过这项检查。 */
    private Map<String, Object> checkEs() {
        String url = cfg("SEARCH_URL", "");
        if (url.isBlank()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        try {
            String base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(base + "/_cluster/health?timeout=2s"))
                    .timeout(Duration.ofSeconds(3)).GET();
            String user = cfg("SEARCH_USER", "");
            String pass = cfg("SEARCH_PASSWORD", "");
            if (!user.isEmpty()) {
                String token = Base64.getEncoder()
                        .encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
                req.header("Authorization", "Basic " + token);
            }
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            String body = resp.body() == null ? "" : resp.body();
            String status = "";
            int p = body.indexOf("\"status\"");
            if (p >= 0) {
                int q1 = body.indexOf('"', p + 8);
                int q2 = q1 >= 0 ? body.indexOf('"', q1 + 1) : -1;
                if (q1 >= 0 && q2 > q1) {
                    status = body.substring(q1 + 1, q2);
                }
            }
            out.put("status", status);
            out.put("httpStatus", resp.statusCode());
            // red = 主分片不可用，必须摘流；yellow（单节点无副本）属正常
            out.put("ok", resp.statusCode() / 100 == 2 && !"red".equalsIgnoreCase(status));
        } catch (Exception ex) {
            out.put("ok", false);
            out.put("error", ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
        out.put("costMs", Math.round((System.nanoTime() - t0) / 1_000_000.0 * 10) / 10.0);
        if (Boolean.FALSE.equals(out.get("ok"))) {
            log.debug("就绪检查：Elasticsearch 不可用 {}", out);
        }
        return out;
    }

    /**
     * 模板/ILM 就绪检查：只对显式打开 SEARCH_REQUIRE_TEMPLATE 的服务生效。
     * 模板缺失时返回 503，避免 ingest 按动态 mapping 先写出脏索引。
     */
    private Map<String, Object> checkSearchTemplate() {
        if (!"1".equals(cfg("SEARCH_REQUIRE_TEMPLATE", "0"))
                && !"true".equalsIgnoreCase(cfg("SEARCH_REQUIRE_TEMPLATE", "0"))) {
            return null;
        }
        String url = cfg("SEARCH_URL", "");
        if (url.isBlank()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        String base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        String user = cfg("SEARCH_USER", "");
        String pass = cfg("SEARCH_PASSWORD", "");
        try {
            for (Map.Entry<String, String> item : Map.of(
                    "template", "/_index_template/logs-daily-template",
                    "ilmPolicy", "/_ilm/policy/ruilog-detail-retention").entrySet()) {
                HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(base + item.getValue()))
                        .timeout(Duration.ofSeconds(3)).GET();
                if (!user.isEmpty()) {
                    String token = Base64.getEncoder()
                            .encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
                    req.header("Authorization", "Basic " + token);
                }
                HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
                out.put(item.getKey() + "Status", resp.statusCode());
                if (resp.statusCode() != 200) {
                    out.put(item.getKey() + "Error", "HTTP " + resp.statusCode());
                }
            }
            out.put("ok", out.get("templateStatus").equals(200) && out.get("ilmPolicyStatus").equals(200));
        } catch (Exception ex) {
            out.put("ok", false);
            out.put("error", ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
        out.put("costMs", Math.round((System.nanoTime() - t0) / 1_000_000.0 * 10) / 10.0);
        return out;
    }
}
