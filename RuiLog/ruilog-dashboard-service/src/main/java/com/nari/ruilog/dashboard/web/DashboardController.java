package com.nari.ruilog.dashboard.web;

import com.nari.ruilog.common.config.Config;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nari.ruilog.common.security.TenantSecurity;
import com.nari.ruilog.common.util.SourceHealthPolicy;
import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.dashboard.ch.ChClient;
import com.nari.ruilog.dashboard.es.EsClient;
import com.nari.ruilog.dashboard.security.DashboardSecurity;

/**
 * 运行总览与仪表盘（Python dashboard-service main.py 移植）。
 *
 * <p>所有数字都来自日志索引的实时聚合，没有硬编码指标；租户 → 索引路由与 search-service 一致。
 * 概览按 (租户, 时间范围) 缓存 30 秒，但"最近告警"和 P95 目标值始终实时重算——
 * 前者是告警中心的实时状态，后者是设置项，都不该被缓存拖住。
 */
@RestController
public class DashboardController {

    private static final Logger log = LoggerFactory.getLogger(DashboardController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ZoneId CST = ZoneId.of("Asia/Shanghai");

    private static final String ALARM_SERVICE_URL = env("ALARM_SERVICE_URL", "http://alarm-service:8000");
    private static final String INGEST_SERVICE_URL = env("INGEST_SERVICE_URL", "http://ingest-service:8000");
    private static final String SEARCH_METRICS_INDEX = env("SEARCH_METRICS_INDEX", "ruilog-metrics-search-*");
    private static final String QUERY_INSIGHTS_INDEX = env("QUERY_INSIGHTS_INDEX", "top_queries-*");

    private static final Map<String, String> RANGE_LABEL_TO_KEY = new LinkedHashMap<>();
    private static final Map<String, Long> RANGE_DURATION_MS = new LinkedHashMap<>();
    private static final Map<String, String> HIST_INTERVAL = new LinkedHashMap<>();
    private static final Map<String, String> HIST_FORMAT = new LinkedHashMap<>();
    private static final Map<String, String> WRITE_LABEL = new LinkedHashMap<>();

    static {
        RANGE_LABEL_TO_KEY.put("今日", "today");
        RANGE_LABEL_TO_KEY.put("近 1 小时", "1h");
        RANGE_LABEL_TO_KEY.put("近 24 小时", "1d");
        RANGE_LABEL_TO_KEY.put("近 7 天", "7d");
        RANGE_LABEL_TO_KEY.put("近 30 天", "30d");

        RANGE_DURATION_MS.put("1h", 3_600_000L);
        RANGE_DURATION_MS.put("1d", 86_400_000L);
        RANGE_DURATION_MS.put("7d", 604_800_000L);
        RANGE_DURATION_MS.put("30d", 2_592_000_000L);

        HIST_INTERVAL.put("1h", "5m");
        HIST_INTERVAL.put("1d", "1h");
        HIST_INTERVAL.put("7d", "1d");
        HIST_INTERVAL.put("30d", "1d");
        HIST_INTERVAL.put("today", "1h");

        HIST_FORMAT.put("1h", "HH:mm");
        HIST_FORMAT.put("1d", "HH:mm");
        HIST_FORMAT.put("7d", "MM-dd");
        HIST_FORMAT.put("30d", "MM-dd");
        HIST_FORMAT.put("today", "HH:mm");

        WRITE_LABEL.put("today", "今日写入日志");
        WRITE_LABEL.put("1h", "近1小时写入");
        WRITE_LABEL.put("1d", "近24小时写入");
        WRITE_LABEL.put("7d", "近7天写入");
        WRITE_LABEL.put("30d", "近30天写入");
    }

    private static final Map<String, String[]> LEVEL_META = new LinkedHashMap<>();

    static {
        LEVEL_META.put("FATAL", new String[] {"致命", "#B71C1C"});
        LEVEL_META.put("ERROR", new String[] {"错误", "#E53935"});
        LEVEL_META.put("WARN", new String[] {"警告", "#EA720F"});
        LEVEL_META.put("INFO", new String[] {"信息", "#03857E"});
        LEVEL_META.put("DEBUG", new String[] {"调试", "#757575"});
        LEVEL_META.put("NOTICE", new String[] {"通知", "#8E24AA"});
        LEVEL_META.put("TRACE", new String[] {"追踪", "#90A4AE"});
        LEVEL_META.put("__DEFAULT__", new String[] {"其他", "#CFD8DC"});
    }

    private static final Map<String, String> LEVEL_COLORS = new LinkedHashMap<>();

    static {
        LEVEL_COLORS.put("FATAL", "#B71C1C");
        LEVEL_COLORS.put("ERROR", "#E53935");
        LEVEL_COLORS.put("WARN", "#EA720F");
        LEVEL_COLORS.put("INFO", "#03857E");
        LEVEL_COLORS.put("DEBUG", "#757575");
        LEVEL_COLORS.put("NOTICE", "#8E24AA");
        LEVEL_COLORS.put("TRACE", "#90A4AE");
    }

    private static final Map<String, String> LOG_CLASS_COLORS = new LinkedHashMap<>();
    private static final Map<String, String> LOG_CLASS_LABELS = new LinkedHashMap<>();

    static {
        LOG_CLASS_COLORS.put("system", "#2178D8");
        LOG_CLASS_COLORS.put("middleware", "#EA720F");
        LOG_CLASS_COLORS.put("database", "#E53935");
        LOG_CLASS_COLORS.put("business", "#03857E");
        LOG_CLASS_COLORS.put("network", "#5C6BC0");
        LOG_CLASS_COLORS.put("container", "#8E24AA");

        LOG_CLASS_LABELS.put("system", "系统日志");
        LOG_CLASS_LABELS.put("middleware", "中间件日志");
        LOG_CLASS_LABELS.put("database", "数据库日志");
        LOG_CLASS_LABELS.put("business", "业务日志");
        LOG_CLASS_LABELS.put("network", "网络日志");
        LOG_CLASS_LABELS.put("container", "容器日志");
    }

    private static final List<String> PALETTE = List.of(
            "#03857E", "#19A5A0", "#2178D8", "#EA720F", "#8E24AA",
            "#E53935", "#757575", "#00A9A3", "#5C6BC0", "#26A69A");

    /** 可配置维度字典：前端编辑面板与后端聚合共用，避免两边口径漂移。 */
    private static final Map<String, String[]> DIMENSIONS = new LinkedHashMap<>();

    /** 图表类型字典：type 决定前端渲染形态，也约束可用维度。 */
    private static final Map<String, List<String>> CHART_TYPES = new LinkedHashMap<>();

    static {
        DIMENSIONS.put("none", new String[] {"总量（单值）", null, "scalar"});
        DIMENSIONS.put("time", new String[] {"时间趋势", "@timestamp", "time"});
        DIMENSIONS.put("logClass", new String[] {"日志类型", "log_class", "terms"});
        DIMENSIONS.put("sourceType", new String[] {"来源类型", "source_type", "terms"});
        DIMENSIONS.put("level", new String[] {"日志级别", "level", "terms"});
        DIMENSIONS.put("source", new String[] {"来源服务", "source", "terms"});
        DIMENSIONS.put("host", new String[] {"主机", "host", "terms"});
        DIMENSIONS.put("status", new String[] {"状态码", "status", "terms"});
        DIMENSIONS.put("traceId", new String[] {"追踪 ID", "traceId", "terms"});
        DIMENSIONS.put("tenant", new String[] {"租户", "tenant_id", "terms"});
        DIMENSIONS.put("records", new String[] {"日志明细", null, "records"});

        CHART_TYPES.put("kpi", List.of("none"));
        CHART_TYPES.put("line", List.of("time"));
        CHART_TYPES.put("area", List.of("time"));
        CHART_TYPES.put("bar", List.of("logClass", "sourceType", "level", "source", "host",
                "status", "traceId", "tenant"));
        CHART_TYPES.put("hbar", List.of("logClass", "sourceType", "level", "source", "host",
                "status", "traceId", "tenant"));
        CHART_TYPES.put("pie", List.of("logClass", "sourceType", "level", "source", "host",
                "status", "tenant"));
        CHART_TYPES.put("donut", List.of("logClass", "sourceType", "level", "source", "host",
                "status", "tenant"));
        CHART_TYPES.put("table", List.of("records"));
    }

    private static final long CACHE_TTL_MS = 30_000L;
    private static final long PARAM_TTL_MS = 10_000L;
    private static final int DEFAULT_P95_TARGET = 800;
    private static final int P95_TARGET_MIN = 50;
    private static final int P95_TARGET_MAX = 60_000;

    private final DashboardSecurity security;
    private final EsClient es;
    private final ChClient ch;
    private final JdbcTemplate jdbc;

    private final Map<String, Object[]> cache = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile long paramTs = 0L;
    private volatile Integer paramValue = null;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public DashboardController(DashboardSecurity security, EsClient es, ChClient ch, JdbcTemplate jdbc) {
        this.security = security;
        this.es = es;
        this.ch = ch;
        this.jdbc = jdbc;
    }

    private static String env(String name, String fallback) {
        return Config.get(name, fallback);
    }

    // ==================================================================
    // 基础端点
    // ==================================================================
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("service", "dashboard-service");
        out.put("aggEngine", ch.engine());
        out.put("clickhouse", ch.health());
        return out;
    }

