package com.nari.ruilog.system.storage;

import com.nari.ruilog.common.config.Config;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.nari.ruilog.common.util.TimeFmt;
import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.system.search.EsClient;
import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;

/**
 * 日志空间管理：容量概览、存储配置、索引管理、租户配额。
 *
 * 数据来源全部真实：ES `_cat/indices` 的 store.size / docs.count、`_cluster/stats` 的物理卷读数、
 * PostgreSQL 的 storage_config / tenant_quotas / storage_snapshots。口径与 Python 版逐条对齐：
 * 平台总容量是「配置值」，绝不用节点磁盘读数反推。
 */
@Service
public class StorageService {

    private static final Logger log = LoggerFactory.getLogger(StorageService.class);

    public static final long GB = 1024L * 1024 * 1024;
    public static final long MB = 1024L * 1024;
    private static final ZoneId CST = ZoneId.of("Asia/Shanghai");

    public static final Pattern INDEX_NAME_RE =
            Pattern.compile("^logs-[A-Za-z0-9_-]+(-\\d{4}\\.\\d{2}\\.\\d{2})?$");

    public static final List<Integer> RETENTION_DAYS =
            List.of(1, 2, 3, 4, 5, 7, 14, 30, 60, 90, 180);

    public record Strategy(String value, String label, int hotDays) {
    }

    // 分级策略就是 ILM 的开关：选「关闭」只按保留期删除，选其他档位按窗口配分层。
    public static final List<Strategy> STRATEGIES = List.of(
            new Strategy(IlmPolicy.STRATEGY_HOT_7D, "热数据 7 天 / 冷数据归档", 7),
            new Strategy(IlmPolicy.STRATEGY_HOT_30D, "热数据 30 天 / 冷数据归档", 30),
            new Strategy(IlmPolicy.STRATEGY_ALL_HOT, "全量热存储（不迁移）", 0),
            new Strategy(IlmPolicy.STRATEGY_OFF, "关闭（不分层，仅按保留期删除）", 0));

    private static final Map<String, Integer> HOT_DAYS = Map.of(
            IlmPolicy.STRATEGY_HOT_7D, 7, IlmPolicy.STRATEGY_HOT_30D, 30,
            IlmPolicy.STRATEGY_ALL_HOT, 0, IlmPolicy.STRATEGY_OFF, 0);

    private static final Map<String, Integer> RANGES = Map.of(
            "近 7 天", 7, "近 30 天", 30, "近 90 天", 90);

    private static final String DETAIL_INDEX_PATTERN = "logs-*-*";

    public record IndexInfo(String name, long docs, long bytes, String health,
                            String createdAt, int ageDays, OffsetDateTime created) {
    }

    private final JdbcTemplate jdbc;
    private final EsClient es;
    private final String aggEngine;
    private final boolean chActive;

    private volatile Map<String, Object> chStatusCache;
    private volatile long chStatusAt;

    public StorageService(JdbcTemplate jdbc, EsClient es) {
        this.jdbc = jdbc;
        this.es = es;
        String engine = Config.get("AGG_ENGINE");
        this.aggEngine = engine == null || engine.trim().isEmpty() ? "os" : engine.trim().toLowerCase();
        this.chActive = "ch".equals(this.aggEngine);
    }

    // ------------------------------------------------------------------ 索引

    /** 从索引名反解租户：支持 logs-<tenant>-YYYY.MM.DD 与旧格式 logs-<tenant>。 */
    public static String indexTenant(String name) {
        if (name == null || !name.startsWith("logs-")) {
            return "";
        }
        String tail = name.substring("logs-".length());
        if (tail.endsWith("-write")) {
            tail = tail.substring(0, tail.length() - "-write".length());
        }
        if (tail.length() > 11
                && tail.charAt(tail.length() - 11) == '-'
                && tail.charAt(tail.length() - 6) == '.'
                && tail.charAt(tail.length() - 3) == '.') {
            return tail.substring(0, tail.length() - 11);
        }
        return tail;
    }

