package com.nari.ruilog.ingest.source;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.db.IngestDb;
import com.nari.ruilog.ingest.es.EsClient;
import com.nari.ruilog.ingest.mq.MqRouter;
import com.nari.ruilog.ingest.pipeline.PipelineStore;
import com.nari.ruilog.common.util.SourceHealthPolicy;
import com.nari.ruilog.ingest.schema.LogSchema;
import com.nari.ruilog.ingest.util.Json;
import com.nari.ruilog.ingest.util.Times;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/**
 * 数据源事实层 + 配置层合并（Python main.py 中的 discover / derive_status / merge_sources）。
 *
 * <p>事实层是 Elasticsearch 里真实出现的来源（terms 聚合自动发现）；
 * 配置层是 PostgreSQL 里人工补的元数据（接入类型、接收地址、静默阈值…）。
 * 状态完全由真实数据推导，人工覆盖单独标注 manual=true。
 */
@Component
public class SourceService {

    private static final Logger log = LoggerFactory.getLogger(SourceService.class);

    /** 平台时间口径统一按国内时区切小时，同时段基线必须和展示的"同一小时"一致。 */
    private static final ZoneId CST = ZoneId.of("Asia/Shanghai");

    public static final List<String> INGEST_TYPES = List.of("Agent", "Syslog", "HTTP", "Kafka", "自定义");

    public static final Map<String, List<String>> ROLE_CANDIDATES = new LinkedHashMap<>();

    static {
        ROLE_CANDIDATES.put("source", List.of("source", "service", "service_name", "app", "app_name",
                "logger", "component", "system", "log_source", "appid", "app_id"));
        ROLE_CANDIDATES.put("time", List.of("@timestamp", "timestamp", "time", "ts", "event_time",
                "log_time", "datetime"));
        ROLE_CANDIDATES.put("level", List.of("level", "severity", "log_level", "loglevel", "logLevel"));
        ROLE_CANDIDATES.put("host", List.of("host", "hostname", "host_name", "node", "instance", "hostip"));
        ROLE_CANDIDATES.put("tenant", List.of("tenant_id", "tenant", "tenantId", "namespace", "org_id", "project"));
        ROLE_CANDIDATES.put("message", List.of("message", "msg", "content", "log", "body", "raw"));
    }

    private static final Set<String> TEXT_TYPES =
            Set.of("text", "match_only_text", "wildcard", "keyword");

    public static final Map<String, Object> DEFAULT_SETTINGS = new LinkedHashMap<>();

    static {
        DEFAULT_SETTINGS.put("source_field", "");
        DEFAULT_SETTINGS.put("time_field", "");
        DEFAULT_SETTINGS.put("level_field", "");
        DEFAULT_SETTINGS.put("host_field", "");
        DEFAULT_SETTINGS.put("tenant_field", "");
        DEFAULT_SETTINGS.put("message_field", "");
        DEFAULT_SETTINGS.put("silence_warn_min", 15);
        DEFAULT_SETTINGS.put("silence_offline_min", 120);
        DEFAULT_SETTINGS.put("discovery_enabled", true);
        DEFAULT_SETTINGS.put("discovery_days", 30);
    }

    private static final Map<String, Integer> STATUS_RANK = Map.of(
            "异常", 0, "告警中", 1, "离线", 2, "维护中", 3, "待接入", 4, "运行中", 5);

    private static final long CACHE_TTL_MS = 15_000L;

    private final IngestDb db;
    private final EsClient es;
    private final MqRouter mq;
    private final SourceHealth sourceHealth;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();

    private final Map<String, Object> cache = new ConcurrentHashMap<>();
    private final Map<String, Long> cacheAt = new ConcurrentHashMap<>();
    private final Map<String, Map<String, String>> fieldsCache = new ConcurrentHashMap<>();
    private final Map<String, Long> fieldsAt = new ConcurrentHashMap<>();

    public SourceService(IngestDb db, EsClient es, MqRouter mq, SourceHealth sourceHealth) {
        this.db = db;
        this.es = es;
        this.mq = mq;
        this.sourceHealth = sourceHealth;
    }

    // ------------------------------------------------------------------
    // 索引与字段
    // ------------------------------------------------------------------
    public static String indexFor(String tenant, String override) {
        if (override != null && !override.isBlank()) {
            return override;
        }
        if ("all".equals(tenant) || "*".equals(tenant)) {
            return "logs-*";
        }
        if (tenant == null || tenant.isBlank()) {
            throw new IllegalArgumentException("索引解析需要明确租户编码；空租户已在入口拒收，不再映射兜底索引");
        }
        return "logs-" + tenant;
    }

