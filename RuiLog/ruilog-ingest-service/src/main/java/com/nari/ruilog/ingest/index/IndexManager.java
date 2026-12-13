package com.nari.ruilog.ingest.index;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.es.EsClient;
import com.nari.ruilog.ingest.util.Json;

/**
 * 索引生命周期写入侧：按天建索引 + 读写别名维护（Python index_manager.py 移植）。
 *
 * <p>索引与别名约定：
 * <ul>
 *   <li>日志索引 logs-&lt;tenant&gt;-YYYY.MM.DD</li>
 *   <li>写别名 logs-&lt;tenant&gt;-write，只指向当天索引</li>
 *   <li>读别名 logs-&lt;tenant&gt;，指向该租户所有日期索引</li>
 * </ul>
 * 日期取 UTC，与 @timestamp 的 UTC 语义一致。
 *
 * <p>降级策略：别名维护失败不阻断写入——返回当天日期索引名让 bulk 直接写死索引。
 * 日志丢失比索引名不规范严重得多，后续请求会重试别名维护自愈。
 */
@Component
public class IndexManager {

    private static final Logger log = LoggerFactory.getLogger(IndexManager.class);

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy.MM.dd").withZone(ZoneOffset.UTC);
    private static final double FAIL_LOG_INTERVAL = Env.getDouble("INDEX_ALIAS_FAIL_LOG_INTERVAL", 60);
    /** 写别名缓存的有效期：命中即返回，不再每请求打 ES；到期后复核一次，外部误删能被发现。 */
    private static final long VERIFY_MS = Math.max(1,
            (long) (Env.getDouble("INDEX_ALIAS_VERIFY_SECONDS", 60) * 1000));
    private static final int RETRY_ATTEMPTS = Env.getInt("INDEX_ALIAS_RETRY_ATTEMPTS", 4);
    private static final double RETRY_BASE = Env.getDouble("INDEX_ALIAS_RETRY_BASE", 1.0);
    private static final double RETRY_MAX = Env.getDouble("INDEX_ALIAS_RETRY_MAX", 5.0);

    /** 已确认可写的当天索引：日期 + 最近一次复核时间，命中快路径不再访问 ES。 */
    private static final class Ready {
        private final String date;
        private volatile long verifiedAt;

        private Ready(String date, long verifiedAt) {
            this.date = date;
            this.verifiedAt = verifiedAt;
        }
    }

    private final Map<String, Ready> ready = new ConcurrentHashMap<>();
    /** 已确认当天索引是 data stream 的租户 → 日期；命中后不再重复探测。 */
    private final Map<String, String> dataStreams = new ConcurrentHashMap<>();
    private final Map<String, Long> failLogAt = new ConcurrentHashMap<>();
    private final Object lock = new Object();

    public static class IndexException extends RuntimeException {
        public IndexException(String message) {
            super(message);
        }
    }

    public static String indexDate() {
        return DATE_FMT.format(ZonedDateTime.now(ZoneOffset.UTC));
    }

    public static String normalizeTenant(String tenant) {
        if (tenant == null || tenant.isBlank() || "all".equals(tenant) || "*".equals(tenant)) {
            throw new IndexException("写入需要明确的租户编码，收到 " + tenant
                    + "；无法归属的日志应在入口拒收，不允许兜底落库");
        }
        return tenant;
    }

    public static String writeAlias(String tenant) {
        return "logs-" + normalizeTenant(tenant) + "-write";
    }

    public static String readAlias(String tenant) {
        return "logs-" + normalizeTenant(tenant);
    }

    public static String dailyIndex(String tenant, String date) {
        return "logs-" + normalizeTenant(tenant) + "-" + (date == null ? indexDate() : date);
    }

    /** 连接级失败（对端没起来/被端口代理掐断）值得重试；语义错误重试无意义。 */
    public static boolean isTransient(RuntimeException ex) {
        if (ex instanceof EsClient.EsException es) {
            return es.getStatus() == 0 || es.getStatus() >= 500;
        }
        String name = ex.getClass().getSimpleName();
        return List.of("ConnectException", "HttpConnectTimeoutException",
                "HttpTimeoutException", "SocketException", "IOException").contains(name);
    }

    @FunctionalInterface
    public interface Action {
        void run() throws Exception;
    }