    /** 读取 logs-* 索引真实统计；tenant 为空或 all 时不按租户过滤。 */
    public List<IndexInfo> fetchIndices(String tenant) {
        JsonNode rows;
        try {
            rows = es.get("/_cat/indices", EsClient.params(
                    "format", "json", "bytes", "b",
                    "h", "index,health,status,docs.count,store.size,creation.date"));
        } catch (Exception ex) {
            throw EsClient.unavailable(ex);
        }
        ZonedDateTime now = ZonedDateTime.now(CST);
        List<IndexInfo> out = new ArrayList<>();
        for (JsonNode r : rows) {
            String name = r.path("index").asText("");
            if (!name.startsWith("logs-")) {
                continue;
            }
            if (tenant != null && !tenant.isEmpty() && !"all".equals(tenant)
                    && !indexTenant(name).equals(tenant)) {
                continue;
            }
            long createdMs = r.path("creation.date").asLong(0);
            OffsetDateTime created = createdMs > 0
                    ? OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(createdMs), CST) : null;
            int ageDays = created == null ? 0
                    : (int) java.time.temporal.ChronoUnit.DAYS.between(
                            created.atZoneSameInstant(CST).toLocalDate(), now.toLocalDate());
            out.add(new IndexInfo(name, r.path("docs.count").asLong(0), r.path("store.size").asLong(0),
                    r.path("health").asText(""), TimeFmt.cst(created), ageDays, created));
        }
        out.sort(Comparator.comparing(IndexInfo::name));
        return out;
    }

    /** 按租户汇总 logs-<code> 的真实体积与文档数；取不到时返回空，不编造。 */
    public Map<String, long[]> tenantIndexStats() {
        Map<String, long[]> stats = new LinkedHashMap<>();
        try {
            for (IndexInfo ix : fetchIndices("")) {
                String code = indexTenant(ix.name());
                if (code.isEmpty()) {
                    continue;
                }
                long[] cur = stats.computeIfAbsent(code, k -> new long[]{0L, 0L});
                cur[0] += ix.bytes();
                cur[1] += ix.docs();
            }
        } catch (Exception ex) {
            log.warn("租户索引统计读取失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            return Map.of();
        }
        return stats;
    }

    public Map<String, Object> clusterFs() {
        JsonNode stats;
        try {
            stats = es.get("/_cluster/stats", EsClient.params("filter_path", "nodes.fs,nodes.count"));
        } catch (Exception ex) {
            throw EsClient.unavailable(ex);
        }
        JsonNode nodes = stats.path("nodes");
        JsonNode fs = nodes.path("fs");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", fs.path("total_in_bytes").asLong(0));
        out.put("available", fs.path("available_in_bytes").asLong(0));
        out.put("free", fs.path("free_in_bytes").asLong(0));
        long count = nodes.path("count").path("total").asLong(1);
        out.put("nodes", count <= 0 ? 1 : (int) count);
        return out;
    }

    /** 自适应单位，避免 19 MB 显示成「0.02 GB」。 */
    public static String fmtBytes(long n) {
        double v = n;
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        for (int i = 0; i < units.length; i++) {
            if (v < 1024 || i == units.length - 1) {
                return (i <= 1) ? String.format("%.0f %s", v, units[i])
                        : String.format("%.2f %s", v, units[i]);
            }
            v /= 1024;
        }
        return String.format("%.2f TB", v);
    }

    /** 按天统计日志文档数（容量趋势推算用）。 */
    public List<Map<String, Object>> dayHistogram(String scope, int days) {
        String index = (scope == null || scope.isEmpty() || "all".equals(scope))
                ? "logs-*" : "logs-" + scope;
        Map<String, Object> range = Map.of("@timestamp", Map.of(
                "gte", "now-" + days + "d/d", "lte", "now"));
        Map<String, Object> body = Map.of(
                "size", 0,
                "query", Map.of("range", range),
                "aggs", Map.of("by_day", Map.of("date_histogram", Map.of(
                        "field", "@timestamp",
                        "calendar_interval", "day",
                        "time_zone", "+08:00",
                        "format", "MM-dd"))));
        JsonNode res;
        try {
            res = es.post("/" + index + "/_search", body, null);
        } catch (Exception ex) {
            throw EsClient.unavailable(ex);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode b : res.path("aggregations").path("by_day").path("buckets")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("t", b.path("key_as_string").asText(""));
            m.put("docs", b.path("doc_count").asLong(0));
            out.add(m);
        }
        return out;
    }

    // ------------------------------------------------------------------ 配置

    public Map<String, Object> readConfig() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM storage_config WHERE id=1");
        if (rows.isEmpty()) {
            jdbc.update("INSERT INTO storage_config (id) VALUES (1) ON CONFLICT (id) DO NOTHING");
            rows = jdbc.queryForList("SELECT * FROM storage_config WHERE id=1");
        }
        Map<String, Object> r = rows.get(0);
        int totalGb = ((Number) r.get("quota_gb")).intValue();
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("retainDays", ((Number) r.get("retain_days")).intValue());
        Object agg = r.get("aggregate_retain_days");
        cfg.put("aggregateRetainDays", agg == null
                ? ((Number) r.get("retain_days")).intValue() : ((Number) agg).intValue());
        cfg.put("rollThreshold", ((Number) r.get("roll_threshold")).intValue());
        cfg.put("hotColdStrategy", r.get("hot_cold_strategy"));
        cfg.put("totalGB", totalGb);
        cfg.put("quotaGB", totalGb);
        cfg.put("strategies", STRATEGIES.stream()
                .map(s -> Map.of("value", s.value(), "label", s.label())).toList());
        int retainDays = ((Number) r.get("retain_days")).intValue();
        IlmPolicy.Plan plan = IlmPolicy.planFor(String.valueOf(r.get("hot_cold_strategy")), retainDays);
        Map<String, Object> tiering = new LinkedHashMap<>();
        tiering.put("enabled", plan.tiering());
        tiering.put("strategy", plan.strategy());
        tiering.put("warmDays", plan.warmDays() > 0 ? plan.warmDays() : null);
        tiering.put("coldDays", plan.coldDays());
        cfg.put("tiering", tiering);
        cfg.put("retentionOptions", RETENTION_DAYS);
        cfg.put("updatedAt", TimeFmt.cst(r.get("updated_at")));
        return cfg;
    }

    public int allocatedGb(String excludeTenant) {
        return jdbc.query("SELECT tenant_code, quota_gb FROM tenant_quotas", (rs, i) -> {
            String code = rs.getString("tenant_code");
            int quota = rs.getInt("quota_gb");
            return (excludeTenant != null && excludeTenant.equals(code)) ? 0 : Math.max(quota, 0);
        }).stream().mapToInt(Integer::intValue).sum();
    }

    public Optional<Map<String, Object>> tenantQuota(String code) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT q.quota_gb, t.name FROM tenant_quotas q
                  JOIN tenants t ON t.code = q.tenant_code WHERE q.tenant_code = ?
                """, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", rs.getString("name"));
            m.put("quotaGB", rs.getInt("quota_gb"));
            return m;
        }, code);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 非平台管理员一律锁定本租户，防止 tenant=all 越权。 */
    public String scopeFor(CurrentUser user, String tenant) {
        if (!"platform_admin".equals(user.roleKey())) {
            return user.tenantCode();
        }
        String t = tenant == null ? "" : tenant.trim();
        return t.isEmpty() ? "all" : t;
    }

    public void recordSnapshot(String scope, long usedBytes, long docs, int indexCount) {
        try {
            jdbc.update("""
                    INSERT INTO storage_snapshots (snap_date, scope, used_bytes, doc_count, index_count)
                    VALUES (CURRENT_DATE, ?, ?, ?, ?)
                    ON CONFLICT (snap_date, scope) DO UPDATE
                      SET used_bytes = EXCLUDED.used_bytes,
                          doc_count = EXCLUDED.doc_count,
                          index_count = EXCLUDED.index_count
                    """, scope, usedBytes, docs, indexCount);
        } catch (Exception ex) {
            log.warn("存储用量快照写入失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ 容量

    public Map<String, Object> capacity(String rangeLabel, String tenant, CurrentUser user) {
        String scope = scopeFor(user, tenant);
        int days = RANGES.getOrDefault(rangeLabel == null ? "" : rangeLabel, 7);

        List<IndexInfo> indexes = fetchIndices(scope);
        Map<String, Object> fs = clusterFs();
        Map<String, Object> cfg = readConfig();

        long logBytes = indexes.stream().mapToLong(IndexInfo::bytes).sum();
        long logDocs = indexes.stream().mapToLong(IndexInfo::docs).sum();

        long capGb;
        String capBasis;
        String capLabel;
        boolean unlimited = false;
        String capSource;
        if ("all".equals(scope)) {
            capBasis = "platform";
            capLabel = "平台总容量";
            capGb = ((Number) cfg.get("totalGB")).longValue();
            capSource = capGb > 0
                    ? "平台总容量 " + capGb + " GB 为配置值（上云后按实际获批空间填写）"
                    : "平台总容量尚未配置（请到「存储配置」填写）";
        } else {
            Optional<Map<String, Object>> tq = tenantQuota(scope);
            capGb = tq.map(m -> ((Number) m.get("quotaGB")).longValue()).orElse(0L);
            String tqName = tq.map(m -> (String) m.get("name")).orElse(scope);
            capBasis = "tenant";
            capLabel = "租户「" + tqName + "」配额";
            unlimited = capGb == 0;
            capSource = capGb > 0
                    ? "租户「" + tqName + "」配额 " + capGb + " GB（在「租户配额」中分配）"
                    : "租户「" + tqName + "」未设配额（配额 0 表示不设上限）";
        }

        boolean configured = capGb > 0;
        String scopeLabel = "all".equals(scope) ? "全部租户" : "租户 " + scope;
        long totalBytes;
        long availBytes;
        double occupancy;
        String basis;
        String note;
        if (configured) {
            totalBytes = capGb * GB;
            availBytes = Math.max(totalBytes - logBytes, 0);
            basis = "configured";
            occupancy = round(logBytes * 100.0 / totalBytes, 1);
            note = "当前口径为" + capLabel + "：" + capSource + "。「" + scopeLabel
                    + "」日志索引实际占用 " + fmtBytes(logBytes) + "，按此口径计算可用空间与占用率。"
                    + "物理卷 " + fmtBytes(((Number) fs.get("total")).longValue())
                    + "（可用 " + fmtBytes(((Number) fs.get("available")).longValue())
                    + "）仅为底层磁盘参考，不参与容量计算。";
        } else {
            totalBytes = 0;
            availBytes = 0;
            basis = "unconfigured";
            occupancy = 0.0;
            if (unlimited) {
                note = "当前口径为" + capLabel + "：" + capSource + "，因此可用空间与占用率不适用；「"
                        + scopeLabel + "」日志索引实际占用 " + fmtBytes(logBytes) + "。";
            } else {
                note = "当前口径为" + capLabel + "：" + capSource + "，无法计算可用空间与占用率。「"
                        + scopeLabel + "」日志索引实际占用 " + fmtBytes(logBytes) + "；物理卷 "
                        + fmtBytes(((Number) fs.get("total")).longValue())
                        + "（可用 " + fmtBytes(((Number) fs.get("available")).longValue())
                        + "）仅为底层磁盘参考。";
            }
        }

        recordSnapshot(scope, logBytes, logDocs, indexes.size());
        Map<String, Object> trend = buildTrend(scope, days, logBytes, logDocs);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("total", round(totalBytes / (double) GB, 2));
        body.put("used", round(logBytes / (double) GB, 3));
        body.put("available", round(availBytes / (double) GB, 2));
        body.put("occupancy", String.valueOf(occupancy));
        body.put("unit", "GB");
        body.put("configured", configured);
        body.put("totalText", configured ? capGb + " GB" : (unlimited ? "不设上限" : "未配置"));
        body.put("usedText", fmtBytes(logBytes));
        body.put("availableText", configured ? fmtBytes(availBytes) : "—");
        body.put("basis", basis);
        body.put("capBasis", capBasis);
        body.put("capLabel", capLabel);
        body.put("unlimited", unlimited);
        body.put("totalSourceGB", ((Number) cfg.get("totalGB")).longValue());
        body.put("totalGB", capGb);
        body.put("quotaGB", capGb);
        body.put("quotaLimited", configured);
        body.put("logBytes", logBytes);
        body.put("logText", fmtBytes(logBytes));
        body.put("docs", logDocs);
        body.put("indexCount", indexes.size());
        body.put("physical", Map.of(
                "totalBytes", fs.get("total"),
                "availableBytes", fs.get("available"),
                "totalText", fmtBytes(((Number) fs.get("total")).longValue()),
                "availableText", fmtBytes(((Number) fs.get("available")).longValue())));
        body.put("scope", scope);
        body.put("rangeLabel", rangeLabel);
        body.put("trend", trend);
        body.put("updatedAt", TimeFmt.cst(OffsetDateTime.now(CST)));
        body.put("note", note);
        return body;
    }

    private Map<String, Object> buildTrend(String scope, int days, long usedBytes, long docs) {
        long div = usedBytes >= GB ? GB : MB;
        String unit = usedBytes >= GB ? "GB" : "MB";
        ZonedDateTime today = ZonedDateTime.now(CST);
        java.time.LocalDate start = today.toLocalDate().minusDays(days - 1);

        List<Map<String, Object>> snaps = jdbc.query(
                "SELECT snap_date, used_bytes FROM storage_snapshots WHERE scope=? AND snap_date >= ? ORDER BY snap_date",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("snap_date", rs.getDate("snap_date").toLocalDate());
                    m.put("used_bytes", rs.getLong("used_bytes"));
                    return m;
                }, scope, start);

        Map<String, Object> out = new LinkedHashMap<>();
        if (snaps.size() >= 2) {
            out.put("unit", unit);
            out.put("source", "snapshot");
            out.put("points", snaps.stream().map(s -> Map.of(
                    "t", ((java.time.LocalDate) s.get("snap_date"))
                            .format(DateTimeFormatter.ofPattern("MM-dd")),
                    "v", round(((Number) s.get("used_bytes")).doubleValue() / div, 2))).toList());
            out.put("note", "近 " + days + " 天的每日实测快照（索引实际占用）");
            return out;
        }

        List<Map<String, Object>> buckets = dayHistogram(scope, days);
        if (buckets.isEmpty() || docs == 0) {
            out.put("unit", unit);
            out.put("source", "estimated");
            out.put("points", List.of());
            out.put("note", "暂无足够数据绘制趋势（索引内没有日志或快照不足）");
            return out;
        }
        long inRange = buckets.stream().mapToLong(b -> ((Number) b.get("docs")).longValue()).sum();
        long cum = Math.max(docs - inRange, 0);
        List<Map<String, Object>> points = new ArrayList<>();
        for (Map<String, Object> b : buckets) {
            cum += ((Number) b.get("docs")).longValue();
            points.add(Map.of("t", b.get("t"),
                    "v", round(usedBytes * ((double) cum / docs) / div, 2)));
        }
        out.put("unit", unit);
        out.put("source", "estimated");
        out.put("points", points);
        out.put("note", "按近 " + days + " 天真实日志量分布反推（每日快照满 2 天后自动切换为实测）");
        return out;
    }

    // ------------------------------------------------------------------ 保留期（ILM）

    private Map<String, Object> ilmPolicyBody(int detailDays, String strategy) {
        return IlmPolicy.build(IlmPolicy.optionsFor(strategy, detailDays));
    }

    private int bindDetailRetention() {
        try {
            es.put("/" + DETAIL_INDEX_PATTERN + "/_settings",
                    Map.of("index", Map.of("lifecycle", Map.of("name", EsClient.DETAIL_RETENTION_POLICY))));
        } catch (Exception ex) {
            throw EsClient.unavailable(ex);
        }
        JsonNode rows;
        try {
            rows = es.get("/_cat/indices/" + DETAIL_INDEX_PATTERN,
                    EsClient.params("format", "json", "h", "index"));
        } catch (Exception ex) {
            throw EsClient.unavailable(ex);
        }
        return rows.size();
    }

    public Map<String, Object> applyDetailRetention(int detailDays, String strategy) {
        IlmPolicy.Plan plan = IlmPolicy.planFor(strategy, detailDays);
        try {
            es.put("/_ilm/policy/" + EsClient.DETAIL_RETENTION_POLICY,
                    ilmPolicyBody(detailDays, strategy));
        } catch (Exception ex) {
            throw EsClient.unavailable(ex);
        }
        int bound = bindDetailRetention();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("policy", EsClient.DETAIL_RETENTION_POLICY);
        out.put("engine", "elasticsearch");
        out.put("deleteAfterDays", detailDays);
        out.put("mechanism", "ILM");
        out.put("strategy", plan.strategy());
        out.put("tiering", plan.tiering());
        out.put("warmDays", plan.warmDays() > 0 ? plan.warmDays() : null);
        out.put("coldDays", plan.coldDays());
        out.put("boundIndices", bound);
        return out;
    }

    // ------------------------------------------------------------------ ClickHouse（可选聚合引擎）

    private String chQuery(String sql, int timeoutSeconds) {
        String host = envOr("CLICKHOUSE_HOST", "clickhouse");
        int port = Integer.parseInt(envOr("CLICKHOUSE_HTTP_PORT", "8123"));
        String user = envOr("CLICKHOUSE_USER", "ruilog");
        String password = envOr("CLICKHOUSE_PASSWORD", "ruilogpass");
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://" + host + ":" + port + "/"))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(sql, StandardCharsets.UTF_8));
        if (!user.isEmpty()) {
            builder.header("X-ClickHouse-User", user);
            builder.header("X-ClickHouse-Key", password);
        }
        try {
            HttpResponse<String> resp = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(Math.min(5, timeoutSeconds))).build()
                    .send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 400) {
                throw new IllegalStateException("ClickHouse HTTP " + resp.statusCode()
                        + ": " + EsClient.truncate(resp.body(), 300));
            }
            return resp.body() == null ? "" : resp.body().trim();
        } catch (Exception ex) {
            throw new IllegalStateException(ex.getMessage(), ex);
        }
    }

    private static String envOr(String name, String def) {
        return Config.get(name, def);
    }

    public Map<String, Object> clickhouseStatus(boolean force) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!chActive) {
            out.put("enabled", false);
            out.put("engine", "none");
            out.put("aggEngine", aggEngine);
            out.put("reason", "未启用聚合引擎（AGG_ENGINE=" + aggEngine + "），聚合保留不适用");
            return out;
        }
        long now = System.currentTimeMillis();
        Map<String, Object> cached = chStatusCache;
        if (!force && cached != null && now - chStatusAt < 30_000) {
            return cached;
        }
        try {
            chQuery("SELECT 1", 2);
            out.put("enabled", true);
            out.put("engine", "clickhouse");
            out.put("aggEngine", aggEngine);
            out.put("reason", "");
        } catch (Exception ex) {
            out.put("enabled", false);
            out.put("engine", "clickhouse");
            out.put("aggEngine", aggEngine);
            out.put("reason", "AGG_ENGINE=ch，但 ClickHouse 不可用：" + ex.getClass().getSimpleName()
                    + ": " + EsClient.truncate(String.valueOf(ex.getMessage()), 120));
        }
        chStatusCache = out;
        chStatusAt = now;
        return out;
    }

    /** 聚合引擎里早于 days 天的文档数（ts 是 UTC，必须换 epoch 再比，避免偏 8 小时）。 */
    public String chCountOlderThan(int days) {
        return chQuery("SELECT count() FROM ruilog.logs WHERE ts < toDateTime64(toUnixTimestamp(now()) - "
                + days + " * 86400, 3, 'UTC')", 60);
    }

    public Map<String, Object> applyAggregateRetention(int days) {
        chQuery("ALTER TABLE ruilog.logs MODIFY TTL toDateTime(ts) + INTERVAL " + days + " DAY DELETE", 30);
        chQuery("ALTER TABLE ruilog.logs_minute_agg MODIFY TTL minute + INTERVAL " + days + " DAY DELETE", 30);
        return Map.of("tables", List.of("ruilog.logs", "ruilog.logs_minute_agg"), "days", days);
    }

    // ------------------------------------------------------------------ 索引状态

    public record IndexState(String status, String reason, boolean expired) {
    }

    public IndexState indexState(IndexInfo ix, Map<String, Object> cfg, boolean singleNode) {
        int hotDays = HOT_DAYS.getOrDefault(String.valueOf(cfg.get("hotColdStrategy")), 7);
        int retainDays = ((Number) cfg.get("retainDays")).intValue();
        boolean expired = ix.ageDays() > retainDays;
        if (expired) {
            return new IndexState("warning",
                    "已存在 " + ix.ageDays() + " 天，超出保留期 " + retainDays + " 天，建议清理", true);
        }
        long quotaGb = ((Number) cfg.get("quotaGB")).longValue();
        int roll = ((Number) cfg.get("rollThreshold")).intValue();
        if (quotaGb > 0 && ix.bytes() > quotaGb * GB * roll / 100.0) {
            return new IndexState("warning", "体积超过配额的 " + roll + "%，建议滚动新索引", false);
        }
        if (hotDays > 0 && ix.ageDays() > hotDays) {
            return new IndexState("cold", "超出热数据窗口 " + hotDays + " 天，已转冷存储", false);
        }
        if ("red".equals(ix.health())) {
            return new IndexState("warning", "索引健康度 red，存在未分配的主分片", false);
        }
        if ("yellow".equals(ix.health()) && !singleNode) {
            return new IndexState("warning", "索引健康度 yellow，副本未分配", false);
        }
        if ("green".equals(ix.health())) {
            return new IndexState("healthy", "正常", false);
        }
        return new IndexState("healthy",
                "单节点部署，副本未分配（health=" + ix.health() + "，属预期）", false);
    }

    // ------------------------------------------------------------------ 租户索引生命周期

    private static String utcIndexDate() {
        return ZonedDateTime.now(ZoneId.of("UTC")).format(DateTimeFormatter.ofPattern("yyyy.MM.dd"));
    }

    /** 开通租户：建当天索引 + 读写别名；已存在则幂等跳过。失败返回 false 不阻塞登记。 */
    public boolean ensureTenantIndex(String code) {
        String date = utcIndexDate();
        String idx = "logs-" + code + "-" + date;
        String wa = "logs-" + code + "-write";
        String ra = "logs-" + code;
        try {
            if (!es.exists("/" + idx)) {
                try {
                    es.put("/" + idx, Map.of("settings",
                            Map.of("index", Map.of("lifecycle", Map.of("name", EsClient.DETAIL_RETENTION_POLICY)))));
                } catch (EsClient.SearchError ex) {
                    if (!String.valueOf(ex.getMessage()).toLowerCase().contains("resource_already_exists")) {
                        throw ex;
                    }
                }
            }
            JsonNode old = null;
            try {
                old = es.get("/_alias/" + wa, null);
            } catch (EsClient.SearchError ex) {
                if (ex.status() != 404) {
                    throw ex;
                }
            }
            List<Map<String, Object>> actions = new ArrayList<>();
            actions.add(Map.of("add", Map.of("index", idx, "alias", wa)));
            actions.add(Map.of("add", Map.of("index", idx, "alias", ra)));
            if (old != null) {
                old.fieldNames().forEachRemaining(oldIdx -> {
                    if (!oldIdx.equals(idx)) {
                        actions.add(Map.of("remove", Map.of("index", oldIdx, "alias", wa)));
                    }
                });
            }
            es.post("/_aliases", Map.of("actions", actions), null);
            return true;
        } catch (Exception ex) {
            log.warn("租户 {} 索引创建失败：{}: {}", code, ex.getClass().getSimpleName(), ex.getMessage());
            return false;
        }
    }

    /** 跨天维护：为每个启用租户建当天索引并切写别名。 */
    public Map<String, Object> ensureAllTenantIndices() {
        List<String> codes = jdbc.queryForList("SELECT code FROM tenants WHERE enabled", String.class);
        int ok = 0;
        for (String code : codes) {
            if (ensureTenantIndex(code)) {
                ok++;
            }
        }
        return Map.of("total", codes.size(), "ok", ok);
    }

    /** 注销租户：删除该租户全部日期索引（别名随索引一并消失）。 */
    public boolean dropTenantIndex(String code) {
        try {
            JsonNode found = null;
            try {
                found = es.get("/logs-" + code + "-*", null);
            } catch (EsClient.SearchError ex) {
                if (ex.status() != 404) {
                    throw ex;
                }
            }
            if (found == null) {
                return true;
            }
            List<String> names = new ArrayList<>();
            found.fieldNames().forEachRemaining(n -> {
                if (!n.endsWith("-write")) {
                    names.add(n);
                }
            });
            if (!names.isEmpty()) {
                es.delete("/" + String.join(",", names));
            }
            return true;
        } catch (Exception ex) {
            log.warn("租户 {} 索引删除失败：{}: {}", code, ex.getClass().getSimpleName(), ex.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------------ 工具

    public static double round(double value, int scale) {
        double factor = Math.pow(10, scale);
        return Math.round(value * factor) / factor;
    }

    public JdbcTemplate jdbc() {
        return jdbc;
    }
}