    /** logs-<tenant>[-write|-YYYY.MM.DD] → tenant。 */
    public static String tenantFromIndex(String idx) {
        if (idx == null || !idx.startsWith("logs-")) {
            return "";
        }
        String tail = idx.substring("logs-".length());
        if (tail.endsWith("-write")) {
            return tail.substring(0, tail.length() - "-write".length());
        }
        if (tail.length() > 11) {
            int n = tail.length();
            if (tail.charAt(n - 11) == '-' && tail.charAt(n - 6) == '.' && tail.charAt(n - 3) == '.') {
                return tail.substring(0, n - 11);
            }
        }
        return tail;
    }

    /** 探测真实索引字段 → {字段名: 类型}（含 text 的 keyword 子字段）。 */
    @SuppressWarnings("unchecked")
    public Map<String, String> indexFields(String idx) {
        Map<String, Object> raw;
        try {
            raw = es.getMapping(idx);
        } catch (RuntimeException ex) {
            log.warn("索引字段映射获取失败（{}）：{}: {}", idx, ex.getClass().getSimpleName(), ex.getMessage());
            return new LinkedHashMap<>();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            Map<String, Object> body = Json.mapOf(entry.getValue());
            Map<String, Object> props = Json.mapOf(Json.mapOf(body.get("mappings")).get("properties"));
            for (Map.Entry<String, Object> f : props.entrySet()) {
                Map<String, Object> meta = Json.mapOf(f.getValue());
                Object type = meta.get("type");
                if (type != null) {
                    out.putIfAbsent(f.getKey(), String.valueOf(type));
                }
                Map<String, Object> subFields = Json.mapOf(meta.get("fields"));
                for (Map.Entry<String, Object> sub : subFields.entrySet()) {
                    Object st = Json.mapOf(sub.getValue()).get("type");
                    if (st != null) {
                        out.putIfAbsent(f.getKey() + "." + sub.getKey(), String.valueOf(st));
                    }
                }
            }
        }
        return out;
    }

    public Map<String, String> fieldsFor(String idx) {
        Long at = fieldsAt.get(idx);
        Map<String, String> cached = fieldsCache.get(idx);
        if (cached != null && at != null && System.currentTimeMillis() - at < 60_000) {
            return cached;
        }
        Map<String, String> fields = indexFields(idx);
        // 拿不到 mapping（ES 未就绪/索引还没建）时不缓存空结果，避免页面永久空白
        if (!fields.isEmpty()) {
            fieldsCache.put(idx, fields);
            fieldsAt.put(idx, System.currentTimeMillis());
        }
        return fields;
    }

