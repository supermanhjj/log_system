package com.nari.ruilog.system.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.common.util.TimeFmt;
import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.system.audit.AuditService;
import com.nari.ruilog.system.search.EsClient;
import com.nari.ruilog.system.security.SystemSecurity;
import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;
import com.nari.ruilog.system.storage.StorageService;
import com.nari.ruilog.system.storage.StorageService.IndexInfo;
import com.nari.ruilog.system.storage.StorageService.IndexState;

import jakarta.servlet.http.HttpServletRequest;

/** 日志空间：容量、存储配置、保留期影响预估、索引管理、租户配额。 */
@RestController
@RequestMapping("/storage")
public class StorageController {

    private final JdbcTemplate jdbc;
    private final SystemSecurity security;
    private final StorageService storage;
    private final EsClient es;
    private final AuditService audit;

    public StorageController(JdbcTemplate jdbc, SystemSecurity security, StorageService storage,
                             EsClient es, AuditService audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.storage = storage;
        this.es = es;
        this.audit = audit;
    }

    public record ConfigIn(Integer retainDays, Integer aggregateRetainDays, Integer rollThreshold,
                           String hotColdStrategy, Integer totalGB, Integer quotaGB) {
    }

    public record CleanIn(String mode) {
    }

    public record QuotaIn(Integer quotaGB) {
    }

    @GetMapping("/capacity")
    public Map<String, Object> capacity(
            @RequestParam(name = "range", defaultValue = "近 7 天") String rangeLabel,
            @RequestParam(defaultValue = "") String tenant,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        CurrentUser user = security.requireAny(authorization,
                new String[]{"storage", "view"}, new String[]{"overview", "view"});
        return storage.capacity(rangeLabel, tenant, user);
    }

    @GetMapping("/config")
    public Map<String, Object> getConfig(
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        security.require(authorization, "storage", "view");
        Map<String, Object> cfg = storage.readConfig();
        cfg.put("clickhouse", storage.clickhouseStatus(false));
        cfg.put("note", "平台总容量是配置值：按上云后实际分配给日志平台的空间填写，0 表示尚未配置；"
                + "各租户配额之和不得超过总容量。物理卷读数仅供参考，不参与容量计算。"
                + "保留天数是日志生命周期的唯一来源，清理动作只删除早于保留天数的日志。");
        return cfg;
    }

    @PutMapping("/config")
    public Map<String, Object> putConfig(
            @RequestBody ConfigIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "storage", "update");
        List<String> sets = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        Map<String, Object> chStatus = req.aggregateRetainDays() != null
                ? storage.clickhouseStatus(false) : null;

        if (req.retainDays() != null) {
            if (!StorageService.RETENTION_DAYS.contains(req.retainDays())) {
                throw BizException.badRequest("明细保留天数只能选 "
                        + joinDays() + " 天");
            }
            sets.add("retain_days=?");
            params.add(req.retainDays());
        }
        if (req.aggregateRetainDays() != null) {
            if (!StorageService.RETENTION_DAYS.contains(req.aggregateRetainDays())) {
                throw BizException.badRequest("聚合保留天数只能选 " + joinDays() + " 天");
            }
            if (chStatus != null && Boolean.TRUE.equals(chStatus.get("enabled"))) {
                sets.add("aggregate_retain_days=?");
                params.add(req.aggregateRetainDays());
            }
        }
        if (req.rollThreshold() != null) {
            if (req.rollThreshold() < 50 || req.rollThreshold() > 95) {
                throw BizException.badRequest("滚动阈值需在 50-95 之间");
            }
            sets.add("roll_threshold=?");
            params.add(req.rollThreshold());
        }
        if (req.hotColdStrategy() != null) {
            boolean known = StorageService.STRATEGIES.stream()
                    .anyMatch(s -> s.value().equals(req.hotColdStrategy()));
            if (!known) {
                throw BizException.badRequest("热/冷分级策略不存在");
            }
            sets.add("hot_cold_strategy=?");
            params.add(req.hotColdStrategy());
        }
        Integer newTotal = req.totalGB() != null ? req.totalGB() : req.quotaGB();
        if (newTotal != null) {
            if (newTotal < 0 || newTotal > 1048576) {
                throw BizException.badRequest("平台总容量需在 0-1048576 GB 之间（0 表示尚未配置）");
            }
            if (newTotal > 0) {
                int already = storage.allocatedGb(null);
                if (already > newTotal) {
                    List<String> detail = jdbc.query(
                            "SELECT tenant_code, quota_gb FROM tenant_quotas WHERE quota_gb > 0 ORDER BY tenant_code",
                            (rs, i) -> rs.getString("tenant_code") + " " + rs.getInt("quota_gb") + "GB");
                    throw BizException.badRequest("已分配给租户的配额合计 " + already + " GB（"
                            + String.join("、", detail) + "），超过新的平台总容量 " + newTotal
                            + " GB。请先下调租户配额再改总容量。");
                }
            }
            sets.add("quota_gb=?");
            params.add(newTotal);
        }
        if (sets.isEmpty()) {
            throw BizException.badRequest("没有需要更新的配置项");
        }

