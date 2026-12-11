package com.nari.ruilog.ingest.source;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nari.ruilog.ingest.db.IngestDb;
import com.nari.ruilog.ingest.schema.LogSchema;
import com.nari.ruilog.ingest.util.Json;

/**
 * 采集器通道的租户归属判定（Python derive_tenant 移植，安全关键路径）。
 *
 * <p>旧实现把采集端注入的 tenant_id 放第一优先级——任何持有 collector key 的人
 * 都能往任意租户写数据，索引隔离与行级过滤全部失效。现在的优先级：
 * <ol>
 *   <li>K8s namespace 映射（容器日志文件名里的 namespace，部署元数据非正文）</li>
 *   <li>主机台账 hosts（平台自身组件 / CMDB）</li>
 *   <li>来源文件名（仅非 K8s 本地单文件日志）</li>
 * </ol>
 * 推导不出归属 → 直接拒收，注入值只用于比对留痕，绝不单独决定归属。
 */
@Component
public class TenantResolver {

    private static final Logger log = LoggerFactory.getLogger(TenantResolver.class);

    private static final long CACHE_TTL_MS = 30_000L;

    public record Decision(String tenant, String action) {
    }

    public record Collector(String code, String name, List<String> tenantAllow, boolean legacy) {
    }

    private final IngestDb db;

    private volatile Map<String, String> namespaceMap = Map.of();
    private volatile long namespaceAt;
    private volatile Map<String, String> hostMap = Map.of();
    private volatile long hostAt;

    public TenantResolver(IngestDb db) {
        this.db = db;
    }

    /** K8s 容器日志文件名 <pod>_<namespace>_<container>.log 取 namespace。 */
    public static String k8sNamespaceFromSrc(String src) {
        if (src == null || src.isBlank()) {
            return "";
        }
        String base = src.substring(src.lastIndexOf('/') + 1);
        if (!base.endsWith(".log")) {
            return "";
        }
        String[] parts = base.substring(0, base.length() - 4).split("_");
        if (parts.length < 3) {
            return "";
        }
        return parts[parts.length - 2];
    }