    /** 对连接级失败做指数退避重试；非连接类异常立即抛出。 */
    public static void retryTransient(Action action) {
        double delay = RETRY_BASE;
        RuntimeException last = null;
        for (int attempt = 0; attempt < Math.max(1, RETRY_ATTEMPTS); attempt++) {
            try {
                action.run();
                return;
            } catch (RuntimeException ex) {
                if (!isTransient(ex)) {
                    throw ex;
                }
                last = ex;
            } catch (Exception ex) {
                throw new IndexException(ex.getMessage());
            }
            if (attempt == RETRY_ATTEMPTS - 1) {
                break;
            }
            try {
                Thread.sleep((long) (delay * 1000));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            delay = Math.min(delay * 2, RETRY_MAX);
        }
        if (last != null) {
            throw last;
        }
    }

    @FunctionalInterface
    public interface Call<T> {
        T run() throws Exception;
    }

    /** 与 retryTransient 同策略，但把结果带回来（bulk 需要逐条看结果，不能只吞异常）。 */
    public static <T> T retryTransientValue(Call<T> call) {
        double delay = RETRY_BASE;
        RuntimeException last = null;
        for (int attempt = 0; attempt < Math.max(1, RETRY_ATTEMPTS); attempt++) {
            try {
                return call.run();
            } catch (RuntimeException ex) {
                if (!isTransient(ex)) {
                    throw ex;
                }
                last = ex;
            } catch (Exception ex) {
                throw new IndexException(ex.getMessage());
            }
            if (attempt == RETRY_ATTEMPTS - 1) {
                break;
            }
            try {
                Thread.sleep((long) (delay * 1000));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            delay = Math.min(delay * 2, RETRY_MAX);
        }
        throw last == null ? new IndexException("重试失败") : last;
    }

    /** 确保当天索引存在且读写别名就绪，返回可安全写入的目标名（幂等）。 */
    public String ensureWriteTarget(EsClient client, String tenant) {
        String t = normalizeTenant(tenant);
        String date = indexDate();
        String wa = writeAlias(t);

        // 快路径：缓存有效期内直接返回，不取锁、不访问 ES。
        // 原实现每次请求都在全局锁内做一次 existsAlias，等于把接入吞吐钉死在 ES 往返上。
        Ready cached = ready.get(t);
        if (cached != null && date.equals(cached.date)
                && System.currentTimeMillis() - cached.verifiedAt < VERIFY_MS) {
            return wa;
        }

        synchronized (lock) {
            String idx = dailyIndex(t, date);

            // 进锁后复查：并发下别的线程可能已经刷新过
            cached = ready.get(t);
            if (cached != null && date.equals(cached.date)
                    && System.currentTimeMillis() - cached.verifiedAt < VERIFY_MS) {
                return wa;
            }

            // ES 7.16+ 的内置 logs 模板会把同名索引建成 data stream：它不能挂写别名，
            // 也不接受 index 动作（只接受 create），所以直接以 data stream 名为写入目标。
            if (!date.equals(dataStreams.get(t))) {
                try {
                    if (client.existsDataStream(idx)) {
                        dataStreams.put(t, date);
                        log.info("租户 {} 的当天索引 {} 是 data stream，按 data stream 直写（不建写别名）", t, idx);
                    }
                } catch (RuntimeException ignored) {
                    // 探测失败按普通索引继续
                }
            }
            if (date.equals(dataStreams.get(t))) {
                if (failLogAt.remove(t) != null) {
                    log.info("租户 {} 恢复 data stream 写入：{}", t, idx);
                }
                return idx;
            }

            // 缓存过期：只在到期后复核一次别名是否还在（防外部误删）
            if (cached != null && date.equals(cached.date)) {
                try {
                    if (client.existsAlias(wa)) {
                        cached.verifiedAt = System.currentTimeMillis();
                        return wa;
                    }
                } catch (RuntimeException ignored) {
                    // 探测失败 → 缓存失效，走下方重建
                }
                ready.remove(t);
            }

            String ra = readAlias(t);

            try {
                retryTransient(() -> setup(client, wa, ra, idx));
                ready.put(t, new Ready(date, System.currentTimeMillis()));
                if (failLogAt.remove(t) != null) {
                    log.info("租户 {} 的索引别名已恢复，指向 {}", t, wa);
                }
                return wa;
            } catch (RuntimeException ex) {
                ready.remove(t);
                long now = System.currentTimeMillis();
                long last = failLogAt.getOrDefault(t, Long.MIN_VALUE);
                if (now - last >= FAIL_LOG_INTERVAL * 1000) {
                    failLogAt.put(t, now);
                    log.warn("租户 {} 索引别名维护失败，降级写日期索引 {}：{}: {}", t, idx,
                            ex.getClass().getSimpleName(), ex.getMessage());
                }
                return idx;
            }
        }
    }

    /**
     * 启动时幂等安装索引模板与 ILM，避免“服务起来了但 mapping 是动态的”。
     *
     * <p>模板文件打进 ingest jar；失败不抛出，由 /health/ready 的模板校验把 Pod 摘流，
     * 这样既有明确日志，也不会让一个没有模板的环境继续写脏索引。
     *
     * @return true 表示模板与 ILM 均已确认存在
     */
    public boolean ensureSearchTemplate(EsClient client) {
        boolean autoInstall = Env.flag("SEARCH_TEMPLATE_AUTO_INSTALL", true);
        String templatePath = "/_index_template/logs-daily-template";
        String policyPath = "/_ilm/policy/" + EsClient.DETAIL_RETENTION_POLICY;
        try {
            if (autoInstall) {
                client.requestJson("PUT", templatePath, templateBody(), null);
                client.requestJson("PUT", policyPath, ilmBody(), null);
                log.info("Elasticsearch 索引模板与 ILM 已就绪：{}，retention={}d",
                        templatePath, retentionDays());
            } else {
                client.request("GET", templatePath, null, null, null);
                client.request("GET", policyPath, null, null, null);
            }
            return true;
        } catch (RuntimeException ex) {
            log.error("Elasticsearch 索引模板/ILM 未就绪（autoInstall={}）：{}: {}；"
                            + "请检查 SEARCH_URL/账号权限，或先执行 deploy/scripts/02-apply-template.sh",
                    autoInstall, ex.getClass().getSimpleName(), ex.getMessage());
            return false;
        }
    }

    /** 模板资源随 jar 发布；shards/replicas 仍由部署参数覆盖，避免把生产分片数写死。 */
    Map<String, Object> templateBody() {
        try (InputStream in = IndexManager.class.getResourceAsStream("/es/logs-template.json")) {
            if (in == null) {
                throw new IndexException("classpath 缺少 /es/logs-template.json");
            }
            Map<String, Object> body = Json.readMap(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            Map<String, Object> template = Json.mapOf(body.get("template"));
            Map<String, Object> settings = Json.mapOf(template.get("settings"));
            settings.put("number_of_shards", Env.getInt("SEARCH_SHARDS", 1));
            settings.put("number_of_replicas", Env.getInt("SEARCH_REPLICAS", 0));
            template.put("settings", settings);
            body.put("template", template);
            return body;
        } catch (java.io.IOException ex) {
            throw new IndexException("读取 ES 模板失败：" + ex.getMessage());
        }
    }

    private static Map<String, Object> ilmBody() {
        Map<String, Object> hot = Map.of(
                "min_age", "0ms",
                "actions", Map.of("set_priority", Map.of("priority", 100)));
        Map<String, Object> delete = Map.of(
                "min_age", retentionDays() + "d",
                "actions", Map.of("delete", Map.of()));
        return Map.of("policy", Map.of("phases", Map.of("hot", hot, "delete", delete)));
    }

    private static int retentionDays() {
        return Math.max(1, Env.getInt("SEARCH_RETENTION_DAYS", 90));
    }

    private void setup(EsClient client, String wa, String ra, String idx) {
        // 0) 自愈：写别名名若已被误建成真实索引，必须先删掉才能建同名别名
        try {
            if (client.existsIndex(wa) && !client.existsAlias(wa)) {
                client.deleteIndex(wa, true);
                log.info("清理了与写别名同名的残留索引：{}", wa);
            }
        } catch (RuntimeException ignored) {
            // 删不掉就让别名维护去失败，最终降级写日期索引
        }

        // 1) 建当天索引；mapping 由模板负责，这里只绑 ILM 策略
        if (!client.existsIndex(idx)) {
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("settings", Map.of("index.lifecycle.name", EsClient.DETAIL_RETENTION_POLICY));
                client.createIndex(idx, body);
            } catch (EsClient.EsException ex) {
                if (!String.valueOf(ex.getMessage()).toLowerCase(Locale.ROOT)
                        .contains("resource_already_exists")) {
                    throw ex;
                }
            }
        }

        // 2) 原子地把写别名切到今天，并把读别名也指过来
        Map<String, Object> aliasRes = client.getAlias(wa, true);
        List<String> old = new ArrayList<>();
        for (String key : aliasRes.keySet()) {
            if (key.startsWith("logs-")) {
                old.add(key);
            }
        }
        List<Map<String, Object>> actions = new ArrayList<>();
        actions.add(Map.of("add", Map.of("index", idx, "alias", wa)));
        actions.add(Map.of("add", Map.of("index", idx, "alias", ra)));
        for (String oldIdx : old) {
            if (!oldIdx.equals(idx)) {
                actions.add(Map.of("remove", Map.of("index", oldIdx, "alias", wa)));
            }
        }
        client.updateAliases(Map.of("actions", actions));
    }

    /** 清除缓存：租户注销、索引被外部删除或测试时调用。 */
    public void forget(String tenant) {
        synchronized (lock) {
            if (tenant == null) {
                ready.clear();
            } else {
                ready.remove(normalizeTenant(tenant));
            }
        }
    }
}