        // 先让存储引擎真正生效，再落库：反过来会出现「界面显示已改、实际没生效」
        Map<String, Object> applied = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        // 保留期和分级策略都落在同一份 ILM 策略里，任一项变化都要重新下发
        if (req.retainDays() != null || req.hotColdStrategy() != null) {
            Map<String, Object> current = storage.readConfig();
            int days = req.retainDays() != null ? req.retainDays()
                    : ((Number) current.get("retainDays")).intValue();
            String strategy = req.hotColdStrategy() != null ? req.hotColdStrategy()
                    : String.valueOf(current.get("hotColdStrategy"));
            try {
                applied.put("opensearch", storage.applyDetailRetention(days, strategy));
            } catch (Exception ex) {
                errors.add("Elasticsearch ILM: " + ex.getClass().getSimpleName() + ": "
                        + EsClient.truncate(String.valueOf(ex.getMessage()), 160));
            }
        }
        if (req.aggregateRetainDays() != null) {
            if (chStatus == null || !Boolean.TRUE.equals(chStatus.get("enabled"))) {
                applied.put("clickhouse", Map.of("skipped", true,
                        "reason", chStatus == null ? "聚合引擎未启用"
                                : String.valueOf(chStatus.get("reason"))));
            } else {
                try {
                    applied.put("clickhouse", storage.applyAggregateRetention(req.aggregateRetainDays()));
                } catch (Exception ex) {
                    errors.add("ClickHouse TTL: " + ex.getClass().getSimpleName() + ": "
                            + EsClient.truncate(String.valueOf(ex.getMessage()), 160));
                }
            }
        }
        if (!errors.isEmpty()) {
            throw new BizException(502, "保留期未能同步到存储引擎：" + String.join("；", errors));
        }

        sets.add("updated_at=now()");
        jdbc.update("UPDATE storage_config SET " + String.join(", ", sets) + " WHERE id=1",
                params.toArray());
        audit.write(user, "修改存储配置", "日志空间管理", "{}", UserController.clientIp(request));