    public Map<String, String> namespaceTenantMap() {
        long now = System.currentTimeMillis();
        if (now - namespaceAt > CACHE_TTL_MS) {
            try {
                List<Map<String, Object>> rows = db.query(
                        "SELECT namespace, tenant FROM namespace_tenant WHERE tenant <> ''");
                Map<String, String> map = new LinkedHashMap<>();
                for (Map<String, Object> r : rows) {
                    map.put(LogSchema.str(r.get("namespace")), LogSchema.str(r.get("tenant")));
                }
                namespaceMap = map;
                namespaceAt = now;
            } catch (RuntimeException ex) {
                // 查库失败不缓存空结果，避免一次抖动导致整批 K8s 日志落 unknown
                log.warn("租户映射台账查询失败，沿用旧缓存：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
        return namespaceMap;
    }

    public Map<String, String> hostTenantMap() {
        long now = System.currentTimeMillis();
        if (now - hostAt > CACHE_TTL_MS) {
            try {
                List<Map<String, Object>> rows = db.query("SELECT host, tenant FROM hosts WHERE tenant <> ''");
                Map<String, String> map = new LinkedHashMap<>();
                for (Map<String, Object> r : rows) {
                    map.put(LogSchema.str(r.get("host")), LogSchema.str(r.get("tenant")));
                }
                hostMap = map;
                hostAt = now;
            } catch (RuntimeException ex) {
                log.warn("主机台账查询失败，沿用旧缓存：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
        return hostMap;
    }

    /** 台账变更后立即失效，避免新映射要等半分钟才生效。 */
    public void invalidateHosts() {
        hostAt = 0;
    }

    public void invalidateNamespaces() {
        namespaceAt = 0;
    }

    public Decision derive(Map<String, Object> rec, Collector collector) {
        String injected = LogSchema.str(rec.get("tenant_id")).trim();
        String inferred = "";
        String src = LogSchema.str(rec.get("src_file")).trim();
        String ns = k8sNamespaceFromSrc(src);
        if (!ns.isEmpty()) {
            inferred = namespaceTenantMap().getOrDefault(ns, "");
        }

        String host = LogSchema.str(rec.get("host")).trim();
        if (inferred.isEmpty() && !host.isEmpty()) {
            inferred = hostTenantMap().getOrDefault(host, "");
        }

        // 兜底只对非 K8s 路径生效：否则未配置映射的 namespace 会被报成
        // 「租户 app-1_prod-pms_app-2 不存在」，把排查方向带偏
        if (inferred.isEmpty() && !src.isEmpty() && ns.isEmpty()) {
            String base = src.substring(src.lastIndexOf('/') + 1);
            if (base.endsWith(".log")) {
                inferred = base.substring(0, base.length() - 4);
            }
        }

        if (inferred.isEmpty()) {
            if (!injected.isEmpty()) {
                audit("unassigned", collector, injected, inferred, "", rec);
            }
            return new Decision("", "unassigned");
        }

        String action = !injected.isEmpty() && !injected.equals(inferred) ? "mismatch" : "ok";
        List<String> allow = collector == null || collector.tenantAllow() == null
                ? List.of() : collector.tenantAllow();
        if (!allow.isEmpty() && !allow.contains(inferred)) {
            audit("out_of_scope", collector, injected, inferred, "", rec);
            return new Decision("", "out_of_scope");
        }
        if ("mismatch".equals(action)) {
            audit("mismatch", collector, injected, inferred, inferred, rec);
        }
        return new Decision(inferred, action);
    }

    public String rejectReason(Map<String, Object> rec, String tenant, Set<String> known) {
        String src = LogSchema.str(rec.get("src_file")).trim();
        String ns = k8sNamespaceFromSrc(src);
        if (!ns.isEmpty()) {
            if (!tenant.isEmpty() && !known.contains(tenant)) {
                return "namespace「" + ns + "」映射到已停用租户「" + tenant + "」（请更新 namespace_tenant 表）";
            }
            return "namespace「" + ns + "」未在 namespace_tenant 表配置租户映射";
        }
        if (!tenant.isEmpty() && !known.contains(tenant)) {
            return "租户「" + tenant + "」不存在或已停用";
        }
        String host = LogSchema.str(rec.get("host")).trim();
        if (!host.isEmpty()) {
            return "主机「" + host + "」不在 hosts 台账";
        }
        if (!src.isEmpty()) {
            return "来源文件「" + src.substring(src.lastIndexOf('/') + 1) + "」无法映射到任何租户";
        }
        return "记录既无 host 也无 src_file，缺少判定归属所需的来源元数据";
    }

    public Set<String> knownTenants() {
        try {
            Set<String> out = new LinkedHashSet<>();
            for (Map<String, Object> r : db.query("SELECT code FROM tenants WHERE enabled")) {
                out.add(LogSchema.str(r.get("code")));
            }
            return out;
        } catch (RuntimeException ex) {
            log.warn("租户列表读取失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            return Set.of();
        }
    }

    private void audit(String action, Collector collector, String injected, String inferred,
                       String fin, Map<String, Object> rec) {
        try {
            db.exec("""
                    INSERT INTO ingest_security_audit
                        (collector_code, action, injected, inferred, final_tenant, host, src_file, sample)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    collector == null || collector.code() == null ? "" : collector.code(),
                    action,
                    LogSchema.truncate(injected, 128),
                    LogSchema.truncate(inferred, 128),
                    LogSchema.truncate(fin, 128),
                    LogSchema.truncate(LogSchema.str(rec.get("host")), 128),
                    LogSchema.truncate(LogSchema.str(rec.get("src_file")), 256),
                    LogSchema.truncate(Json.write(rec), 1000));
        } catch (RuntimeException ex) {
            log.warn("安全审计写入失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /** 采集器凭证：台账 key_hash 优先（sha256），环境变量凭证兼容但每次提示迁移。 */
    public Collector authorizeCollector(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        String digest = sha256(key.trim());
        try {
            List<Map<String, Object>> rows = db.query(
                    "SELECT code, name, tenant_allow FROM log_collectors WHERE key_hash=?", digest);
            if (!rows.isEmpty()) {
                Map<String, Object> row = rows.get(0);
                List<String> allow = new ArrayList<>();
                Object raw = row.get("tenant_allow");
                if (raw != null) {
                    for (Object o : Json.listOf(raw instanceof String s ? s : Json.write(raw))) {
                        allow.add(String.valueOf(o));
                    }
                }
                return new Collector(LogSchema.str(row.get("code")), LogSchema.str(row.get("name")), allow, false);
            }
        } catch (RuntimeException ex) {
            log.warn("采集器凭证台账查询失败，沿用环境变量凭证：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
        String legacyKeys = com.nari.ruilog.ingest.Env.get("INGEST_COLLECTOR_KEYS", "");
        for (String k : legacyKeys.split(",")) {
            if (!k.isBlank() && java.security.MessageDigest.isEqual(
                    k.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    key.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                log.warn("采集端仍在使用环境变量凭证（仅提示一次），请尽快迁移到采集器台账");
                return new Collector("env-legacy", "环境变量凭证", List.of(), true);
            }
        }
        return null;
    }

    public static String sha256(String text) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("SHA256 计算失败", ex);
        }
    }
}