    @GetMapping("/")
    public Map<String, Object> root() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("service", "dashboard-service");
        out.put("docs", "/docs");
        out.put("endpoints", List.of(
                "/overview (运行总览指标，真实数据分析)",
                "/dashboards (仪表盘配置 CRUD，PG 持久化)",
                "/query (配置驱动的图表聚合，Elasticsearch 真实取数)",
                "/meta (可配置的图表类型 / 维度 / 指标字典)"));
        return out;
    }

    // ==================================================================
    // /overview
    // ==================================================================
    @GetMapping("/overview")
    public Map<String, Object> overview(@RequestParam(name = "range_in", defaultValue = "今日") String rangeIn,
                                        @RequestParam(required = false) String tenant,
                                        @RequestParam(defaultValue = "false") boolean force,
                                        @RequestHeader(value = "Authorization", required = false) String authorization) {
        TenantSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, tenant);
        Map<String, String> aliases = sourceAliases(t);
        String key = rangeKeyOf(rangeIn);
        String cacheKey = t + "|" + key;
        int target = p95Target();

        if (!force) {
            Object[] cached = cache.get(cacheKey);
            if (cached != null && System.currentTimeMillis() - (long) cached[0] < CACHE_TTL_MS) {
                @SuppressWarnings("unchecked")
                Map<String, Object> data = (Map<String, Object>) cached[1];
                Map<String, Object> out = applyTarget(data, target);
                out.put("recentAlarms", recentAlarmEvents(t, authorization));
                return out;
            }
        }

        String idx = indexFor(t);
        long to = nowMs();
        long frm;
        long prevFrm;
        long prevTo;
        if ("today".equals(key)) {
            LocalDate today = LocalDate.now(CST);
            frm = today.atStartOfDay(CST).toInstant().toEpochMilli();
            prevFrm = frm - 86_400_000L;
            prevTo = to - 86_400_000L;
        } else {
            long dur = RANGE_DURATION_MS.get(key);
            frm = to - dur;
            prevFrm = frm - dur;
            prevTo = frm;
        }
        String fmt = HIST_FORMAT.get(key);
        String interval = HIST_INTERVAL.get(key);

        long writeCur = countDocs(idx, frm, to, null);
        long writePrev = countDocs(idx, prevFrm, prevTo, null);
        double writeTrendPct = pctChange(writeCur, writePrev);
        String writeSub = "today".equals(key) ? "较昨日同期" : "较上一周期";

        List<Map<String, Object>> writePoints = null;
        if (ch.useCh()) {
            try {
                writePoints = new ArrayList<>();
                for (Map<String, Object> p : ch.histogram(tenantOf(idx), frm, to, intervalSeconds(interval), null)) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("t", msToLabel(((Number) p.get("ts")).longValue(), fmt));
                    item.put("v", p.get("count"));
                    writePoints.add(item);
                }
            } catch (RuntimeException ce) {
                log.warn("ClickHouse 直方图统计失败，已回退 Elasticsearch：{}", ce.getMessage());
                writePoints = null;
            }
        }
        if (writePoints == null) {
            Map<String, Object> histBody = new LinkedHashMap<>();
            histBody.put("size", 0);
            histBody.put("query", Map.of("bool", Map.of("must", List.of(timeMust(frm, to)))));
            histBody.put("aggs", Map.of("over_time", Map.of("date_histogram", Map.of(
                    "field", "@timestamp",
                    "fixed_interval", interval,
                    "min_doc_count", 0,
                    "format", fmt,
                    "time_zone", "+08:00"))));
            Map<String, Object> resp = aggSearch(idx, histBody);
            writePoints = new ArrayList<>();
            for (Object o : listOf(mapOf(mapOf(resp.get("aggregations")).get("over_time")).get("buckets"))) {
                Map<String, Object> b = mapOf(o);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("t", b.get("key_as_string") != null ? b.get("key_as_string")
                        : msToLabel(((Number) b.get("key")).longValue(), fmt));
                item.put("v", b.get("doc_count"));
                writePoints.add(item);
            }
        }

        Map<String, Long> levelCounts = termsOn(idx, "level", frm, to, 50);
        Map<String, Long> logClassCounts = termsOn(idx, "log_class", frm, to, 10);

        long critical = 0;
        long warning = 0;
        long info = 0;
        for (Map.Entry<String, Long> e : levelCounts.entrySet()) {
            switch (classifyLevel(e.getKey())) {
                case "严重" -> critical += e.getValue();
                case "警告" -> warning += e.getValue();
                default -> info += e.getValue();
            }
        }
        long activeTotal = critical + warning;

        List<Map<String, Object>> alarmDist = new ArrayList<>();
        List<Map<String, Long>> sortedLevels = new ArrayList<>(levelCounts.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .map(e -> Map.of(e.getKey(), e.getValue()))
                .toList());
        for (Map<String, Long> entry : sortedLevels) {
            for (Map.Entry<String, Long> e : entry.entrySet()) {
                String[] meta = LEVEL_META.getOrDefault(e.getKey().toUpperCase(), LEVEL_META.get("__DEFAULT__"));
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("raw", e.getKey());
                item.put("name", meta[0]);
                item.put("value", e.getValue());
                item.put("color", meta[1]);
                alarmDist.add(item);
            }
        }

        List<Map<String, Object>> logClassDist = new ArrayList<>();
        List<Map.Entry<String, Long>> sortedClasses = new ArrayList<>(logClassCounts.entrySet());
        sortedClasses.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        for (Map.Entry<String, Long> e : sortedClasses) {
            String raw = e.getKey();
            String name = LOG_CLASS_LABELS.getOrDefault(raw, raw == null || raw.isEmpty() ? "未分类（改造前）" : raw);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("raw", raw);
            item.put("name", name);
            item.put("value", e.getValue());
            item.put("color", LOG_CLASS_COLORS.getOrDefault(raw, "#CFD8DC"));
            logClassDist.add(item);
        }

        List<Map<String, Object>> recentAlarms = recentAlarmEvents(t, authorization);

        Map<String, Object> lat = latencyBuckets(idx, frm, to, interval, fmt);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> latSamples = (List<Map<String, Object>>) lat.get("points");
        double p95 = ((Number) lat.get("p95")).doubleValue();
        List<Double> latValid = new ArrayList<>();
        for (Map<String, Object> p : latSamples) {
            if (((Number) p.get("count")).longValue() > 0) {
                latValid.add(((Number) p.get("v")).doubleValue());
            }
        }
        int half = latValid.size() / 2;
        double latFirst = percentile(sorted(latValid.subList(0, half)), 0.95);
        double latSecond = percentile(sorted(latValid.subList(half, latValid.size())), 0.95);
        double p95TrendPct = pctChange(latSecond, latFirst);

        long h1Now = nowMs();
        long h1From = h1Now - 3_600_000L;
        long d7From = h1Now - 7 * 86_400_000L;
        // 数据源健康度以 ingest「数据源页」的判定为唯一口径：同一份基线、同一份阈值、同一套状态，
        // 概览卡不再自己算一套，从根上避免两页"一绿一红"。ingest 不可用时退回本地 ES 汇总兜底。
        List<Map<String, Object>> sources = sourceCardsFromIngest(t, authorization);
        boolean sourceFallback = sources.isEmpty();
        if (sourceFallback) {
            sources = sourceCardsFromEs(idx, t, aliases, h1From, d7From, h1Now);
        }
        int abnormal = 0;
        int offline = 0;
        for (Map<String, Object> src : sources) {
            String st = str(src.get("status"));
            if ("fault".equals(st) || "warning".equals(st)) {
                abnormal++;
            }
            if ("fault".equals(st)) {
                offline++;
            }
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        Map<String, Object> writeVolume = new LinkedHashMap<>();
        writeVolume.put("label", WRITE_LABEL.getOrDefault(key, "周期内写入日志"));
        writeVolume.put("value", writeCur);
        writeVolume.put("unit", "条");
        writeVolume.put("trend", writeTrendPct >= 0 ? "up" : "down");
        writeVolume.put("trendText", (writeTrendPct >= 0 ? "↑ " : "↓ ") + Math.abs(writeTrendPct) + "%");
        writeVolume.put("sub", writeSub);
        writeVolume.put("status", "normal");
        writeVolume.put("statusText", "正常");
        stats.put("writeVolume", writeVolume);

        Map<String, Object> activeAlarms = new LinkedHashMap<>();
        activeAlarms.put("label", "活动告警");
        activeAlarms.put("value", activeTotal);
        activeAlarms.put("unit", "条");
        activeAlarms.put("badge", critical);
        activeAlarms.put("sub", "严重 " + critical + " · 警告 " + warning);
        stats.put("activeAlarms", activeAlarms);

        Map<String, Object> searchP95 = new LinkedHashMap<>();
        searchP95.put("label", "检索耗时 P95");
        searchP95.put("value", p95);
        searchP95.put("unit", "ms");
        searchP95.put("trend", p95TrendPct >= 0 ? "up" : "down");
        searchP95.put("trendText", (p95TrendPct >= 0 ? "↑ " : "↓ ") + Math.abs(p95TrendPct) + "%");
        searchP95.put("sub", "目标 ≤ " + target + "ms");
        searchP95.put("status", p95 <= target ? "normal" : "warning");
        searchP95.put("statusText", p95 <= target ? "达标" : "超标");
        stats.put("searchP95", searchP95);

        Map<String, Object> sourceCount = new LinkedHashMap<>();
        sourceCount.put("label", "在线数据源");
        sourceCount.put("value", sources.size() - abnormal);
        sourceCount.put("total", sources.size());
        sourceCount.put("unit", "个");
        sourceCount.put("status", abnormal > 0 ? "warning" : "normal");
        sourceCount.put("statusText", abnormal > 0 ? abnormal + " 个异常" : "全部正常");
        sourceCount.put("sub", "离线 " + offline + " · 异常 " + abnormal
                + (sourceFallback ? "（概览兜底口径）" : ""));
        stats.put("sourceCount", sourceCount);

        Map<String, Object> latency = new LinkedHashMap<>();
        latency.put("unit", "ms");
        latency.put("target", target);
        latency.put("points", latSamples);
        latency.put("source", lat.get("source"));
        latency.put("sampleCount", lat.get("count"));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("updatedAt", OffsetDateTime.ofInstant(Instant.ofEpochMilli(to), CST)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        data.put("range", key);
        data.put("stats", stats);
        data.put("writeTrend", Map.of("unit", "条", "points", writePoints));
        data.put("alarmDist", alarmDist);
        data.put("logClassDist", logClassDist);
        data.put("latency", latency);
        data.put("sources", sources);
        data.put("recentAlarms", recentAlarms);

        cache.put(cacheKey, new Object[] {System.currentTimeMillis(), data});
        return applyTarget(data, target);
    }

    // ==================================================================
    // dashboards
    // ==================================================================
    @GetMapping("/dashboards")
    public Map<String, Object> listDashboards(@RequestParam(required = false) String tenant,
                                              @RequestHeader(value = "Authorization", required = false) String authorization) {
        TenantSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, tenant);
        List<Map<String, Object>> rows;
        try {
            rows = "all".equals(t)
                    ? jdbc.queryForList("SELECT * FROM dashboards ORDER BY updated_at DESC")
                    : jdbc.queryForList("SELECT * FROM dashboards WHERE tenant = ? ORDER BY updated_at DESC", t);
        } catch (RuntimeException ex) {
            throw new BizException(502, "list dashboards error: " + ex.getMessage());
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            items.add(rowToDashboard(row));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("tenant", t);
        return out;
    }

    @GetMapping("/dashboards/meta")
    public Map<String, Object> dashboardMeta(@RequestParam(required = false) String tenant,
                                             @RequestHeader(value = "Authorization", required = false) String authorization) {
        TenantSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, tenant);
        long now = nowMs();
        Map<String, Long> seen;
        try {
            seen = termsOn(indexFor(t), "source_type", now - 7 * 86_400_000L, now, 50);
        } catch (RuntimeException ex) {
            log.warn("数据源类型元信息读取失败：{}", ex.getMessage());
            seen = new LinkedHashMap<>();
        }
        List<String> sourceTypes = new ArrayList<>();
        for (String k : new TreeMap<>(seen).keySet()) {
            if (k != null && !k.isEmpty()) {
                sourceTypes.add(k);
            }
        }
        List<Map<String, Object>> chartTypes = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : CHART_TYPES.entrySet()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("value", e.getKey());
            item.put("label", chartLabel(e.getKey()));
            item.put("dims", e.getValue());
            chartTypes.add(item);
        }
        List<Map<String, Object>> dimensions = new ArrayList<>();
        for (Map.Entry<String, String[]> e : DIMENSIONS.entrySet()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("value", e.getKey());
            item.put("label", e.getValue()[0]);
            item.put("field", e.getValue()[1]);
            item.put("kind", e.getValue()[2]);
            dimensions.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chartTypes", chartTypes);
        out.put("dimensions", dimensions);
        out.put("ranges", new ArrayList<>(RANGE_LABEL_TO_KEY.keySet()));
        out.put("sourceTypes", sourceTypes);
        out.put("defaultLayout", Map.of("span1", 1, "span2", 2, "cols", 4));
        return out;
    }

    private static String chartLabel(String type) {
        return switch (type) {
            case "kpi" -> "指标卡";
            case "line" -> "折线图";
            case "area" -> "面积图";
            case "bar" -> "柱状图";
            case "hbar" -> "横向排行";
            case "pie" -> "占比饼图";
            case "donut" -> "环形占比";
            case "table" -> "日志明细表";
            default -> type;
        };
    }

    @GetMapping("/dashboards/{dashId}")
    public Map<String, Object> getDashboard(@PathVariable long dashId,
                                            @RequestParam(required = false) String tenant,
                                            @RequestHeader(value = "Authorization", required = false) String authorization) {
        TenantSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, tenant);
        try {
            return rowToDashboard(loadDashboard(dashId, t));
        } catch (BizException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new BizException(502, "get dashboard error: " + ex.getMessage());
        }
    }

    @PostMapping("/dashboards")
    public Map<String, Object> createDashboard(@RequestBody Map<String, Object> payload,
                                               @RequestParam(required = false) String tenant,
                                               @RequestHeader(value = "Authorization", required = false) String authorization) {
        TenantSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, tenant);
        if ("all".equals(t)) {
            throw BizException.badRequest("新建看板需指定具体租户，不能是 all");
        }
        String name = str(payload.get("name")).trim();
        if (name.isEmpty()) {
            throw BizException.badRequest("名称不能为空");
        }
        if (name.length() > 24) {
            throw BizException.badRequest("名称不超过 24 字");
        }
        Object widgets = payload.get("widgets") == null ? List.of() : payload.get("widgets");
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    INSERT INTO dashboards (tenant, name, owner, description, status, default_range, widgets)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb) RETURNING *
                    """, t, name, str(payload.get("owner")).isEmpty() ? "系统" : payload.get("owner"),
                    str(payload.get("description")),
                    str(payload.get("status")).isEmpty() ? "running" : payload.get("status"),
                    str(payload.get("defaultRange")).isEmpty() ? "近 24 小时" : payload.get("defaultRange"),
                    writeJson(widgets));
            return rowToDashboard(rows.get(0));
        } catch (RuntimeException ex) {
            throw new BizException(502, "create dashboard error: " + ex.getMessage());
        }
    }

    @PutMapping("/dashboards/{dashId}")
    public Map<String, Object> updateDashboard(@PathVariable long dashId,
                                               @RequestBody Map<String, Object> payload,
                                               @RequestParam(required = false) String tenant,
                                               @RequestHeader(value = "Authorization", required = false) String authorization) {
        TenantSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, tenant);
        try {
            loadDashboard(dashId, t);
            List<String> fields = new ArrayList<>();
            List<Object> values = new ArrayList<>();
            Map<String, String> mapping = new LinkedHashMap<>();
            mapping.put("name", "name");
            mapping.put("owner", "owner");
            mapping.put("description", "description");
            mapping.put("status", "status");
            mapping.put("defaultRange", "default_range");
            for (Map.Entry<String, String> e : mapping.entrySet()) {
                if (payload.containsKey(e.getKey())) {
                    fields.add(e.getValue() + " = ?");
                    values.add(payload.get(e.getKey()));
                }
            }
            if (payload.containsKey("widgets")) {
                fields.add("widgets = ?::jsonb");
                values.add(writeJson(payload.get("widgets") == null ? List.of() : payload.get("widgets")));
            }
            fields.add("updated_at = now()");
            values.add(dashId);
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "UPDATE dashboards SET " + String.join(", ", fields) + " WHERE id = ? RETURNING *",
                    values.toArray());
            return rowToDashboard(rows.get(0));
        } catch (BizException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new BizException(502, "update dashboard error: " + ex.getMessage());
        }
    }

    @DeleteMapping("/dashboards/{dashId}")
    public Map<String, Object> deleteDashboard(@PathVariable long dashId,
                                               @RequestParam(required = false) String tenant,
                                               @RequestHeader(value = "Authorization", required = false) String authorization) {
        TenantSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, tenant);
        try {
            loadDashboard(dashId, t);
            int changed = jdbc.update("DELETE FROM dashboards WHERE id = ?", dashId);
            if (changed == 0) {
                throw BizException.notFound("仪表盘不存在");
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("deleted", dashId);
            return out;
        } catch (BizException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new BizException(502, "delete dashboard error: " + ex.getMessage());
        }
    }

    private Map<String, Object> loadDashboard(long dashId, String tenant) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM dashboards WHERE id = ?", dashId);
        if (rows.isEmpty()) {
            throw BizException.notFound("仪表盘不存在");
        }
        Map<String, Object> row = rows.get(0);
        // 跨租户统一按 404 处理，不泄露他租户资产是否存在
        if (!"all".equals(tenant) && !tenant.equals(str(row.get("tenant")).isEmpty() ? "all" : row.get("tenant"))) {
            throw BizException.notFound("仪表盘不存在");
        }
        return row;
    }

    private Map<String, Object> rowToDashboard(Map<String, Object> row) {
        Object widgets = row.get("widgets");
        List<Object> parsed;
        if (widgets instanceof List<?> list) {
            parsed = new ArrayList<>(list);
        } else {
            parsed = listOf(readJson(String.valueOf(widgets == null ? "[]" : widgets)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("name", row.get("name"));
        out.put("owner", row.get("owner"));
        out.put("tenant", str(row.get("tenant")).isEmpty() ? "all" : row.get("tenant"));
        out.put("description", row.get("description"));
        out.put("status", row.get("status"));
        out.put("defaultRange", row.get("default_range"));
        out.put("widgets", parsed);
        out.put("createdAt", row.get("created_at") == null ? "" : toLocal(row.get("created_at")));
        out.put("updatedAt", row.get("updated_at") == null ? "" : toLocal(row.get("updated_at")));
        out.put("chartCount", parsed.size());
        return out;
    }

    // ==================================================================
    // /query 配置驱动聚合
    // ==================================================================
    @PostMapping("/query")
    public Map<String, Object> query(@RequestBody Map<String, Object> payload,
                                     @RequestHeader(value = "Authorization", required = false) String authorization) {
        Object widgetsRaw = payload.get("widgets");
        if (widgetsRaw != null && !(widgetsRaw instanceof List<?>)) {
            throw BizException.badRequest("widgets 必须为数组");
        }
        TenantSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, str(payload.get("tenant")));
        Map<String, String> aliases = sourceAliases(t);
        String rangeIn = str(payload.get("range_in")).isEmpty() ? "今日" : str(payload.get("range_in"));
        String key = rangeKeyOf(rangeIn);
        long to = nowMs();
        long frm;
        if ("today".equals(key)) {
            frm = LocalDate.now(CST).atStartOfDay(CST).toInstant().toEpochMilli();
        } else {
            frm = to - RANGE_DURATION_MS.get(key);
        }
        String interval = HIST_INTERVAL.get(key);
        String fmt = HIST_FORMAT.get(key);
        String idx = indexFor(t);

        List<Map<String, Object>> results = new ArrayList<>();
        List<Map<String, Object>> errors = new ArrayList<>();
        for (Object w : listOf(widgetsRaw)) {
            Map<String, Object> wm = mapOf(w);
            try {
                results.add(aggregateWidget(wm, idx, frm, to, interval, fmt, aliases));
            } catch (RuntimeException ex) {
                // 单个图表失败不影响整板：把错误挂到该图，其它图照常出数
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("id", wm.get("id"));
                err.put("error", ex.getMessage());
                errors.add(err);
                Map<String, Object> degraded = new LinkedHashMap<>();
                degraded.put("id", wm.get("id"));
                degraded.put("dimension", wm.get("dimension"));
                degraded.put("unit", "条");
                degraded.put("value", 0);
                degraded.put("items", List.of());
                degraded.put("points", List.of());
                degraded.put("degraded", true);
                results.add(degraded);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("range", key);
        out.put("tenant", t);
        out.put("updatedAt", OffsetDateTime.ofInstant(Instant.ofEpochMilli(to), CST)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        out.put("results", results);
        out.put("errors", errors);
        return out;
    }

    private Map<String, Object> aggregateWidget(Map<String, Object> w, String idx, long frm, long to,
                                                String interval, String fmt, Map<String, String> aliases) {
        String dim = str(w.get("dimension")).isEmpty() ? "none" : str(w.get("dimension"));
        String metric = str(w.get("metric")).isEmpty() ? "count" : str(w.get("metric"));
        int limit = w.get("limit") == null ? 10 : Math.max(1, Math.min(toInt(w.get("limit"), 10), 50));
        Map<String, Object> flt = mapOf(w.get("filter"));
        List<Object> must = mustFor(frm, to, flt);
        Map<String, Object> sub = metricAggs(metric);
        String unit = "error_rate".equals(metric) ? "%" : (metric.startsWith("distinct_") ? "个" : "条");

        if ("records".equals(dim)) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("size", limit);
            body.put("query", Map.of("bool", Map.of("must", must)));
            body.put("sort", List.of(Map.of("@timestamp", Map.of("order", "desc"))));
            body.put("_source", List.of("@timestamp", "log_class", "source_type", "level",
                    "source", "host", "message", "status"));
            Map<String, Object> resp = aggSearch(idx, body);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Object h : listOf(mapOf(resp.get("hits")).get("hits"))) {
                Map<String, Object> s = mapOf(mapOf(h).get("_source"));
                String source = str(s.get("source"));
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("time", toLocal(s.get("@timestamp")));
                row.put("logClass", s.getOrDefault("log_class", ""));
                row.put("sourceType", s.getOrDefault("source_type", ""));
                row.put("level", s.getOrDefault("level", "—"));
                row.put("source", source.isEmpty() ? "—" : source);
                row.put("sourceName", aliases.getOrDefault(source, source.isEmpty() ? "—" : source));
                row.put("host", s.getOrDefault("host", "—"));
                row.put("message", s.getOrDefault("message", ""));
                row.put("status", s.getOrDefault("status", ""));
                rows.add(row);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", w.get("id"));
            out.put("dimension", dim);
            out.put("unit", unit);
            out.put("rows", rows);
            return out;
        }

        if ("none".equals(dim)) {
            // track_total_hits：ES 默认 hits.total 封顶 10000，总量类指标卡必须关掉截断
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("size", 0);
            body.put("track_total_hits", true);
            body.put("query", Map.of("bool", Map.of("must", must)));
            if (!sub.isEmpty()) {
                body.put("aggs", sub);
            }
            Map<String, Object> resp = aggSearch(idx, body);
            long total = hitTotal(resp);
            Map<String, Object> aggs = mapOf(resp.get("aggregations"));
            Object value;
            if ("error_rate".equals(metric)) {
                long bad = numOf(mapOf(aggs.get("bad")).get("doc_count"));
                value = total == 0 ? 0.0 : Math.round(bad * 10000.0 / total) / 100.0;
            } else if (metric.startsWith("distinct_")) {
                value = numOf(mapOf(aggs.get("uniq")).get("value"));
            } else {
                value = total;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", w.get("id"));
            out.put("dimension", dim);
            out.put("metric", metric);
            out.put("unit", unit);
            out.put("value", value);
            return out;
        }

        String[] dmeta = DIMENSIONS.get(dim);
        if (dmeta == null || dmeta[1] == null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", w.get("id"));
            out.put("dimension", dim);
            out.put("unit", unit);
            out.put("value", 0);
            out.put("error", "unsupported dimension");
            return out;
        }

        if ("time".equals(dmeta[2])) {
            Map<String, Object> hist = new LinkedHashMap<>();
            hist.put("field", "@timestamp");
            hist.put("fixed_interval", interval);
            hist.put("min_doc_count", 0);
            hist.put("format", fmt);
            hist.put("time_zone", "+08:00");
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("date_histogram", hist);
            if (!sub.isEmpty()) {
                node.put("aggs", sub);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("size", 0);
            body.put("query", Map.of("bool", Map.of("must", must)));
            body.put("aggs", Map.of("over_time", node));
            Map<String, Object> resp = aggSearch(idx, body);
            List<Map<String, Object>> points = new ArrayList<>();
            for (Object o : listOf(mapOf(mapOf(resp.get("aggregations")).get("over_time")).get("buckets"))) {
                Map<String, Object> b = mapOf(o);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("t", b.get("key_as_string") != null ? b.get("key_as_string")
                        : msToLabel(numOf(b.get("key")), fmt));
                item.put("v", bucketValue(b, metric));
                points.add(item);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", w.get("id"));
            out.put("dimension", dim);
            out.put("metric", metric);
            out.put("unit", unit);
            out.put("points", points);
            return out;
        }

        String field = dmeta[1];
        Map<String, Object> terms = new LinkedHashMap<>();
        terms.put("field", field);
        terms.put("size", limit);
        // 分类维度必须把"缺字段"的文档收敛到一个桶，否则各类之和小于总量（看起来少几千条）
        if (List.of("log_class", "source_type", "app", "instance", "facility").contains(field)) {
            terms.put("missing", "");
        }
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("terms", terms);
        if (!sub.isEmpty()) {
            node.put("aggs", sub);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", 0);
        body.put("query", Map.of("bool", Map.of("must", must)));
        body.put("aggs", Map.of("t", node));
        Map<String, Object> resp = aggSearch(idx, body);

        List<Map<String, Object>> items = new ArrayList<>();
        int i = 0;
        for (Object o : listOf(mapOf(mapOf(resp.get("aggregations")).get("t")).get("buckets"))) {
            Map<String, Object> b = mapOf(o);
            String key = String.valueOf(b.get("key"));
            String name = key;
            if ("level".equals(dim)) {
                String[] meta = LEVEL_META.getOrDefault(key.toUpperCase(), LEVEL_META.get("__DEFAULT__"));
                name = meta[0];
            } else if ("source".equals(dim)) {
                name = aliases.getOrDefault(key, key);
            } else if ("logClass".equals(dim)) {
                name = LOG_CLASS_LABELS.getOrDefault(key, key.isEmpty() ? "未分类（改造前）" : key);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("value", bucketValue(b, metric));
            item.put("color", colorFor(dim, key, i));
            items.add(item);
            i++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", w.get("id"));
        out.put("dimension", dim);
        out.put("metric", metric);
        out.put("unit", unit);
        out.put("items", items);
        return out;
    }

    private static String colorFor(String dim, String key, int idx) {
        if ("level".equals(dim)) {
            return LEVEL_COLORS.getOrDefault(key.toUpperCase(), "#CFD8DC");
        }
        if ("logClass".equals(dim) || "log_class".equals(dim)) {
            return LOG_CLASS_COLORS.getOrDefault(key.toLowerCase(), "#CFD8DC");
        }
        return PALETTE.get(idx % PALETTE.size());
    }

    private static Map<String, Object> metricAggs(String metric) {
        Map<String, Object> out = new LinkedHashMap<>();
        if ("distinct_host".equals(metric)) {
            out.put("uniq", Map.of("cardinality", Map.of("field", "host")));
        } else if ("distinct_source".equals(metric)) {
            out.put("uniq", Map.of("cardinality", Map.of("field", "source")));
        } else if ("error_rate".equals(metric)) {
            out.put("bad", Map.of("filter", Map.of("terms", Map.of("level", List.of("ERROR", "FATAL")))));
        }
        return out;
    }

    private static Object bucketValue(Map<String, Object> bucket, String metric) {
        if ("error_rate".equals(metric)) {
            long total = numOf(bucket.get("doc_count"));
            long bad = numOf(mapOf(bucket.get("bad")).get("doc_count"));
            return total == 0 ? 0.0 : Math.round(bad * 10000.0 / total) / 100.0;
        }
        if (metric.startsWith("distinct_")) {
            return numOf(mapOf(bucket.get("uniq")).get("value"));
        }
        return numOf(bucket.get("doc_count"));
    }

    private static List<Object> mustFor(long frm, long to, Map<String, Object> flt) {
        List<Object> must = new ArrayList<>();
        must.add(timeMust(frm, to));
        if (flt == null || flt.isEmpty()) {
            return must;
        }
        // 级别 / 日志类型 / 来源类型天然是多选语义，统一走 terms
        String[][] multi = {
                {"level", "level"}, {"logClass", "log_class"}, {"log_class", "log_class"},
                {"sourceType", "source_type"}, {"source_type", "source_type"}};
        for (String[] pair : multi) {
            Object val = flt.get(pair[0]);
            if (val == null || "".equals(val)) {
                continue;
            }
            List<Object> vals = new ArrayList<>();
            if (val instanceof List<?> list) {
                for (Object v : list) {
                    if (v != null && !"".equals(v)) {
                        vals.add(v);
                    }
                }
            } else {
                for (String v : String.valueOf(val).split(",")) {
                    if (!v.trim().isEmpty()) {
                        vals.add(v.trim());
                    }
                }
            }
            if (!vals.isEmpty()) {
                must.add(Map.of("terms", Map.of(pair[1], vals)));
            }
        }
        for (String key : List.of("source", "host", "status", "traceId", "tenant_id", "app", "instance")) {
            Object val = flt.get(key);
            if (val != null && !"".equals(val) && !"all".equals(val)) {
                must.add(Map.of("term", Map.of(key, val)));
            }
        }
        return must;
    }

    // ==================================================================
    // 取数原语
    // ==================================================================
    private static Map<String, Object> timeMust(long gte, long lte) {
        return Map.of("range", Map.of("@timestamp", Map.of("gte", gte, "lte", lte)));
    }

    private static String tenantOf(String idx) {
        if (idx != null && idx.startsWith("logs-") && !"logs-*".equals(idx)) {
            return idx.substring("logs-".length());
        }
        return null;
    }

    private long countDocs(String idx, long gte, long lte, List<Object> extraMust) {
        if (ch.useCh()) {
            try {
                String extra = null;
                if (extraMust != null && !extraMust.isEmpty()) {
                    List<String> parts = new ArrayList<>();
                    for (Object o : extraMust) {
                        Map<String, Object> m = mapOf(o);
                        if (m.get("term") instanceof Map<?, ?> term) {
                            for (Map.Entry<?, ?> e : term.entrySet()) {
                                parts.add(e.getKey() + " = '" + escapeSql(e.getValue()) + "'");
                            }
                        } else if (m.get("terms") instanceof Map<?, ?> terms) {
                            for (Map.Entry<?, ?> e : terms.entrySet()) {
                                List<String> vals = new ArrayList<>();
                                for (Object v : listOf(e.getValue())) {
                                    vals.add("'" + escapeSql(v) + "'");
                                }
                                parts.add(e.getKey() + " IN (" + String.join(",", vals) + ")");
                            }
                        } else if (m.get("range") instanceof Map<?, ?> range) {
                            for (Map.Entry<?, ?> e : range.entrySet()) {
                                Map<String, Object> rng = mapOf(e.getValue());
                                if (rng.get("gte") != null) {
                                    parts.add(e.getKey() + " >= " + rng.get("gte"));
                                }
                            }
                        }
                    }
                    extra = parts.isEmpty() ? null : String.join(" AND ", parts);
                }
                return ch.countDocs(tenantOf(idx), gte, lte, extra);
            } catch (RuntimeException ce) {
                log.warn("ClickHouse 计数失败，已回退 Elasticsearch：{}", ce.getMessage());
            }
        }
        List<Object> must = new ArrayList<>();
        must.add(timeMust(gte, lte));
        if (extraMust != null) {
            must.addAll(extraMust);
        }
        try {
            return es.count(idx, Map.of("query", Map.of("bool", Map.of("must", must))));
        } catch (RuntimeException ex) {
            throw new BizException(502, "opensearch count error: " + ex.getMessage());
        }
    }

    private static String escapeSql(Object v) {
        return String.valueOf(v).replace("'", "''");
    }

    private Map<String, Object> aggSearch(String idx, Map<String, Object> body) {
        try {
            return es.search(idx, body);
        } catch (RuntimeException ex) {
            throw new BizException(502, "opensearch search error: " + ex.getMessage());
        }
    }

    /**
     * 概览卡数据源列表：直接取 ingest 数据源页的判定结果，两页共用同一份 health/status/阈值。
     *
     * <p>调用失败返回空列表，由调用方退回本地 ES 汇总。
     */
    private List<Map<String, Object>> sourceCardsFromIngest(String tenant, String authorization) {
        try {
            String url = INGEST_SERVICE_URL.replaceAll("/+$", "") + "/sources?tenant="
                    + java.net.URLEncoder.encode(tenant, java.nio.charset.StandardCharsets.UTF_8);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5)).GET();
            if (authorization != null && !authorization.isEmpty()) {
                builder.header("Authorization", authorization);
            }
            HttpResponse<String> resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new IllegalStateException("HTTP " + resp.statusCode());
            }
            List<Object> items = listOf(mapOf(MAPPER.readValue(resp.body(),
                    new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {
                    })).get("items"));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Object o : items) {
                Map<String, Object> it = mapOf(o);
                String key = str(it.get("sourceKey"));
                if (key.isEmpty()) {
                    continue;
                }
                boolean noTraffic = "no_traffic".equals(str(it.get("metricsMode")));
                String label = str(it.get("status"));
                String status;
                String tag;
                switch (label) {
                    case "异常", "离线" -> {
                        status = "fault";
                        tag = label;
                    }
                    case "告警中" -> {
                        status = "warning";
                        tag = "告警中";
                    }
                    case "待接入", "维护中" -> {
                        status = "idle";
                        tag = label;
                    }
                    default -> {
                        status = noTraffic ? "idle" : "normal";
                        tag = noTraffic ? "无流量指标" : "正常";
                    }
                }
                long last7 = numOf(it.get("last7dCount"));
                long ratePerDay = Math.round(last7 / 7.0);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", orDash(it.get("name"), orDash(it.get("displayName"), key)));
                item.put("sourceKey", key);
                item.put("rate", ratePerDay > 0 ? String.format("%,d 条/日", ratePerDay) : "");
                item.put("health", it.get("health"));
                item.put("status", status);
                item.put("tag", tag);
                item.put("noTraffic", noTraffic);
                rows.add(item);
            }
            sortSources(rows);
            return rows;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new ArrayList<>();
        } catch (Exception ex) {
            log.warn("概览卡读取数据源判定失败，退回本地汇总：{}", ex.getMessage());
            return new ArrayList<>();
        }
    }

    /** 兜底：ingest 不可用时用本地 ES 汇总，口径尽量与数据源页一致（同时段基线 + 静默阈值）。 */
    private List<Map<String, Object>> sourceCardsFromEs(String idx, String tenant, Map<String, String> aliases,
                                                        long h1From, long d7From, long h1Now) {
        Map<String, Long> recentSrc = termsOn(idx, "source", h1From, h1Now, 100);
        Map<String, Long> baseSrc = termsOn(idx, "source", d7From, h1Now, 100);
        SourceFacts facts = sourceFacts(idx, d7From, h1Now);
        Map<String, Map<String, Object>> sourceCfgs = sourceConfigs(tenant);
        List<String> allSrc = new ArrayList<>();
        if (!aliases.isEmpty()) {
            allSrc.addAll(aliases.keySet());
        } else {
            java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>();
            keys.addAll(recentSrc.keySet());
            keys.addAll(baseSrc.keySet());
            keys.removeIf(k -> k == null || k.isEmpty());
            allSrc.addAll(keys);
        }
        List<Map<String, Object>> sources = new ArrayList<>();
        for (String name : allSrc) {
            long total7 = baseSrc.getOrDefault(name, 0L);
            long recent = recentSrc.getOrDefault(name, 0L);
            double daily7d = total7 / 7.0;
            Map<String, Object> cfg = sourceCfgs.getOrDefault(name, Map.of());
            boolean noTraffic = "no_traffic".equals(metricsModeOf(cfg.get("extra")));
            SourceHealthPolicy.Baseline baseline = SourceHealthPolicy.estimate(
                    facts.slots().getOrDefault(name, new long[7]), daily7d);
            Integer health = noTraffic ? null : SourceHealthPolicy.health(recent, baseline);
            long lastTs = facts.lastTs().getOrDefault(name, 0L);
            long last24 = facts.last24h().getOrDefault(name, -1L);
            int warn = toInt(cfg.get("silence_warn_min"), 15);
            int offlineMin = toInt(cfg.get("silence_offline_min"), 120);
            int[] th = SourceHealthPolicy.silenceThresholds(last24 > 0 ? last24 : daily7d, warn, offlineMin);
            String label;
            if (total7 == 0 && recent == 0) {
                label = "待接入";
            } else {
                double gapMin = lastTs > 0 ? Math.max(0, (h1Now - lastTs) / 60000.0) : 0;
                label = SourceHealthPolicy.status(gapMin, health, daily7d, last24, th[0], th[1], noTraffic);
            }
            String status;
            String tag;
            if (noTraffic && SourceHealthPolicy.RUNNING.equals(label)) {
                status = "idle";
                tag = "无流量指标";
            } else if (SourceHealthPolicy.FAULT.equals(label)) {
                status = "fault";
                tag = "异常";
            } else if (SourceHealthPolicy.ALARMING.equals(label)) {
                status = "warning";
                tag = "告警中";
            } else if (!SourceHealthPolicy.RUNNING.equals(label)) {
                status = "idle";
                tag = label;
            } else {
                status = "normal";
                tag = "正常";
            }
            long ratePerDay = Math.round(total7 / 7.0);
            String label2 = aliases.getOrDefault(name, name == null || name.isEmpty() ? "未识别来源" : name);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", label2);
            item.put("sourceKey", name);
            item.put("rate", ratePerDay > 0 ? String.format("%,d 条/日", ratePerDay) : "");
            item.put("health", health);
            item.put("status", status);
            item.put("tag", tag);
            item.put("noTraffic", noTraffic);
            sources.add(item);
        }
        sortSources(sources);
        return sources;
    }

    /** 异常优先：故障 → 告警 → 待接入/无流量 → 正常，同级里健康度低的排前面。 */
    private static void sortSources(List<Map<String, Object>> sources) {
        Map<String, Integer> severity = Map.of("fault", 0, "warning", 1, "idle", 2, "normal", 3);
        sources.sort(Comparator
                .comparingInt((Map<String, Object> x) -> severity.getOrDefault(String.valueOf(x.get("status")), 9))
                .thenComparingLong(x -> x.get("health") == null ? 200L : ((Number) x.get("health")).longValue()));
    }

    /**
     * 概览卡判定所需的事实：近 7 天「同一小时」各来源计数、最后一次写入、近 24 小时量。
     *
     * <p>查询失败时返回空事实，调用方按"基线不足"降级，不影响总览其他卡片。
     */
    private SourceFacts sourceFacts(String idx, long d7From, long now) {
        LocalDateTime slotStart = LocalDateTime.now(CST).truncatedTo(ChronoUnit.HOURS);
        Map<String, Object> aggs = new LinkedHashMap<>();
        Map<String, Object> sub = new LinkedHashMap<>();
        sub.put("last", Map.of("max", Map.of("field", "@timestamp")));
        sub.put("d1", Map.of("filter", Map.of("range", Map.of("@timestamp", Map.of(
                "gte", now - 86_400_000L, "lte", now)))));
        aggs.put("s", Map.of("terms", Map.of("field", "source", "size", 200), "aggs", sub));
        for (int i = 1; i <= 7; i++) {
            long slotFrom = slotStart.minusDays(i).atZone(CST).toInstant().toEpochMilli();
            aggs.put("slot" + i, Map.of(
                    "filter", Map.of("range", Map.of("@timestamp", Map.of("gte", slotFrom, "lte", slotFrom + 3_600_000L))),
                    "aggs", Map.of("s", Map.of("terms", Map.of("field", "source", "size", 200)))));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", 0);
        body.put("query", Map.of("bool", Map.of("must", List.of(timeMust(d7From, now)))));
        body.put("aggs", aggs);
        Map<String, long[]> slots = new LinkedHashMap<>();
        Map<String, Long> lastTs = new LinkedHashMap<>();
        Map<String, Long> last24h = new LinkedHashMap<>();
        try {
            Map<String, Object> resp = aggSearch(idx, body);
            Map<String, Object> a = mapOf(resp.get("aggregations"));
            for (int i = 1; i <= 7; i++) {
                for (Object o : listOf(mapOf(mapOf(a.get("slot" + i)).get("s")).get("buckets"))) {
                    Map<String, Object> b = mapOf(o);
                    String k = str(b.get("key"));
                    if (k.isEmpty()) {
                        continue;
                    }
                    slots.computeIfAbsent(k, x -> new long[7])[i - 1] = numOf(b.get("doc_count"));
                }
            }
            for (Object o : listOf(mapOf(a.get("s")).get("buckets"))) {
                Map<String, Object> b = mapOf(o);
                String k = str(b.get("key"));
                if (k.isEmpty()) {
                    continue;
                }
                Map<String, Object> last = mapOf(b.get("last"));
                lastTs.put(k, numOf(last.get("value")));
                last24h.put(k, numOf(mapOf(b.get("d1")).get("doc_count")));
            }
        } catch (RuntimeException ex) {
            log.warn("数据源同时段基线查询失败，概览卡按基线不足降级：{}", ex.getMessage());
            return new SourceFacts(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
        }
        return new SourceFacts(slots, lastTs, last24h);
    }

    /** 数据源人工配置里的判定参数（静默阈值、无流量指标标记）。查询失败按默认值处理。 */
    private Map<String, Map<String, Object>> sourceConfigs(String tenant) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        try {
            for (Map<String, Object> r : jdbc.queryForList(
                    "SELECT source_key, extra, silence_warn_min, silence_offline_min FROM data_sources "
                            + "WHERE tenant = ? OR tenant = 'all'", tenant)) {
                out.put(str(r.get("source_key")), r);
            }
        } catch (RuntimeException ex) {
            log.warn("读取数据源配置失败，概览卡按默认阈值判定：{}", ex.getMessage());
        }
        return out;
    }

    private static String metricsModeOf(Object extra) {
        Map<String, Object> e = mapOf(extra);
        // PostgreSQL 的 jsonb 经 JdbcTemplate 回来是 PGobject，不是 Map：统一按 JSON 文本再解一次
        if (e.isEmpty() && extra != null && !"".equals(extra)) {
            try {
                e = MAPPER.readValue(String.valueOf(extra), Map.class);
            } catch (Exception ex) {
                return "volume";
            }
        }
        String mode = str(e.get("metrics_mode"));
        return mode.isBlank() ? "volume" : mode;
    }

    private record SourceFacts(Map<String, long[]> slots, Map<String, Long> lastTs, Map<String, Long> last24h) {
    }

    private Map<String, Long> termsOn(String idx, String field, long gte, long lte, int size) {
        if (ch.useCh()) {
            try {
                return ch.termsOn(tenantOf(idx), field, gte, lte, size);
            } catch (RuntimeException ce) {
                log.warn("ClickHouse 聚合查询失败，已回退 Elasticsearch：{}", ce.getMessage());
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", 0);
        body.put("query", Map.of("bool", Map.of("must", List.of(timeMust(gte, lte)))));
        body.put("aggs", Map.of("t", Map.of("terms", Map.of("field", field, "size", size))));
        Map<String, Object> resp = aggSearch(idx, body);
        Map<String, Long> out = new LinkedHashMap<>();
        for (Object o : listOf(mapOf(mapOf(resp.get("aggregations")).get("t")).get("buckets"))) {
            Map<String, Object> b = mapOf(o);
            out.put(String.valueOf(b.get("key")), numOf(b.get("doc_count")));
        }
        return out;
    }

    // ---- 检索耗时 ----
    private Map<String, Object> latencyBuckets(String idx, long frm, long to, String interval, String fmt) {
        String prefix = idx.endsWith("*") ? idx.substring(0, idx.length() - 1) : idx;
        List<Object> must = new ArrayList<>();
        must.add(Map.of("range", Map.of("timestamp", Map.of("gte", frm, "lte", to))));
        must.add(Map.of("bool", Map.of("must_not", List.of(Map.of("term", Map.of("ok", false))))));
        if ("logs-".equals(prefix) || prefix.endsWith("-")) {
            must.add(Map.of("prefix", Map.of("indices", prefix)));
        } else {
            List<String> indices = new ArrayList<>(new java.util.TreeSet<>(List.of(idx, "logs-*")));
            must.add(Map.of("terms", Map.of("indices", indices)));
        }
        try {
            Map<String, Object> out = latencyFrom(SEARCH_METRICS_INDEX, bodyForLatency(must, "latency_ms", interval, fmt), fmt);
            out.put("source", numOf(out.get("count")) > 0 ? "search-gateway-metrics" : "no-records");
            return out;
        } catch (RuntimeException ignored) {
            // 指标索引尚未创建：继续尝试兼容路径
        }
        try {
            Map<String, Object> out = latencyFrom(QUERY_INSIGHTS_INDEX,
                    bodyForLatency(must, "measurements.latency.number", interval, fmt), fmt);
            out.put("source", numOf(out.get("count")) > 0 ? "opensearch-query-insights" : "no-records");
            return out;
        } catch (RuntimeException ex) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("points", List.of());
            out.put("p95", 0.0);
            out.put("count", 0);
            out.put("source", "unavailable");
            return out;
        }
    }

    private static Map<String, Object> bodyForLatency(List<Object> must, String field,
                                                      String interval, String fmt) {
        Map<String, Object> hist = new LinkedHashMap<>();
        hist.put("field", "timestamp");
        hist.put("fixed_interval", interval);
        hist.put("min_doc_count", 0);
        hist.put("format", fmt);
        hist.put("time_zone", "+08:00");
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("date_histogram", hist);
        node.put("aggs", Map.of("p95", Map.of("percentiles",
                Map.of("field", field, "percents", List.of(95)))));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", 0);
        body.put("query", Map.of("bool", Map.of("must", must)));
        body.put("aggs", Map.of(
                "over_time", node,
                "overall_p95", Map.of("percentiles", Map.of("field", field, "percents", List.of(95)))));
        return body;
    }

    private Map<String, Object> latencyFrom(String indexName, Map<String, Object> body, String fmt) {
        Map<String, Object> resp = es.search(indexName, body);
        Map<String, Object> aggs = mapOf(resp.get("aggregations"));
        List<Map<String, Object>> points = new ArrayList<>();
        for (Object o : listOf(mapOf(aggs.get("over_time")).get("buckets"))) {
            Map<String, Object> b = mapOf(o);
            Object val = mapOf(mapOf(b.get("p95")).get("values")).get("95.0");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("t", b.get("key_as_string") != null ? b.get("key_as_string")
                    : msToLabel(numOf(b.get("key")), fmt));
            item.put("v", val == null ? 0.0 : Math.round(((Number) val).doubleValue() * 10) / 10.0);
            item.put("count", numOf(b.get("doc_count")));
            points.add(item);
        }
        Object overall = mapOf(mapOf(aggs.get("overall_p95")).get("values")).get("95.0");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("points", points);
        out.put("p95", overall == null ? 0.0 : Math.round(((Number) overall).doubleValue() * 10) / 10.0);
        out.put("count", hitTotal(resp));
        return out;
    }

    private static double percentile(List<Double> sortedVals, double p) {
        if (sortedVals.isEmpty()) {
            return 0.0;
        }
        if (sortedVals.size() == 1) {
            return sortedVals.get(0);
        }
        double k = (sortedVals.size() - 1) * p;
        int f = (int) Math.floor(k);
        int c = (int) Math.ceil(k);
        if (f == c) {
            return sortedVals.get((int) k);
        }
        return sortedVals.get(f) + (sortedVals.get(c) - sortedVals.get(f)) * (k - f);
    }

    private static List<Double> sorted(List<Double> vals) {
        List<Double> copy = new ArrayList<>(vals);
        copy.sort(Double::compare);
        return copy;
    }

    // ---- 告警事件 ----
    private List<Map<String, Object>> recentAlarmEvents(String tenant, String authorization) {
        try {
            String url = ALARM_SERVICE_URL.replaceAll("/+$", "") + "/events?tenant="
                    + java.net.URLEncoder.encode(tenant, java.nio.charset.StandardCharsets.UTF_8)
                    + "&page=1&pageSize=5";
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5)).GET();
            if (authorization != null && !authorization.isEmpty()) {
                builder.header("Authorization", authorization);
            }
            HttpResponse<String> resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new IllegalStateException("HTTP " + resp.statusCode());
            }
            List<Object> items = listOf(mapOf(MAPPER.readValue(resp.body(),
                    new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {
                    })).get("items"));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Object o : items) {
                Map<String, Object> ev = mapOf(o);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("eventType", orDash(ev.get("eventType"), "log_rule"));
                row.put("name", orDash(ev.get("name"), "—"));
                row.put("level", orDash(ev.get("level"), "—"));
                row.put("source", orDash(ev.get("source"), "—"));
                row.put("sourceName", orDash(ev.get("sourceName"), orDash(ev.get("source"), "—")));
                row.put("occurTime", orDash(ev.get("firstSeen"), "—"));
                row.put("status", orDash(ev.get("status"), "告警中"));
                row.put("handler", orDash(ev.get("handler"), "—"));
                rows.add(row);
            }
            return rows;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new ArrayList<>();
        } catch (Exception ex) {
            // 告警服务不可用时返回空，绝不用原始 WARN 日志伪造告警事件
            log.warn("概览读取告警失败（告警服务可能不可用）：{}", ex.getMessage());
            return new ArrayList<>();
        }
    }

    private static String orDash(Object value, String fallback) {
        String s = str(value);
        return s.isEmpty() ? fallback : s;
    }

    // ---- 数据源别名 ----
    private Map<String, String> sourceAliases(String tenant) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows;
            if (tenant == null || tenant.isEmpty() || "all".equals(tenant) || "*".equals(tenant)) {
                rows = jdbc.queryForList("SELECT source_key, display_name FROM data_sources "
                        + "WHERE source_key IS NOT NULL AND source_key <> ''");
            } else {
                rows = jdbc.queryForList("SELECT source_key, display_name FROM data_sources "
                        + "WHERE tenant IN (?, 'all') AND source_key IS NOT NULL AND source_key <> ''", tenant);
            }
            for (Map<String, Object> r : rows) {
                String key = str(r.get("source_key"));
                String name = str(r.get("display_name"));
                out.put(key, name.isEmpty() ? key : name);
            }
        } catch (RuntimeException ex) {
            log.warn("数据源别名加载跳过（使用内置映射）：{}", ex.getMessage());
            return new LinkedHashMap<>();
        }
        return out;
    }

    // ---- P95 目标 ----
    private int p95Target() {
        long now = System.currentTimeMillis();
        Integer cached = paramValue;
        if (cached != null && now - paramTs < PARAM_TTL_MS) {
            return cached;
        }
        Integer value = null;
        try {
            List<String> rows = jdbc.queryForList(
                    "SELECT pvalue FROM system_params WHERE pkey = 'search_p95_target'", String.class);
            if (!rows.isEmpty() && rows.get(0) != null && !rows.get(0).trim().isEmpty()) {
                int n = Integer.parseInt(rows.get(0).trim());
                if (n >= P95_TARGET_MIN && n <= P95_TARGET_MAX) {
                    value = n;
                }
            }
        } catch (RuntimeException ex) {
            log.warn("读取检索 P95 目标失败，使用默认值：{}", ex.getMessage());
        }
        if (value == null) {
            value = DEFAULT_P95_TARGET;
        }
        paramTs = now;
        paramValue = value;
        return value;
    }

    /** 缓存里的结果按最新目标值重算达标判定：目标值是设置项，改完要立刻生效。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> applyTarget(Map<String, Object> data, int target) {
        Map<String, Object> out = new LinkedHashMap<>(data);
        Map<String, Object> stats = new LinkedHashMap<>(mapOf(out.get("stats")));
        if (stats.get("searchP95") instanceof Map<?, ?> raw) {
            Map<String, Object> card = new LinkedHashMap<>((Map<String, Object>) raw);
            double p95 = numOf(card.get("value"));
            boolean ok = p95 <= target;
            card.put("sub", "目标 ≤ " + target + "ms");
            card.put("status", ok ? "normal" : "warning");
            card.put("statusText", ok ? "达标" : "超标");
            stats.put("searchP95", card);
        }
        out.put("stats", stats);
        Map<String, Object> latency = new LinkedHashMap<>(mapOf(out.get("latency")));
        latency.put("target", target);
        out.put("latency", latency);
        return out;
    }

    // ==================================================================
    // 工具
    // ==================================================================
    private static String indexFor(String tenant) {
        if (tenant == null || tenant.isEmpty() || "all".equals(tenant) || "*".equals(tenant)) {
            return "logs-*";
        }
        return "logs-" + tenant;
    }

    private static String rangeKeyOf(String rangeIn) {
        if ("today".equals(rangeIn) || "今日".equals(rangeIn)) {
            return "today";
        }
        String key = RANGE_LABEL_TO_KEY.get(rangeIn);
        if (key != null) {
            return key;
        }
        return RANGE_DURATION_MS.containsKey(rangeIn) ? rangeIn : "1d";
    }

    private static int intervalSeconds(String interval) {
        char unit = interval.charAt(interval.length() - 1);
        int num = Integer.parseInt(interval.substring(0, interval.length() - 1));
        int base = switch (unit) {
            case 's' -> 1;
            case 'h' -> 3600;
            case 'd' -> 86400;
            default -> 60;
        };
        return base * num;
    }

    private static String msToLabel(long ms, String fmt) {
        return DateTimeFormatter.ofPattern("HH:mm".equals(fmt) ? "HH:mm" : "MM-dd")
                .format(Instant.ofEpochMilli(ms).atZone(CST));
    }

    /** ES @timestamp / 时间列 → 东八区 'YYYY-MM-DD HH:MM:SS'。 */
    static String toLocal(Object ts) {
        if (ts == null || "".equals(ts)) {
            return ts == null ? "" : String.valueOf(ts);
        }
        try {
            Instant instant;
            if (ts instanceof java.util.Date d) {
                instant = d.toInstant();
            } else if (ts instanceof OffsetDateTime odt) {
                instant = odt.toInstant();
            } else if (ts instanceof LocalDateTime ldt) {
                instant = ldt.atZone(CST).toInstant();
            } else {
                instant = OffsetDateTime.parse(String.valueOf(ts).replace("Z", "+00:00")).toInstant();
            }
            return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").format(instant.atZone(CST));
        } catch (DateTimeParseException | IllegalArgumentException ex) {
            return String.valueOf(ts);
        }
    }

    private static String classifyLevel(String level) {
        String lv = level == null ? "" : level.toUpperCase();
        if ("ERROR".equals(lv) || "FATAL".equals(lv)) {
            return "严重";
        }
        if ("WARN".equals(lv)) {
            return "警告";
        }
        return "提示";
    }

    private static double pctChange(double cur, double prev) {
        if (prev <= 0) {
            return 0.0;
        }
        return Math.round((cur - prev) / prev * 1000.0) / 10.0;
    }

    private static long hitTotal(Map<String, Object> resp) {
        Object total = mapOf(resp.get("hits")).get("total");
        if (total instanceof Map<?, ?> m) {
            total = m.get("value");
        }
        return total instanceof Number n ? n.longValue() : 0L;
    }

    private static long nowMs() {
        return System.currentTimeMillis();
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static int toInt(Object v, int fallback) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null || "".equals(v) ? fallback : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static long numOf(Object v) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return v == null ? 0L : (long) Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> listOf(Object v) {
        return v instanceof List<?> l ? (List<Object>) l : new ArrayList<>();
    }

    private static String writeJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("JSON 序列化失败", ex);
        }
    }

    private static Object readJson(String text) {
        try {
            return MAPPER.readValue(text, Object.class);
        } catch (Exception ex) {
            return new ArrayList<>();
        }
    }
}