        Map<String, Object> chApplied = cast(applied.get("clickhouse"));
        boolean skippedCh = chApplied != null && Boolean.TRUE.equals(chApplied.get("skipped"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("config", storage.readConfig());
        body.put("applied", applied);
        body.put("message", skippedCh
                ? "存储配置已保存；聚合保留未生效（" + chApplied.get("reason") + "）"
                : "存储配置已保存并生效");
        return body;
    }

    @GetMapping("/retention-impact")
    public Map<String, Object> retentionImpact(
            @RequestParam int days,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        security.require(authorization, "storage", "view");
        if (!StorageService.RETENTION_DAYS.contains(days)) {
            throw BizException.badRequest("保留天数只能选 " + joinDays() + " 天");
        }

        List<IndexInfo> hit = storage.fetchIndices("").stream()
                .filter(i -> i.ageDays() > days).toList();
        Map<String, Object> osInfo = new LinkedHashMap<>();
        osInfo.put("indexCount", hit.size());
        osInfo.put("docs", hit.stream().mapToLong(IndexInfo::docs).sum());
        osInfo.put("bytes", hit.stream().mapToLong(IndexInfo::bytes).sum());
        osInfo.put("indices", hit.stream().map(IndexInfo::name).limit(200).toList());

        Map<String, Object> chStatus = storage.clickhouseStatus(false);
        Map<String, Object> chInfo = new LinkedHashMap<>();
        if (!Boolean.TRUE.equals(chStatus.get("enabled"))) {
            chInfo.put("docs", null);
            chInfo.put("skipped", true);
            chInfo.put("reason", chStatus.get("reason"));
        } else {
            try {
                String text = storage.chCountOlderThan(days);
                long docs = 0;
                if (text != null && !text.isEmpty()) {
                    docs = Long.parseLong(text.split("\n")[0].trim());
                }
                chInfo.put("docs", docs);
            } catch (Exception ex) {
                chInfo.put("docs", null);
                chInfo.put("error", ex.getClass().getSimpleName() + ": "
                        + EsClient.truncate(String.valueOf(ex.getMessage()), 160));
            }
        }

        String warning = "将删除早于 " + days + " 天的全部明细索引，不可恢复。";
        warning += Boolean.TRUE.equals(chStatus.get("enabled"))
                ? "ClickHouse 聚合数据的实际删除在后续 merge 时发生，可能延后数十分钟。"
                : "当前未部署 ClickHouse，聚合数据不在本次删除范围内。";

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("days", days);
        body.put("opensearch", osInfo);
        body.put("clickhouse", chInfo);
        body.put("warning", warning);
        return body;
    }

    @GetMapping("/indexes")
    public Map<String, Object> listIndexes(
            @RequestParam(defaultValue = "") String tenant,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        CurrentUser user = security.require(authorization, "storage", "view");
        String scope = storage.scopeFor(user, tenant);
        Map<String, Object> cfg = storage.readConfig();
        boolean singleNode = ((Number) storage.clusterFs().get("nodes")).intValue() <= 1;

        List<Map<String, Object>> items = new ArrayList<>();
        for (IndexInfo ix : storage.fetchIndices(scope)) {
            IndexState state = storage.indexState(ix, cfg, singleNode);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", ix.name());
            m.put("docs", ix.docs());
            m.put("bytes", ix.bytes());
            m.put("sizeGB", StorageService.round(ix.bytes() / (double) StorageService.GB, 3));
            m.put("sizeText", StorageService.fmtBytes(ix.bytes()));
            m.put("health", ix.health());
            m.put("status", state.status());
            m.put("reason", state.reason());
            m.put("expired", state.expired());
            m.put("ageDays", ix.ageDays());
            m.put("createdAt", ix.createdAt());
            items.add(m);
        }

        Map<String, Map<String, Object>> summary = new LinkedHashMap<>();
        for (Map<String, Object> it : items) {
            String t = StorageService.indexTenant((String) it.get("name"));
            Map<String, Object> s = summary.computeIfAbsent(t, k -> {
                Map<String, Object> fresh = new LinkedHashMap<>();
                fresh.put("tenant", k);
                fresh.put("indexes", 0);
                fresh.put("docs", 0L);
                fresh.put("bytes", 0L);
                return fresh;
            });
            s.put("indexes", ((Number) s.get("indexes")).intValue() + 1);
            s.put("docs", ((Number) s.get("docs")).longValue() + ((Number) it.get("docs")).longValue());
            s.put("bytes", ((Number) s.get("bytes")).longValue() + ((Number) it.get("bytes")).longValue());
        }
        List<Map<String, Object>> summaryList = new ArrayList<>(summary.values());
        summaryList.sort((a, b) -> Long.compare(
                ((Number) b.get("bytes")).longValue(), ((Number) a.get("bytes")).longValue()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("total", items.size());
        body.put("scope", scope);
        body.put("summary", summaryList);
        return body;
    }

    @PostMapping("/indexes/{name}/clean")
    public Map<String, Object> cleanIndex(
            @PathVariable String name,
            @RequestBody(required = false) CleanIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "storage", "clean");
        String mode = req == null || req.mode() == null ? "purge" : req.mode();
        if (!StorageService.INDEX_NAME_RE.matcher(name).matches()) {
            throw BizException.badRequest("只允许对 logs-* 业务索引执行清理");
        }
        Map<String, IndexInfo> found = new LinkedHashMap<>();
        storage.fetchIndices("").forEach(i -> found.put(i.name(), i));
        IndexInfo ix = found.get(name);
        if (ix == null) {
            throw BizException.notFound("索引不存在");
        }
        String ip = UserController.clientIp(request);
        Map<String, Object> cfg = storage.readConfig();

        if ("drop".equals(mode)) {
            IndexState state = storage.indexState(ix, cfg,
                    ((Number) storage.clusterFs().get("nodes")).intValue() <= 1);
            if (!"cold".equals(state.status())) {
                throw BizException.badRequest("「" + name + "」当前状态为 " + state.status()
                        + "（" + state.reason() + "），只允许删除已转冷的索引");
            }
            try {
                es.delete("/" + name);
            } catch (Exception ex) {
                throw EsClient.unavailable(ex);
            }
            audit.write(user, "删除索引", name, "{}", ip);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("mode", "drop");
            body.put("deleted", 0);
            body.put("message", "已删除索引 " + name + "（释放 " + StorageService.fmtBytes(ix.bytes()) + "）");
            return body;
        }
        if (!"purge".equals(mode)) {
            throw BizException.badRequest("mode 仅支持 purge 或 drop");
        }

        int retainDays = ((Number) cfg.get("retainDays")).intValue();
        long deleted;
        try {
            var res = es.post("/" + name + "/_delete_by_query",
                    Map.of("query", Map.of("range", Map.of("@timestamp",
                            Map.of("lt", "now-" + retainDays + "d/d")))),
                    EsClient.params("refresh", "true", "conflicts", "proceed",
                            "request_timeout", "120"));
            deleted = res.path("deleted").asLong(0);
        } catch (Exception ex) {
            throw EsClient.unavailable(ex);
        }
        audit.write(user, "清理过期日志", name, "{}", ip);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("mode", "purge");
        body.put("deleted", deleted);
        body.put("retainDays", retainDays);
        body.put("message", deleted > 0
                ? "已清理 " + name + " 中 " + deleted + " 条早于保留期（" + retainDays + " 天）的日志"
                : name + " 中没有早于保留期（" + retainDays + " 天）的日志，无需清理");
        return body;
    }

    @GetMapping("/quotas")
    public Map<String, Object> listQuotas(
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        CurrentUser user = security.require(authorization, "storage", "view");
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT q.tenant_code, t.name, q.quota_gb, q.updated_at
                  FROM tenant_quotas q JOIN tenants t ON t.code = q.tenant_code
                 ORDER BY t.id
                """);
        if (!"platform_admin".equals(user.roleKey())) {
            rows = rows.stream()
                    .filter(r -> user.tenantCode().equals(r.get("tenant_code"))).toList();
        }

        Map<String, long[]> used = new LinkedHashMap<>();
        try {
            for (IndexInfo ix : storage.fetchIndices("")) {
                String code = StorageService.indexTenant(ix.name());
                if (code.isEmpty()) {
                    continue;
                }
                long[] cur = used.computeIfAbsent(code, k -> new long[]{0L, 0L});
                cur[0] += ix.bytes();
                cur[1] += ix.docs();
            }
        } catch (Exception ex) {
            // 索引统计不可用时按 0 显示，与租户列表口径一致
        }

        List<Map<String, Object>> items = new ArrayList<>();
        int allocated = 0;
        for (Map<String, Object> r : rows) {
            String code = (String) r.get("tenant_code");
            long[] u = used.getOrDefault(code, new long[]{0L, 0L});
            int quota = ((Number) r.get("quota_gb")).intValue();
            allocated += Math.max(quota, 0);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tenant", code);
            m.put("tenantName", r.get("name"));
            m.put("quotaGB", quota);
            m.put("usedBytes", u[0]);
            m.put("usedGB", StorageService.round(u[0] / (double) StorageService.GB, 3));
            m.put("usedText", StorageService.fmtBytes(u[0]));
            m.put("docs", u[1]);
            m.put("limited", quota > 0);
            m.put("occupancy", quota > 0
                    ? StorageService.round(u[0] / (quota * (double) StorageService.GB) * 100, 2) : null);
            m.put("updatedAt", TimeFmt.cst(r.get("updated_at")));
            items.add(m);
        }
        int totalGb = ((Number) storage.readConfig().get("totalGB")).intValue();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("totalGB", totalGb);
        body.put("allocatedGB", allocated);
        body.put("availableGB", totalGb > 0 ? Math.max(totalGb - allocated, 0) : null);
        body.put("overAllocated", totalGb > 0 && allocated > totalGb);
        body.put("note", (totalGb > 0
                ? "平台总容量 " + totalGb + " GB，已分配 " + allocated + " GB，剩余可分配 "
                + Math.max(totalGb - allocated, 0) + " GB。"
                : "平台总容量尚未配置，已分配 " + allocated + " GB。请先到「存储配置」设置总容量。")
                + "配额为 0 表示不设上限（不参与分配统计）；已用容量来自该租户索引的真实 store.size。");
        return body;
    }

    @PutMapping("/quotas/{tenant}")
    public Map<String, Object> putQuota(
            @PathVariable String tenant,
            @RequestBody QuotaIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "storage", "update");
        int quota = req.quotaGB() == null ? 0 : req.quotaGB();
        if (quota < 0) {
            throw BizException.badRequest("配额不能为负数（0 表示不设上限）");
        }
        List<Integer> exists = jdbc.queryForList(
                "SELECT 1 FROM tenants WHERE code=?", Integer.class, tenant);
        if (exists.isEmpty()) {
            throw BizException.notFound("租户不存在");
        }
        if (!"platform_admin".equals(user.roleKey()) && !tenant.equals(user.tenantCode())) {
            throw BizException.forbidden("只能调整本租户的日志配额");
        }
        int totalGb = ((Number) storage.readConfig().get("totalGB")).intValue();
        if (totalGb > 0) {
            int others = storage.allocatedGb(tenant);
            if (others + quota > totalGb) {
                throw BizException.badRequest("其他租户已分配 " + others + " GB，本租户设 " + quota
                        + " GB 后将达 " + (others + quota) + " GB，超过平台总容量 " + totalGb
                        + " GB（剩余可分配 " + Math.max(totalGb - others, 0) + " GB）。");
            }
        }
        jdbc.update("""
                INSERT INTO tenant_quotas (tenant_code, quota_gb, updated_at)
                VALUES (?, ?, now())
                ON CONFLICT (tenant_code) DO UPDATE
                  SET quota_gb = EXCLUDED.quota_gb, updated_at = now()
                """, tenant, quota);
        audit.write(user, "修改租户配额", tenant, "{\"quotaGB\":" + quota + "}",
                UserController.clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("tenant", tenant);
        body.put("quotaGB", quota);
        body.put("message", tenant + " 的日志配额已更新为 " + (quota > 0 ? quota + " GB" : "不设上限"));
        return body;
    }

    private static String joinDays() {
        return String.join("/", StorageService.RETENTION_DAYS.stream()
                .map(String::valueOf).toList());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }
}