    public Map<String, String> detectRoles(Map<String, String> fields) {
        Map<String, String> roles = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : ROLE_CANDIDATES.entrySet()) {
            String role = entry.getKey();
            for (String candidate : entry.getValue()) {
                if (fields.containsKey(candidate) && (!"time".equals(role) || "date".equals(fields.get(candidate)))) {
                    roles.put(role, candidate);
                    break;
                }
            }
            if (!roles.containsKey(role) && "time".equals(role)) {
                for (Map.Entry<String, String> f : fields.entrySet()) {
                    if ("date".equals(f.getValue()) && !f.getKey().contains(".")) {
                        roles.put(role, f.getKey());
                        break;
                    }
                }
            }
        }
        return roles;
    }

    /** 可聚合字段名：text 走 .keyword 子字段；不存在的字段返回 null。 */
    public static String aggField(Map<String, String> fields, String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        String type = fields.get(name);
        if (type == null) {
            return null;
        }
        if (TEXT_TYPES.contains(type) && !"keyword".equals(type)) {
            return fields.containsKey(name + ".keyword") ? name + ".keyword" : null;
        }
        return name;
    }

    public Map<String, Map<String, Object>> resolveRoles(Map<String, String> fields,
                                                         Map<String, Object> settings,
                                                         Map<String, Object> override) {
        Map<String, String> auto = detectRoles(fields);
        Map<String, Object> ov = override == null ? Map.of() : override;
        Map<String, Map<String, Object>> roles = new LinkedHashMap<>();
        for (String role : ROLE_CANDIDATES.keySet()) {
            String manual = LogSchema.str(ov.get(role)).trim();
            if (manual.isEmpty()) {
                manual = LogSchema.str(settings.get(role + "_field")).trim();
            }
            Map<String, Object> one = new LinkedHashMap<>();
            if (!manual.isEmpty() && fields.containsKey(manual)) {
                one.put("field", manual);
                one.put("from", "manual");
            } else if (auto.containsKey(role)) {
                one.put("field", auto.get(role));
                one.put("from", "auto");
            } else {
                one.put("field", null);
                one.put("from", "missing");
            }
            roles.put(role, one);
        }
        return roles;
    }

    @SuppressWarnings("unchecked")
    private static String roleField(Map<String, Map<String, Object>> roles, String role) {
        Map<String, Object> one = roles.get(role);
        return one == null ? null : (String) one.get("field");
    }

    // ------------------------------------------------------------------
    // 设置
    // ------------------------------------------------------------------
    public Map<String, Object> loadSettings() {
        Map<String, Object> settings = new LinkedHashMap<>(DEFAULT_SETTINGS);
        try {
            List<Map<String, Object>> rows = db.query("SELECT value FROM ingest_settings WHERE key='global'");
            if (!rows.isEmpty()) {
                Map<String, Object> stored = PipelineStore.normalizeRow(rows.get(0));
                Map<String, Object> value = Json.mapOf(stored.get("value"));
                for (Map.Entry<String, Object> e : value.entrySet()) {
                    if (DEFAULT_SETTINGS.containsKey(e.getKey())) {
                        settings.put(e.getKey(), e.getValue());
                    }
                }
            }
        } catch (RuntimeException ex) {
            log.warn("运行配置读取失败，使用内置默认值：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
        return settings;
    }

    public Map<String, Object> saveSettings(Map<String, Object> value) {
        Map<String, Object> merged = new LinkedHashMap<>(loadSettings());
        for (Map.Entry<String, Object> e : value.entrySet()) {
            String key = e.getKey();
            if (!DEFAULT_SETTINGS.containsKey(key)) {
                continue;
            }
            Object v = e.getValue();
            if (List.of("silence_warn_min", "silence_offline_min", "discovery_days").contains(key)) {
                Integer n = LogSchema.toInt(v);
                merged.put(key, Math.max(1, n == null ? 1 : n));
            } else if ("discovery_enabled".equals(key)) {
                merged.put(key, v instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(v)));
            } else {
                merged.put(key, LogSchema.str(v).trim());
            }
        }
        db.exec("""
                INSERT INTO ingest_settings (key, value, updated_at) VALUES ('global', ?::jsonb, now())
                ON CONFLICT (key) DO UPDATE SET value=EXCLUDED.value, updated_at=now()
                """, Json.write(merged));
        clearCache();
        return merged;
    }

    public void clearCache() {
        cache.clear();
        cacheAt.clear();
        fieldsCache.clear();
        fieldsAt.clear();
    }

    // ------------------------------------------------------------------
    // 配置层
    // ------------------------------------------------------------------
    public Map<String, Map<String, Object>> loadConfigs(String tenant) {
        try {
            List<Map<String, Object>> rows = "all".equals(tenant) || "*".equals(tenant)
                    ? db.query("SELECT * FROM data_sources")
                    : db.query("SELECT * FROM data_sources WHERE tenant=? OR tenant='all'", tenant);
            Map<String, Map<String, Object>> out = new LinkedHashMap<>();
            for (Map<String, Object> row : PipelineStore.normalizeRows(rows)) {
                out.put(LogSchema.str(row.get("tenant")) + "|" + LogSchema.str(row.get("source_key")), row);
            }
            return out;
        } catch (RuntimeException ex) {
            log.warn("采集配置读取失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            return new LinkedHashMap<>();
        }
    }

    public static Map<String, Object> rowToConfig(Map<String, Object> r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", r.get("id"));
        out.put("tenant", r.get("tenant"));
        out.put("sourceKey", r.get("source_key"));
        out.put("displayName", r.get("display_name"));
        out.put("ingestType", r.get("ingest_type"));
        out.put("endpoint", r.get("endpoint"));
        out.put("region", r.get("region"));
        out.put("encoding", r.get("encoding"));
        out.put("parserRule", r.get("parser_rule"));
        out.put("sampleRate", r.get("sample_rate"));
        out.put("targetIndex", r.get("target_index"));
        out.put("fieldMap", Json.mapOf(r.get("field_map")));
        out.put("tags", Json.listOf(r.get("tags")));
        out.put("extra", Json.mapOf(r.get("extra")));
        out.put("statusOverride", r.get("status_override"));
        out.put("silenceWarnMin", r.get("silence_warn_min"));
        out.put("silenceOfflineMin", r.get("silence_offline_min"));
        out.put("owner", r.get("owner"));
        out.put("note", r.get("note"));
        out.put("registered", true);
        out.put("createdAt", Times.toLocal(r.get("created_at")));
        out.put("updatedAt", Times.toLocal(r.get("updated_at")));
        return out;
    }

    // ------------------------------------------------------------------
    // 自动发现
    // ------------------------------------------------------------------
    public record Discovery(Map<String, Map<String, Object>> items, Map<String, Object> meta) {
    }

    @SuppressWarnings("unchecked")
    public Discovery discover(String idx, Map<String, Map<String, Object>> roles, int days,
                              Map<String, String> fields) {
        String sf = aggField(fields, roleField(roles, "source"));
        String tf = roleField(roles, "time");
        if (sf == null || tf == null) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("error", "索引中未探测到可用的「来源字段」或「时间字段」，请在接入设置里指定字段角色");
            return new Discovery(new LinkedHashMap<>(), meta);
        }
        long to = Times.nowMs();
        long frm = to - days * 86400L * 1000;
        long h1 = to - 3600L * 1000;
        long d1 = to - 86400L * 1000;
        long d7 = to - 7 * 86400L * 1000;
        long t0 = Times.todayStartMs();

        Map<String, Object> sub = new LinkedHashMap<>();
        sub.put("last", Map.of("max", Map.of("field", tf)));
        for (String[] pair : new String[][] {{"h1", "" + h1}, {"d1", "" + d1}, {"d7", "" + d7}, {"today", "" + t0}}) {
            long gte = Long.parseLong(pair[1]);
            sub.put(pair[0], Map.of("filter", Map.of("range", Map.of(tf, Map.of("gte", gte, "lte", to)))));
        }
        for (String[] pair : new String[][] {{"level", "levels"}, {"host", "hosts"}, {"tenant", "tenants"}}) {
            String f = aggField(fields, roleField(roles, pair[0]));
            if (f != null) {
                sub.put(pair[1], Map.of("terms", Map.of("field", f, "size", 20)));
            }
        }

        // 同时段基线：取近 7 天「同一小时」的接收量，替代原来的 7×24 全天均值。
        // 全天均值在低峰时段天然偏低，会把正常服务判成掉流量；按小时对齐才配得上页面文案。
        LocalDateTime slotStart = LocalDateTime.now(CST).truncatedTo(ChronoUnit.HOURS);
        Map<String, Object> slotAggs = new LinkedHashMap<>();
        for (int i = 1; i <= 7; i++) {
            long slotFrom = slotStart.minusDays(i).atZone(CST).toInstant().toEpochMilli();
            slotAggs.put("slot" + i, Map.of(
                    "filter", Map.of("range", Map.of(tf, Map.of("gte", slotFrom, "lte", slotFrom + 3_600_000L))),
                    "aggs", Map.of("s", Map.of("terms", Map.of("field", sf, "size", 500)))));
        }

        List<Object> must = new ArrayList<>();
        must.add(Map.of("range", Map.of(tf, Map.of("gte", frm, "lte", to))));
        boolean requireCollector = Env.flag("DISCOVERY_REQUIRE_COLLECTOR", true);
        boolean collectorFiltered = requireCollector && fields.containsKey("cluster_id");
        if (collectorFiltered) {
            must.add(Map.of("exists", Map.of("field", "cluster_id")));
        }
        Map<String, Object> aggsBody = new LinkedHashMap<>();
        aggsBody.put("sources", Map.of("terms", Map.of("field", sf, "size", 500), "aggs", sub));
        aggsBody.putAll(slotAggs);
        Map<String, Object> body = Map.of(
                "size", 0,
                "query", Map.of("bool", Map.of("must", must)),
                "aggs", aggsBody);

        Map<String, Object> resp;
        try {
            resp = es.search(idx, body);
        } catch (RuntimeException ex) {
            throw new com.nari.ruilog.common.web.BizException(502, "opensearch discovery error: " + ex.getMessage());
        }

        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        Map<String, Object> aggs = Json.mapOf(resp.get("aggregations"));
        // 同时段基线：按来源收集近 7 天同一小时各自的计数，缺哪天就是 0，由策略层决定样本够不够
        Map<String, long[]> slotCounts = new LinkedHashMap<>();
        for (int i = 1; i <= 7; i++) {
            Map<String, Object> slot = Json.mapOf(aggs.get("slot" + i));
            List<Object> slotBuckets = Json.listOf(Json.mapOf(slot.get("s")).get("buckets"));
            for (Object so : slotBuckets) {
                Map<String, Object> sb = Json.mapOf(so);
                String sk = LogSchema.str(sb.get("key"));
                if (sk.isBlank()) {
                    continue;
                }
                long[] arr = slotCounts.computeIfAbsent(sk, x -> new long[7]);
                arr[i - 1] = toLong(sb.get("doc_count"));
            }
        }
        List<Object> buckets = Json.listOf(Json.mapOf(aggs.get("sources")).get("buckets"));
        for (Object bucketObj : buckets) {
            Map<String, Object> b = Json.mapOf(bucketObj);
            // 来源为空的桶（容器空行残片）不参与发现，否则数据源列表会多出一条空 key 伪条目
            if (LogSchema.str(b.get("key")).isBlank()) {
                continue;
            }
            Object last = Json.mapOf(b.get("last")).get("value");
            Map<String, Long> levels = new LinkedHashMap<>();
            for (Object lv : Json.listOf(Json.mapOf(b.get("levels")).get("buckets"))) {
                Map<String, Object> lb = Json.mapOf(lv);
                levels.put(LogSchema.str(lb.get("key")), ((Number) lb.getOrDefault("doc_count", 0)).longValue());
            }
            long err = 0;
            for (Map.Entry<String, Long> e : levels.entrySet()) {
                String k = e.getKey().toUpperCase(Locale.ROOT);
                if (List.of("ERROR", "FATAL", "CRITICAL").contains(k)) {
                    err += e.getValue();
                }
            }
            long totalD1 = ((Number) Json.mapOf(b.get("d1")).getOrDefault("doc_count", 0)).longValue();
            long totalD7 = ((Number) Json.mapOf(b.get("d7")).getOrDefault("doc_count", 0)).longValue();
            SourceHealthPolicy.Baseline baseline = SourceHealthPolicy.estimate(
                    slotCounts.get(LogSchema.str(b.get("key"))), totalD7 / 7.0);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sourceKey", LogSchema.str(b.get("key")));
            item.put("docCount30d", ((Number) b.getOrDefault("doc_count", 0)).longValue());
            item.put("lastReceiveTs", last instanceof Number n ? n.longValue() : null);
            item.put("lastReceive", Times.toLocal(last));
            item.put("todayCount", ((Number) Json.mapOf(b.get("today")).getOrDefault("doc_count", 0)).longValue());
            item.put("last24hCount", totalD1);
            item.put("last1hCount", ((Number) Json.mapOf(b.get("h1")).getOrDefault("doc_count", 0)).longValue());
            item.put("last7dCount", totalD7);
            item.put("baseline1h", Math.round(baseline.perHour() * 10) / 10.0);
            item.put("baselineDays", baseline.days());
            item.put("baselineMode", baseline.mode());
            item.put("errorRate", totalD1 > 0 ? Math.round(err * 1000.0 / totalD1) / 10.0 : 0.0);
            item.put("levels", new LinkedHashMap<>(levels));
            item.put("hosts", counts(b.get("hosts")));
            item.put("tenants", counts(b.get("tenants")));
            out.put(LogSchema.str(b.get("key")), item);
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("index", idx);
        meta.put("collectorOnly", collectorFiltered);
        meta.put("sourceField", sf);
        meta.put("timeField", tf);
        meta.put("from", frm);
        meta.put("to", to);
        meta.put("todayStart", t0);
        meta.put("tookMs", resp.get("took"));
        return new Discovery(out, meta);
    }

    private static Map<String, Long> counts(Object agg) {
        Map<String, Long> out = new LinkedHashMap<>();
        for (Object o : Json.listOf(Json.mapOf(agg).get("buckets"))) {
            Map<String, Object> b = Json.mapOf(o);
            out.put(LogSchema.str(b.get("key")),
                    ((Number) b.getOrDefault("doc_count", 0)).longValue());
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 状态推导
    // ------------------------------------------------------------------
    public Map<String, Object> deriveStatus(Map<String, Object> stats, Map<String, Object> cfg,
                                            Map<String, Object> settings) {
        Map<String, Object> out = new LinkedHashMap<>();
        Object override = cfg.get("statusOverride");
        boolean noTraffic = "no_traffic".equals(metricsMode(cfg.get("extra")));
        // 健康度用「同时段基线」（样本不足时 discover 已降级为近 7 天日均，mode=all_hours）
        SourceHealthPolicy.Baseline baseline = stats == null
                ? SourceHealthPolicy.Baseline.empty()
                : new SourceHealthPolicy.Baseline(toDouble(stats.get("baseline1h")),
                        (int) toLong(stats.get("baselineDays")),
                        LogSchema.str(stats.get("baselineMode")).isBlank()
                                ? "slot" : LogSchema.str(stats.get("baselineMode")));
        Integer health = stats == null || noTraffic
                ? null
                : SourceHealthPolicy.health(toLong(stats.get("last1hCount")), baseline);
        if (override != null && !"".equals(override)) {
            out.put("status", "维护中".equals(override) ? "维护中" : "离线");
            out.put("reason", "人工置为「" + override + "」");
            out.put("manual", true);
            out.put("metricsMode", noTraffic ? "no_traffic" : "volume");
            out.put("baseline1h", baseline.perHour());
            out.put("baselineDays", baseline.days());
            out.put("baselineMode", baseline.mode());
            out.put("health", health);
            out.put("gapMin", null);
            out.put("warnMin", null);
            out.put("offlineMin", null);
            return out;
        }
        if (stats == null) {
            out.put("status", "待接入");
            out.put("reason", "已登记配置，但索引中尚未检测到该来源的日志");
            out.put("manual", false);
            out.put("metricsMode", noTraffic ? "no_traffic" : "volume");
            out.put("baseline1h", 0.0);
            out.put("baselineDays", 0);
            out.put("baselineMode", baseline.mode());
            out.put("health", null);
            out.put("gapMin", null);
            out.put("warnMin", null);
            out.put("offlineMin", null);
            return out;
        }
        double gapMin = Math.max(0, (Times.nowMs() - toLong(stats.get("lastReceiveTs"))) / 60000.0);
        int warn = firstInt(cfg.get("silenceWarnMin"), LogSchema.toInt(settings.get("silence_warn_min"), 15));
        int offline = firstInt(cfg.get("silenceOfflineMin"), LogSchema.toInt(settings.get("silence_offline_min"), 120));

        // 阈值按该来源自己的写入节奏放大：低频服务 15 分钟没日志是常态
        Object d1 = stats.get("last24hCount");
        double daily7d = toLong(stats.get("last7dCount")) / 7.0;
        double daily = d1 instanceof Number ? ((Number) d1).doubleValue() : daily7d;
        boolean lowFreq = SilencePolicy.lowFrequency(daily);
        int[] thresholds = SilencePolicy.thresholds(daily, warn, offline);
        warn = thresholds[0];
        offline = thresholds[1];

        double last24h = d1 instanceof Number ? ((Number) d1).doubleValue() : -1;
        String label = SourceHealthPolicy.status(gapMin, health, daily7d, last24h, warn, offline, noTraffic);
        String reason;
        if (SourceHealthPolicy.FAULT.equals(label)) {
            reason = "已静默 " + round1(gapMin) + " 分钟（异常阈值 " + offline + " 分钟）";
        } else if (SourceHealthPolicy.ALARMING.equals(label) && gapMin > warn) {
            reason = "已静默 " + round1(gapMin) + " 分钟（告警阈值 " + warn + " 分钟）";
        } else if (SourceHealthPolicy.ALARMING.equals(label)) {
            reason = "近 1h 流量健康度 " + health + "%（低于 70%，且近 24 小时持续走低）";
        } else {
            reason = round1(gapMin) + " 分钟前有日志写入";
            if (noTraffic) {
                reason += "；该来源无流量指标（未接入请求日志），仅按静默判定";
            } else if ("all_hours".equals(baseline.mode())) {
                reason += "；同时段样本不足 " + SourceHealthPolicy.MIN_BASELINE_DAYS + " 天，按近 7 天日均估算";
            } else if (health == null) {
                reason += "；近 7 天无可用基线，仅按静默判定";
            }
        }
        if (lowFreq && !"运行中".equals(label)) {
            reason += "；低频来源（近 24 小时 " + (int) daily + " 条，按自身节奏放大阈值判定）";
        }
        out.put("status", label);
        out.put("reason", reason);
        out.put("manual", false);
        out.put("metricsMode", noTraffic ? "no_traffic" : "volume");
        out.put("baseline1h", Math.round(baseline.perHour() * 10) / 10.0);
        out.put("baselineDays", baseline.days());
        out.put("baselineMode", baseline.mode());
        out.put("health", health);
        out.put("gapMin", round1(gapMin));
        out.put("warnMin", warn);
        out.put("offlineMin", offline);
        return out;
    }

    /** 数据源 extra.metrics_mode："no_traffic" = 该来源没有流量指标（如未开 access log 的网关），不参与量比。 */
    public static String metricsMode(Object extra) {
        String mode = LogSchema.str(Json.mapOf(extra).get("metrics_mode"));
        return mode.isBlank() ? "volume" : mode;
    }

    private static double toDouble(Object v) {
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return v == null || "".equals(v) ? 0.0 : Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private static int firstInt(Object a, int fallback) {
        Integer v = LogSchema.toInt(a);
        return v == null ? fallback : v;
    }

    private static long toLong(Object v) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return v == null || "".equals(v) ? 0L : (long) Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    // ------------------------------------------------------------------
    // 合并列表
    // ------------------------------------------------------------------
    public Map<String, Object> mergeSources(String tenant, Map<String, Object> settings, boolean useCache) {
        String idx = indexFor(tenant, "");
        Map<String, String> fields = fieldsFor(idx);
        Map<String, Map<String, Object>> roles = resolveRoles(fields, settings, null);
        String cacheKey = "merge|" + tenant + "|" + Json.write(new java.util.TreeMap<>(settings));
        if (useCache) {
            Long at = cacheAt.get(cacheKey);
            Object cached = cache.get(cacheKey);
            if (cached != null && at != null && System.currentTimeMillis() - at < CACHE_TTL_MS) {
                @SuppressWarnings("unchecked")
                Map<String, Object> hit = (Map<String, Object>) cached;
                return hit;
            }
        }

        Map<String, Map<String, Object>> cfgRows = loadConfigs(tenant);
        Map<String, Map<String, Object>> discovered = new LinkedHashMap<>();
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("error", "自动发现已关闭");
        boolean discoveryEnabled = !Boolean.FALSE.equals(settings.get("discovery_enabled"));
        if (discoveryEnabled) {
            Discovery result = discover(idx, roles, LogSchema.toInt(settings.get("discovery_days"), 30), fields);
            discovered = result.items();
            meta = result.meta();
        }

        Set<String> keys = new LinkedHashSet<>(discovered.keySet());
        for (Map<String, Object> row : cfgRows.values()) {
            keys.add(LogSchema.str(row.get("source_key")));
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (String k : keys) {
            Map<String, Object> cfgRow = cfgRows.get(tenant + "|" + k);
            if (cfgRow == null) {
                cfgRow = cfgRows.get("all|" + k);
            }
            if (cfgRow == null) {
                for (Map.Entry<String, Map<String, Object>> e : cfgRows.entrySet()) {
                    if (e.getKey().endsWith("|" + k)) {
                        cfgRow = e.getValue();
                        break;
                    }
                }
            }
            Map<String, Object> cfg;
            if (cfgRow != null) {
                cfg = rowToConfig(cfgRow);
            } else {
                cfg = new LinkedHashMap<>();
                cfg.put("registered", false);
                cfg.put("sourceKey", k);
                cfg.put("tenant", tenant);
                cfg.put("displayName", null);
                cfg.put("ingestType", null);
                cfg.put("region", null);
                cfg.put("statusOverride", null);
                cfg.put("fieldMap", new LinkedHashMap<>());
                cfg.put("tags", new ArrayList<>());
                cfg.put("extra", new LinkedHashMap<>());
            }
            Map<String, Object> stats = discovered.get(k);
            Map<String, Object> st = deriveStatus(stats, cfg, settings);

            Map<String, Object> item = new LinkedHashMap<>(cfg);
            item.put("key", k);
            item.put("sourceKey", k);
            item.put("name", LogSchema.firstNonEmpty(cfg.get("displayName"), k));
            item.put("ingestType", LogSchema.firstNonEmpty(cfg.get("ingestType"), "自动发现"));
            item.put("region", LogSchema.firstNonEmpty(cfg.get("region"), "—"));
            item.put("discovered", discovered.containsKey(k));
            item.put("status", st.get("status"));
            item.put("statusReason", st.get("reason"));
            item.put("statusManual", st.get("manual"));
            item.put("health", st.get("health"));
            item.put("metricsMode", st.get("metricsMode"));
            item.put("baseline1h", st.get("baseline1h"));
            item.put("baselineDays", st.get("baselineDays"));
            item.put("baselineMode", st.get("baselineMode"));
            item.put("gapMin", st.get("gapMin"));
            item.put("warnMin", st.get("warnMin"));
            item.put("offlineMin", st.get("offlineMin"));
            item.put("lastReceive", stats == null ? null : stats.get("lastReceive"));
            item.put("lastReceiveTs", stats == null ? null : stats.get("lastReceiveTs"));
            item.put("todayCount", stats == null ? 0 : stats.getOrDefault("todayCount", 0));
            item.put("last24hCount", stats == null ? 0 : stats.getOrDefault("last24hCount", 0));
            item.put("last1hCount", stats == null ? 0 : stats.getOrDefault("last1hCount", 0));
            item.put("last7dCount", stats == null ? 0 : stats.getOrDefault("last7dCount", 0));
            item.put("docCount30d", stats == null ? 0 : stats.getOrDefault("docCount30d", 0));
            item.put("errorRate", stats == null ? 0.0 : stats.getOrDefault("errorRate", 0.0));
            item.put("levels", stats == null ? new LinkedHashMap<>() : stats.getOrDefault("levels", new LinkedHashMap<>()));
            item.put("hosts", stats == null ? new LinkedHashMap<>() : stats.getOrDefault("hosts", new LinkedHashMap<>()));
            item.put("tenants", stats == null ? new LinkedHashMap<>() : stats.getOrDefault("tenants", new LinkedHashMap<>()));
            items.add(item);

            sourceHealth.report(tenant, item,
                    LogSchema.toInt(item.get("warnMin"), LogSchema.toInt(settings.get("silence_warn_min"), 15)),
                    LogSchema.toInt(item.get("offlineMin"), LogSchema.toInt(settings.get("silence_offline_min"), 120)),
                    db::exec);
        }
        // 自动发现失败或字段角色未配置时列表并不完整，不能据此误收口；完整列表下，
        // 已删除/已从来源列表消失的数据源应立即恢复其静默告警，而不是再等 24 小时陈旧回收。
        if (!discoveryEnabled || meta.get("error") == null) {
            sourceHealth.reconcileMissing(tenant, keys, db::exec);
        }

        items.sort(Comparator
                .comparingInt((Map<String, Object> x) -> STATUS_RANK.getOrDefault(LogSchema.str(x.get("status")), 9))
                .thenComparingLong(x -> -toLong(x.get("lastReceiveTs"))));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", items.size());
        result.put("index", idx);
        result.put("fields", fields);
        result.put("roles", roles);
        result.put("settings", settings);
        result.put("discovery", meta);
        result.put("updatedAt", Times.toLocal(Times.nowMs()));
        result.put("capabilities", capabilities());
        cache.put(cacheKey, result);
        cacheAt.put(cacheKey, System.currentTimeMillis());
        return result;
    }

    // ------------------------------------------------------------------
    // 组件可达性
    // ------------------------------------------------------------------
    public Map<String, Object> capabilities() {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean esOk = es.ping();
        out.put("elasticsearch", esOk);
        out.put("opensearch", esOk);
        boolean pgOk;
        try {
            db.query("SELECT 1");
            pgOk = true;
        } catch (RuntimeException ex) {
            pgOk = false;
        }
        out.put("postgres", pgOk);
        out.put("mq", mqCapability());
        boolean agentOk = false;
        try {
            String url = Env.get("AGENT_SERVICE_URL", "http://agent-service:8000") + "/health";
            HttpResponse<String> resp = http.send(HttpRequest.newBuilder().uri(URI.create(url))
                    .timeout(Duration.ofSeconds(1)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            agentOk = resp.statusCode() == 200;
        } catch (Exception ignored) {
            agentOk = false;
        }
        out.put("agentService", agentOk);
        return out;
    }

    private Map<String, Object> mqCapability() {
        String backend = mq.backend();
        String label = switch (backend) {
            case "rocketmq" -> "RocketMQ";
            case "activemq" -> "ActiveMQ";
            default -> "Kafka";
        };
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", backend);
        out.put("label", label);
        boolean ok;
        String endpoint;
        String error = null;
        try {
            Map<String, Object> detail = mq.health();
            switch (backend) {
                case "kafka" -> {
                    String broker = LogSchema.firstNonEmpty(detail.get("broker"), MqRouter.KAFKA_BROKER);
                    endpoint = broker;
                    String host = broker;
                    int port = 9092;
                    int idx = broker.lastIndexOf(':');
                    if (idx > 0) {
                        host = broker.substring(0, idx);
                        try {
                            port = Integer.parseInt(broker.substring(idx + 1));
                        } catch (NumberFormatException ignored) {
                            port = 9092;
                        }
                    }
                    ok = MqRouter.tcpReachable(host, port, 1000);
                }
                case "activemq" -> {
                    endpoint = LogSchema.firstNonEmpty(detail.get("host"), "activemq") + ":"
                            + LogSchema.firstNonEmpty(detail.get("port"), "61613");
                    ok = Boolean.TRUE.equals(detail.get("ok"));
                    error = detail.get("error") == null ? null : String.valueOf(detail.get("error"));
                }
                default -> {
                    endpoint = LogSchema.str(detail.get("namesrv"));
                    ok = Boolean.TRUE.equals(detail.get("ok"));
                    error = detail.get("error") == null ? null : String.valueOf(detail.get("error"));
                }
            }
        } catch (RuntimeException ex) {
            out.put("endpoint", "");
            out.put("ok", false);
            out.put("error", ex.getMessage());
            return out;
        }
        out.put("endpoint", endpoint);
        out.put("ok", ok);
        if (error != null) {
            out.put("error", error);
        }
        return out;
    }
}
