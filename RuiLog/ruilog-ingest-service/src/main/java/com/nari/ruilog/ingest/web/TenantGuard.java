package com.nari.ruilog.ingest.web;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.db.IngestDb;
import com.nari.ruilog.ingest.es.EsClient;
import com.nari.ruilog.ingest.util.Json;

/**
 * 租户级准入：额度（tenant_quotas，GB）+ 每秒条数限速。
 *
 * <p>额度口径：按 ES 主分片存储量（logs-&lt;tenant&gt;-* 的 pri.store.size）与 quota_gb 比较，
 * 用量默认缓存 5 分钟，避免每个请求打一次 _cat。ES 不可用时按放行处理（fail-open）：
 * 额度是防噪声邻居的软约束，不能因为查不到用量把整条接入链路卡死。
 *
 * <p>限速是单实例内存窗口，按 Pod 计；集群总量约等于 副本数 × 配置值。
 */
@Component
public class TenantGuard {

    private static final Logger log = LoggerFactory.getLogger(TenantGuard.class);

    private static final boolean QUOTA_ENABLED = Env.flag("INGEST_QUOTA_ENFORCE", true);
    private static final long QUOTA_TTL_MS = Math.max(1000,
            (long) (Env.getDouble("INGEST_QUOTA_TTL_SECONDS", 60) * 1000));
    private static final long USAGE_TTL_MS = Math.max(1000,
            (long) (Env.getDouble("INGEST_QUOTA_USAGE_TTL_SECONDS", 300) * 1000));
    private static final int MAX_EPS = Env.getInt("INGEST_TENANT_MAX_EPS", 2000);
    private static final long GB = 1024L * 1024L * 1024L;

    private final IngestDb db;
    private final EsClient es;

    private final Map<String, long[]> quotaCache = new ConcurrentHashMap<>();   // [bytes, fetchedAt]
    private final Map<String, long[]> usageCache = new ConcurrentHashMap<>();   // [bytes, fetchedAt]
    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private volatile long lastSkipLogAt;

    public TenantGuard(IngestDb db, EsClient es) {
        this.db = db;
        this.es = es;
    }

    /** 准入检查：超限抛 429，调用方无需清理任何状态。 */
    public void admit(String tenant, int docs) {
        if (tenant == null || tenant.isBlank()) {
            return;
        }
        rate(tenant, docs);
        quota(tenant);
    }

    // ------------------------------------------------------------------
    // 限速
    // ------------------------------------------------------------------
    private void rate(String tenant, int docs) {
        if (MAX_EPS <= 0 || docs <= 0) {
            return;
        }
        long sec = System.currentTimeMillis() / 1000;
        Window w = windows.computeIfAbsent(tenant, k -> new Window());
        int used;
        synchronized (w) {
            if (w.sec != sec) {
                w.sec = sec;
                w.count.set(0);
            }
            used = w.count.addAndGet(docs);
        }
        if (used > MAX_EPS) {
            throw new BizException(429, "租户 " + tenant + " 超过写入速率上限 " + MAX_EPS
                    + " 条/秒（本实例），请降低发送速率或联系管理员调整 INGEST_TENANT_MAX_EPS");
        }
    }

    // ------------------------------------------------------------------
    // 额度
    // ------------------------------------------------------------------
    private void quota(String tenant) {
        if (!QUOTA_ENABLED) {
            return;
        }
        long limit = quotaBytes(tenant);
        if (limit <= 0) {
            return;
        }
        long used = usageBytes(tenant);
        if (used < 0) {
            return; // 用量未知：放行
        }
        if (used >= limit) {
            throw new BizException(429, "租户 " + tenant + " 已用 " + human(used) + "，达到配额 "
                    + human(limit) + "，写入被拒；请在「日志空间-存储配置」调整配额或清理数据");
        }
    }

    private long quotaBytes(String tenant) {
        long now = System.currentTimeMillis();
        long[] c = quotaCache.get(tenant);
        if (c != null && now - c[1] < QUOTA_TTL_MS) {
            return c[0];
        }
        long bytes = 0;
        try {
            Map<String, Object> row = db.one(
                    "SELECT quota_gb FROM tenant_quotas WHERE tenant_code = ?", tenant);
            Object gb = firstQuota(row);
            if (gb != null) {
                BigDecimal v = new BigDecimal(String.valueOf(gb));
                bytes = v.multiply(BigDecimal.valueOf(GB)).longValue();
            }
        } catch (RuntimeException ex) {
            log.debug("读取租户 {} 配额失败，按不限额处理：{}", tenant, ex.getMessage());
            return 0;
        }
        quotaCache.put(tenant, new long[] {bytes, now});
        return bytes;
    }

    private static Object firstQuota(Map<String, Object> row) {
        if (row == null || row.isEmpty()) {
            return null;
        }
        Object v = row.get("quota_gb");
        return v != null ? v : row.get("QUOTA_GB");
    }

    private long usageBytes(String tenant) {
        long now = System.currentTimeMillis();
        long[] c = usageCache.get(tenant);
        if (c != null && now - c[1] < USAGE_TTL_MS) {
            return c[0];
        }
        long bytes;
        try {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("format", "json");
            params.put("bytes", "b");
            params.put("h", "pri.store.size");
            params.put("expand_wildcards", "open");
            Map<String, Object> resp = es.request("GET", "/_cat/indices/logs-" + tenant + "-*",
                    null, null, params).body();
            Object body = resp.get("_body");
            bytes = sumStoreSize(body);
        } catch (RuntimeException ex) {
            long t = System.currentTimeMillis();
            if (t - lastSkipLogAt > 60_000) {
                lastSkipLogAt = t;
                log.warn("查询租户 {} 存储用量失败，本次按放行处理：{}: {}", tenant,
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
            return -1;
        }
        usageCache.put(tenant, new long[] {bytes, now});
        return bytes;
    }

    private static long sumStoreSize(Object body) {
        long sum = 0;
        if (body instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) {
                    continue;
                }
                Map<String, Object> row = Json.mapOf(m);
                Object v = row.get("pri.store.size");
                if (v == null) {
                    v = row.get("store.size");
                }
                if (v != null) {
                    try {
                        sum += Long.parseLong(String.valueOf(v).trim());
                    } catch (NumberFormatException ignored) {
                        // _cat 偶发返回 "-" 之类，忽略该行
                    }
                }
            }
        }
        return sum;
    }

    private static String human(long bytes) {
        if (bytes >= GB) {
            return String.format("%.2f GB", bytes / (double) GB);
        }
        return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
    }

    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("quotaEnforce", QUOTA_ENABLED);
        out.put("maxEps", MAX_EPS);
        out.put("quotaCacheTtlSec", QUOTA_TTL_MS / 1000);
        out.put("usageCacheTtlSec", USAGE_TTL_MS / 1000);
        return out;
    }

    /** 单租户 1 秒计数窗口。 */
    private static final class Window {
        private long sec;
        private final AtomicInteger count = new AtomicInteger();
    }
}
