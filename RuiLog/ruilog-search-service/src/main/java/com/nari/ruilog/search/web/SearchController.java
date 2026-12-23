package com.nari.ruilog.search.web;

import com.nari.ruilog.common.config.Config;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.common.security.JwtService;

import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.search.es.EsClient;
import com.nari.ruilog.search.ppl.PplEs;
import com.nari.ruilog.search.security.SearchSecurity;

/**
 * 检索网关（Python search-service main.py 的移植）：DSL 列表、PPL 分析、直方图、上下文、保存视图。
 *
 * <p>租户隔离由登录态强制：固定索引 logs-<tenant>；all 仅管理员。
 * 结果里 tenant_id 展示为中文租户名（虚拟维度 tenant），物理字段名不外泄。
 */
@RestController
public class SearchController {

    private static final Logger log = LoggerFactory.getLogger(SearchController.class);

    private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter LOCAL_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter UTC_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private static final List<String> LOG_FIELDS = List.of(
            "@timestamp", "level", "source", "host", "traceId", "message", "status", "tenant_id", "raw",
            "log", "log_class", "source_type", "app", "instance", "facility", "severity", "attrs",
            "summary", "signal", "event", "service", "logger", "method", "path", "duration_ms",
            "remote_addr", "user_agent", "referer", "request", "body_bytes", "user", "ip", "hits",
            "count", "backend", "reason");

    private static final List<String> EXTRA_FIELDS = List.of(
            "summary", "signal", "event", "service", "logger", "method", "path", "duration_ms",
            "remote_addr", "user_agent", "referer", "request", "body_bytes", "user", "ip", "hits",
            "count", "backend", "reason");

    private static final Pattern TENANT_ALIAS = Pattern.compile(
            "(?<![A-Za-z0-9_.@])(?:tenant_id|tenant_code|tenant_name|tenant)(?![A-Za-z0-9_.@])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TENANT_CMP = Pattern.compile(
            "(?<![A-Za-z0-9_.@])tenant_id(?![A-Za-z0-9_.@])\\s*"
                    + "(?:=|!=|<>|\\bin\\b|\\bnot\\s+in\\b|\\blike\\b)\\s*"
                    + "('(?:[^'\\\\]|\\\\.)*'|\\([^()]*\\))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LITERAL_SPLIT = Pattern.compile(
            "('(?:[^'\\\\]|\\\\.)*'|\"(?:[^\"\\\\]|\\\\.)*\")");
    private static final Pattern QUOTED = Pattern.compile("'((?:[^'\\\\]|\\\\.)*)'");
    private static final Pattern WRITE_WORDS = Pattern.compile(
            "\\b(drop|delete|update|insert|create|alter|grant)\\b", Pattern.CASE_INSENSITIVE);

    private final SearchSecurity security;
    private final EsClient es;
    private final JdbcTemplate jdbc;
    private final SearchRuntimePolicy runtimePolicy;
    private final JwtService jwt;
    private final String metricsPrefix = env("SEARCH_METRICS_INDEX_PREFIX", "ruilog-metrics-search");
    private final boolean metricsEnabled = !Set.of("0", "false", "no", "off")
            .contains(env("SEARCH_METRICS_ENABLED", "1").toLowerCase());

    private final Map<String, Boolean> metricsReady = new java.util.concurrent.ConcurrentHashMap<>();
    /** 指标写入队列：满即丢并计数，检索线程绝不因写指标而阻塞。 */
    private final java.util.concurrent.BlockingQueue<Map<String, Object>> metricQueue =
            new java.util.concurrent.ArrayBlockingQueue<>(Math.max(1,
                    (int) doubleEnv("SEARCH_METRICS_QUEUE", 5000)));
    private final java.util.concurrent.ExecutorService metricWorker =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "search-metrics-writer");
                t.setDaemon(true);
                return t;
            });
    private final java.util.concurrent.atomic.AtomicLong metricDropped =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong metricWritten =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicBoolean metricsPolicyReady =
            new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean metricsRunning = true;

    private volatile List<Map<String, String>> tenantDir = List.of();
    private volatile long tenantDirAt;
    private volatile Map<String, String> tenantNameCache = Map.of();
    private volatile long tenantNamesAt;
    private final Map<String, CachedAliases> aliasCache = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class CachedAliases {
        private final Map<String, String> names;
        private final long at;

        private CachedAliases(Map<String, String> names, long at) {
            this.names = names;
            this.at = at;
        }
    }

    @jakarta.annotation.PostConstruct
    void startMetricsWriter() {
        if (!metricsEnabled || metricsPrefix.isEmpty()) {
            return;
        }
        metricWorker.submit(() -> {
            while (metricsRunning) {
                Map<String, Object> doc;
                try {
                    doc = metricQueue.take();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
                writeMetricNow(doc);
            }
        });
    }

    @jakarta.annotation.PreDestroy
    void stopMetricsWriter() {
        metricsRunning = false;
        metricWorker.shutdownNow();
    }

    public SearchController(SearchSecurity security, EsClient es, JdbcTemplate jdbc,
                            SearchRuntimePolicy runtimePolicy, JwtService jwt) {
        this.security = security;
        this.es = es;
        this.jdbc = jdbc;
        this.runtimePolicy = runtimePolicy;
        this.jwt = jwt;
    }

    private static String env(String name, String fallback) {
        return Config.get(name, fallback);
    }

    private static double doubleEnv(String name, double fallback) {
        try {
            return Double.parseDouble(env(name, String.valueOf(fallback)).trim());
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    // ------------------------------------------------------------------
    // 基础
    // ------------------------------------------------------------------
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("service", "search-service");
        return out;
    }

    @GetMapping("/")
    public Map<String, Object> root() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("service", "search-service");
        out.put("docs", "/docs");
        out.put("endpoints", List.of("/query (DSL 列表)", "/pql (PPL 分析)", "/histogram (直方图)"));
        return out;
    }

    static String indexFor(String tenant) {
        if (tenant == null || tenant.isEmpty() || "all".equals(tenant) || "*".equals(tenant)) {
            return "logs-*";
        }
        return "logs-" + tenant;
    }

    // ------------------------------------------------------------------
    // POST /query
    // ------------------------------------------------------------------
    @PostMapping("/query")
    public Map<String, Object> query(@RequestBody Map<String, Object> req,
                                     @RequestHeader(value = "Authorization", required = false) String authorization) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        String tenant = security.resolveTenant(identity, str(req.get("tenant")));
        String idx = indexFor(tenant);
        SearchRuntimePolicy.Settings cfg = runtimePolicy.current();
        Map<String, Object> timeRange = mapOf(req.get("timeRange"));
        Map<String, Object> filters = mapOf(req.get("filters"));
        String pageRaw = str(req.get("page")).trim();
        int page = SearchLimits.page(intOf(req.get("page"), 1));
        Integer requestedPage = pageRaw.isEmpty() ? null : page;
        int pageSize = SearchLimits.pageSize(intOf(req.get("pageSize"), 20), cfg);
        Map<String, Object> sortReq = mapOf(req.get("sort"));
        String cursorToken = str(req.get("cursor")).trim();
        String closeCursor = str(req.get("closeCursor")).trim();
        if (!closeCursor.isEmpty()) {
            closeCursorQuietly(closeCursor, tenant);
        }
        boolean cursorMode = boolOf(req.get("cursorMode")) || !cursorToken.isEmpty();

        long t0 = System.nanoTime();
        if (cursorMode) {
            try {
                Map<String, Object> out = queryCursor(tenant, idx, timeRange, filters, pageSize, sortReq,
                        cursorToken, requestedPage, cfg);
                recordMetric(tenant, idx, "query", round1((System.nanoTime() - t0) / 1_000_000.0), true);
                return out;
            } catch (BizException ex) {
                recordMetric(tenant, idx, "query", round1((System.nanoTime() - t0) / 1_000_000.0), false);
                throw ex;
            } catch (RuntimeException ex) {
                recordMetric(tenant, idx, "query", round1((System.nanoTime() - t0) / 1_000_000.0), false);
                log.error("游标检索失败：租户 {}，原因 {}: {}", tenant, ex.getClass().getSimpleName(), ex.getMessage());
                throw new BizException(502, "opensearch error: " + ex.getMessage());
            }
        }

        long from = SearchLimits.from(page, pageSize, cfg);
        List<Object> must = buildMust(timeRange, filters, false);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("from", from);
        body.put("size", pageSize);
        body.put("track_total_hits", cfg.trackTotalHits() ? true : cfg.maxWindow());
        body.put("query", must.isEmpty() ? Map.of("match_all", Map.of())
                : Map.of("bool", Map.of("must", must)));
        body.put("sort", List.of(sortReq.isEmpty() ? Map.of("@timestamp", Map.of("order", "desc")) : sortReq));
        body.put("_source", LOG_FIELDS);

        try {
            Map<String, Object> resp = es.search(idx, body);
            long total = hitTotal(resp);
            String totalRelation = hitTotalRelation(resp);
            // 默认字段没命中时再回退到 log 原始整行：异常栈/容器原文往往只存在于 log
            if (total == 0 && !str(filters.get("keyword")).isEmpty()) {
                List<Object> fulltext = buildMust(timeRange, filters, true);
                body.put("query", Map.of("bool", Map.of("must", fulltext)));
                resp = es.search(idx, body);
                total = hitTotal(resp);
                totalRelation = hitTotalRelation(resp);
            }
            double cost = round1((System.nanoTime() - t0) / 1_000_000.0);
            recordMetric(tenant, idx, "query", cost, true);

            Map<String, String> code2name = tenantNames();
            Map<String, String> aliases = sourceAliases(tenant);
            List<Map<String, Object>> hits = new ArrayList<>();
            for (Object h : listOf(mapOf(resp.get("hits")).get("hits"))) {
                hits.add(normalizeHit(mapOf(h), code2name, aliases));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("total", total);
            out.put("totalRelation", totalRelation);
            out.put("maxWindow", cfg.maxWindow());
            out.put("maxPage", SearchLimits.maxPage(pageSize, cfg));
            out.put("windowExceeded", total > cfg.maxWindow() || !"eq".equals(totalRelation));
            out.put("took_ms", resp.get("took"));
            out.put("page", page);
            out.put("pageSize", pageSize);
            out.put("tenant", tenant);
            out.put("index", idx);
            out.put("hits", hits);
            return out;
        } catch (BizException ex) {
            recordMetric(tenant, idx, "query", round1((System.nanoTime() - t0) / 1_000_000.0), false);
            throw ex;
        } catch (RuntimeException ex) {
            recordMetric(tenant, idx, "query", round1((System.nanoTime() - t0) / 1_000_000.0), false);
            log.error("检索失败：租户 {}，原因 {}: {}", tenant, ex.getClass().getSimpleName(), ex.getMessage());
            throw new BizException(502, "opensearch error: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 在线游标翻页：search_after + PIT（兼容 ES 7.10+/8.x，<7.10 退化为纯 search_after）
    // ------------------------------------------------------------------
    private Map<String, Object> queryCursor(String tenant, String idx, Map<String, Object> timeRange,
                                            Map<String, Object> filters, int pageSize,
                                            Map<String, Object> sortReq, String cursorToken,
                                            Integer requestedPage, SearchRuntimePolicy.Settings cfg) {
        String fingerprint = SearchCursor.fingerprint(tenant, timeRange, filters, sortReq, pageSize);
        SearchCursor.State incoming = null;
        if (!cursorToken.isEmpty()) {
            incoming = SearchCursor.decode(cursorToken, jwt);
            if (!tenant.equals(incoming.tenant()) || !fingerprint.equals(incoming.fingerprint())) {
                throw BizException.badRequest("分页游标与当前检索条件不一致，请重新查询");
            }
        }
        // 正常翻页时请求的 page 与游标指向的页一致；只有显式请求另一页时才触发跳页扫描。
        int targetPage = incoming == null ? 1 : incoming.page();
        boolean jump = false;
        if (incoming != null && requestedPage != null && requestedPage != incoming.page()) {
            targetPage = requestedPage;
            jump = true;
        }
        if (jump && "eq".equals(incoming.totalRelation())) {
            long totalPages = Math.max(1L, (incoming.total() + pageSize - 1) / pageSize);
            if (targetPage > totalPages) {
                throw BizException.badRequest("跳转页码超出范围，当前共 " + totalPages + " 页");
            }
        }
        boolean fulltext = incoming != null && incoming.fulltext();
        String esVersion = es.version();
        SearchCursor.Capabilities caps = SearchCursor.capabilities(esVersion);
        boolean usePit;
        String pitId = "";
        if (incoming == null) {
            usePit = caps.pit();
            if (usePit) {
                try {
                    pitId = es.openPit(idx, cfg.cursorKeepalive());
                } catch (EsClient.SearchError ex) {
                    // 版本探测失败时允许兜底到纯 search_after；已知版本（尤其 ES 8）不能
                    // 因为打开 PIT 失败就改用 _id 排序，否则会触发 ES 8 的 fielddata 限制。
                    if (isPitUnsupported(ex) && (esVersion == null || esVersion.isBlank())) {
                        usePit = false;
                    } else {
                        throw ex;
                    }
                }
            }
        } else {
            usePit = !incoming.legacy() && !incoming.pitId().isEmpty();
            pitId = incoming.pitId();
        }
        boolean shardDoc = usePit && caps.shardDoc();
        List<Object> sortClause = cursorSort(sortReq, usePit, shardDoc);
        List<Object> after = incoming == null ? null : incoming.after();
        long total = incoming == null ? 0 : incoming.total();
        String totalRelation = incoming == null ? "eq" : incoming.totalRelation();

        if (jump) {
            long skip = (long) (targetPage - 1) * pageSize;
            int seekBatch = cfg.seekBatchSize();
            int maxBatches = cfg.seekMaxBatches();
            long deadline = System.nanoTime() + cfg.seekTimeoutMs() * 1_000_000L;
            if (skip > (long) seekBatch * maxBatches) {
                throw BizException.badRequest("目标页距离过远，请先收窄检索条件或使用“导出结果”");
            }
            after = null;
            long remaining = skip;
            int batches = 0;
            try {
                while (remaining > 0) {
                    if (batches >= maxBatches) {
                        throw BizException.badRequest("目标页距离过远，请先收窄检索条件或使用“导出结果”");
                    }
                    if (System.nanoTime() - deadline >= 0) {
                        throw BizException.badRequest("跳页耗时超出限制，请收窄检索条件或使用“导出结果”");
                    }
                    int chunk = (int) Math.min(seekBatch, remaining);
                    Map<String, Object> seekResp = executeSeekSearch(tenant, idx, timeRange, filters, fulltext,
                            usePit, pitId, sortClause, after, chunk, cfg);
                    String seekPit = str(seekResp.get("pit_id"));
                    if (usePit && !seekPit.isEmpty()) {
                        pitId = seekPit;
                    }
                    List<Object> seekHits = listOf(mapOf(seekResp.get("hits")).get("hits"));
                    if (seekHits.size() < chunk) {
                        throw BizException.badRequest("跳转页码超出结果范围，请重新查询");
                    }
                    Map<String, Object> lastHit = mapOf(seekHits.get(seekHits.size() - 1));
                    Object sortVal = lastHit.get("sort");
                    if (!(sortVal instanceof List<?> sl) || sl.isEmpty()) {
                        throw new BizException(502, "opensearch error: 跳页扫描缺少排序值");
                    }
                    after = new ArrayList<>(sl);
                    remaining -= seekHits.size();
                    batches++;
                    if (System.nanoTime() - deadline >= 0) {
                        throw BizException.badRequest("跳页耗时超出限制，请收窄检索条件或使用“导出结果”");
                    }
                }
            } catch (EsClient.SearchError ex) {
                if (isPitExpired(ex)) {
                    throw new BizException(410, "分页游标已过期，请重新查询");
                }
                throw ex;
            }
        }

        Map<String, Object> resp;
        try {
            resp = executeCursorSearch(tenant, idx, timeRange, filters, pageSize, fulltext, usePit, pitId,
                    sortClause, after, incoming == null, cfg);
            // 更新 PIT id：ES 在响应里可能下发新的 pit_id，后续请求必须使用最新值
            String updatedPit = str(resp.get("pit_id"));
            if (usePit && !updatedPit.isEmpty()) {
                pitId = updatedPit;
            }
            if (incoming == null) {
                total = hitTotal(resp);
                totalRelation = hitTotalRelation(resp);
                // 和 legacy 路径一致：默认字段 0 命中且有关键词时，回退到 log 原文再查一次
                if (total == 0 && !fulltext && !str(filters.get("keyword")).isEmpty()) {
                    fulltext = true;
                    resp = executeCursorSearch(tenant, idx, timeRange, filters, pageSize, true, usePit, pitId,
                            sortClause, after, true, cfg);
                    updatedPit = str(resp.get("pit_id"));
                    if (usePit && !updatedPit.isEmpty()) {
                        pitId = updatedPit;
                    }
                    total = hitTotal(resp);
                    totalRelation = hitTotalRelation(resp);
                }
            }
        } catch (EsClient.SearchError ex) {
            if (isPitExpired(ex)) {
                throw new BizException(410, "分页游标已过期，请重新查询");
            }
            throw ex;
        }

        List<Object> rawHits = listOf(mapOf(resp.get("hits")).get("hits"));
        if (jump && rawHits.isEmpty()) {
            throw BizException.badRequest("跳转页码超出结果范围，请重新查询");
        }
        boolean hasNext = rawHits.size() > pageSize;
        List<Object> pageHits = hasNext ? rawHits.subList(0, pageSize) : rawHits;
        Map<String, String> code2name = tenantNames();
        Map<String, String> aliases = sourceAliases(tenant);
        List<Map<String, Object>> hits = new ArrayList<>();
        List<Object> lastSort = null;
        for (Object h : pageHits) {
            Map<String, Object> hm = mapOf(h);
            hits.add(normalizeHit(hm, code2name, aliases));
            Object s = hm.get("sort");
            if (s instanceof List<?> sl && !sl.isEmpty()) {
                lastSort = new ArrayList<>(sl);
            }
        }
        if (hasNext && lastSort == null) {
            hasNext = false;
        }
        String enginePit = usePit ? pitId : "";
        String selfCursor = SearchCursor.encode(new SearchCursor.State(
                tenant, fingerprint, enginePit, after == null ? List.of() : after,
                targetPage, total, totalRelation, fulltext, !usePit), jwt);
        String nextCursor = null;
        if (hasNext) {
            nextCursor = SearchCursor.encode(new SearchCursor.State(
                    tenant, fingerprint, enginePit, lastSort,
                    targetPage + 1, total, totalRelation, fulltext, !usePit), jwt);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("totalRelation", totalRelation);
        out.put("took_ms", resp.get("took"));
        out.put("page", targetPage);
        out.put("pageSize", pageSize);
        out.put("tenant", tenant);
        out.put("index", idx);
        out.put("hits", hits);
        out.put("cursorMode", true);
        out.put("cursorEngine", usePit ? "pit" : "search_after");
        out.put("hasNext", hasNext);
        out.put("cursor", selfCursor);
        out.put("nextCursor", nextCursor);
        return out;
    }

    private Map<String, Object> executeCursorSearch(String tenant, String idx, Map<String, Object> timeRange,
                                                    Map<String, Object> filters, int pageSize, boolean fulltext,
                                                    boolean usePit, String pitId, List<Object> sortClause,
                                                    List<Object> after, boolean firstPage,
                                                    SearchRuntimePolicy.Settings cfg) {
        List<Object> must = buildMust(timeRange, filters, fulltext);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", pageSize + 1);
        body.put("track_total_hits", firstPage ? (cfg.trackTotalHits() ? true : cfg.maxWindow()) : false);
        body.put("query", must.isEmpty() ? Map.of("match_all", Map.of())
                : Map.of("bool", Map.of("must", must)));
        body.put("sort", sortClause);
        body.put("_source", LOG_FIELDS);
        if (after != null && !after.isEmpty()) {
            body.put("search_after", after);
        }
        if (usePit) {
            body.put("pit", Map.of("id", pitId, "keep_alive", cfg.cursorKeepalive()));
            return es.searchPit(body);
        }
        return es.search(idx, body);
    }

    /** 跳页扫描：按同一 PIT / 排序大批量向后跳，只取排序值不取 _source。 */
    private Map<String, Object> executeSeekSearch(String tenant, String idx, Map<String, Object> timeRange,
                                                  Map<String, Object> filters, boolean fulltext, boolean usePit,
                                                  String pitId, List<Object> sortClause, List<Object> after, int size,
                                                  SearchRuntimePolicy.Settings cfg) {
        List<Object> must = buildMust(timeRange, filters, fulltext);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", size);
        body.put("track_total_hits", false);
        body.put("query", must.isEmpty() ? Map.of("match_all", Map.of())
                : Map.of("bool", Map.of("must", must)));
        body.put("sort", sortClause);
        body.put("_source", false);
        if (after != null && !after.isEmpty()) {
            body.put("search_after", after);
        }
        if (usePit) {
            body.put("pit", Map.of("id", pitId, "keep_alive", cfg.cursorKeepalive()));
            return es.searchPit(body);
        }
        return es.search(idx, body);
    }

    private static List<Object> cursorSort(Map<String, Object> sortReq, boolean usePit, boolean shardDoc) {
        List<Object> sort = new ArrayList<>();
        if (sortReq == null || sortReq.isEmpty()) {
            sort.add(Map.of("@timestamp", Map.of("order", "desc")));
        } else {
            for (Map.Entry<String, Object> e : sortReq.entrySet()) {
                String field = e.getKey();
                if (field == null || field.isBlank() || field.startsWith("_")) {
                    throw BizException.badRequest("不支持按内部字段排序");
                }
                Object val = e.getValue();
                Map<String, Object> cfg;
                if (val instanceof Map<?, ?> m) {
                    cfg = new LinkedHashMap<>(mapOf(m));
                    if (cfg.isEmpty()) {
                        cfg.put("order", "desc");
                    }
                } else {
                    String order = str(val).trim();
                    cfg = Map.of("order", order.isEmpty() ? "desc" : order);
                }
                sort.add(Map.of(field, cfg));
            }
        }
        // tiebreaker 必须由服务端固定追加，不能被前端传入的 sort 覆盖；
        // ES 8 禁止对 _id 排序，≥7.12 统一用 PIT 下的 _shard_doc。
        if (usePit && shardDoc) {
            sort.add(Map.of("_shard_doc", Map.of("order", "asc")));
        } else {
            sort.add(Map.of("_id", Map.of("order", "asc")));
        }
        return sort;
    }

    /** 主动关闭游标对应的 PIT；页面卸载、放弃查询时由前端调用。 */
    @PostMapping("/cursor/close")
    public Map<String, Object> closeCursor(@RequestBody Map<String, Object> req,
                                           @RequestHeader(value = "Authorization", required = false) String authorization) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        String tenant = security.resolveTenant(identity, str(req.get("tenant")));
        String token = str(req.get("cursor")).trim();
        if (token.isEmpty()) {
            throw BizException.badRequest("分页游标不能为空");
        }
        SearchCursor.State state = SearchCursor.decode(token, jwt);
        if (!tenant.equals(state.tenant())) {
            throw BizException.badRequest("分页游标与当前租户不一致");
        }
        if (!state.pitId().isEmpty()) {
            es.closePitQuietly(state.pitId());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        return out;
    }

    private void closeCursorQuietly(String token, String tenant) {
        try {
            SearchCursor.State state = SearchCursor.decode(token, jwt);
            if (state.tenant().equals(tenant) && !state.pitId().isEmpty()) {
                es.closePitQuietly(state.pitId());
            }
        } catch (RuntimeException ex) {
            log.debug("忽略无效的关闭游标请求：{}", ex.getMessage());
        }
    }

    private static boolean isPitUnsupported(EsClient.SearchError ex) {
        int status = ex.status();
        return status == 400 || status == 404 || status == 405 || status == 501;
    }

    private static boolean isPitExpired(EsClient.SearchError ex) {
        String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase();
        return msg.contains("search_context_missing")
                || msg.contains("no such point in time")
                || (msg.contains("point in time") && (msg.contains("missing") || msg.contains("not found")
                || msg.contains("expired")))
                || (msg.contains("pit") && (msg.contains("not found") || msg.contains("expired")));
    }

    private static boolean boolOf(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        String s = str(value).trim().toLowerCase();
        return s.equals("1") || s.equals("true") || s.equals("yes") || s.equals("on");
    }

    // ------------------------------------------------------------------
    // POST /pql
    // ------------------------------------------------------------------
    @PostMapping("/pql")
    public Map<String, Object> pql(@RequestBody Map<String, Object> req,
                                   @RequestHeader(value = "Authorization", required = false) String authorization) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        String tenant = security.resolveTenant(identity, str(req.get("tenant")));
        String stmt = str(req.get("pql")).trim();
        if (stmt.isEmpty()) {
            throw BizException.badRequest("pql 不能为空");
        }
        // 写操作扫描必须在剥掉字符串字面量之后：message = 'delete failed' 是正常查询
        if (WRITE_WORDS.matcher(stripLiterals(stmt)).find()) {
            throw BizException.badRequest("PPL 含不允许的写操作关键字");
        }
        List<Map<String, String>> directory = tenantDirectory();
        stmt = rewriteTenantDimension(stmt, directory);

        // 丢弃用户自带 source 子句：source 永远由服务端按租户写入，杜绝 source=logs-* 绕过隔离
        String rest = stmt;
        Matcher m = Pattern.compile("source\\s*=\\s*\\S+\\s*(.*)", Pattern.CASE_INSENSITIVE | Pattern.DOTALL)
                .matcher(stmt);
        if (m.matches()) {
            rest = m.group(1).trim();
        }
        while (rest.startsWith("|")) {
            rest = rest.substring(1).trim();
        }
        stmt = "source=" + indexFor(tenant) + (rest.isEmpty() ? "" : " | " + rest);

        String timeFilter = pplTimeFilter(mapOf(req.get("timeRange")));
        if (timeFilter != null) {
            int sep = stmt.indexOf('|');
            stmt = sep < 0 ? stmt + " | " + timeFilter
                    : stmt.substring(0, sep).trim() + " | " + timeFilter + " | "
                    + stmt.substring(sep + 1).trim();
        }

        long t0 = System.nanoTime();
        String idx = indexFor(tenant);
        Map<String, Object> body;
        try {
            body = PplEs.buildEsQuery(stmt);
        } catch (PplEs.PplUnsupported ex) {
            recordMetric(tenant, idx, "pql", round1((System.nanoTime() - t0) / 1_000_000.0), false);
            throw BizException.badRequest(ex.getMessage()
                    + "（当前为 Elasticsearch 引擎，可改用关键词检索或时间分布图）");
        } catch (PplEs.PplSyntaxError ex) {
            recordMetric(tenant, idx, "pql", round1((System.nanoTime() - t0) / 1_000_000.0), false);
            throw BizException.badRequest("ppl 语法错误：" + ex.getMessage());
        }
        try {
            Map<String, Object> postBody = new LinkedHashMap<>(body);
            postBody.remove("meta");
            CompositePage page = searchComposite(idx, postBody, body);
            Map<String, Object> resp = page.resp();
            Map<String, Object> shape = PplEs.toPplShape(resp, body);
            recordMetric(tenant, idx, "pql", round1((System.nanoTime() - t0) / 1_000_000.0), true);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("schema", shape.get("schema"));
            out.put("datarows", shape.get("datarows"));
            out.put("total", shape.get("total"));
            out.put("tenant", tenant);
            out.put("index", idx);
            out.put("engine", "elasticsearch");
            if (page.truncated()) {
                out.put("truncated", true);
                out.put("notice", "分组数超过 " + PPL_STATS_MAX_GROUPS + "，仅返回前 "
                        + PPL_STATS_MAX_GROUPS + " 组");
            }
            return localizeTenantColumns(out, directory);
        } catch (RuntimeException ex) {
            recordMetric(tenant, idx, "pql", round1((System.nanoTime() - t0) / 1_000_000.0), false);
            log.error("检索失败：PPL 语句 {}，原因 {}: {}",
                    stmt.substring(0, Math.min(120, stmt.length())), ex.getClass().getSimpleName(), ex.getMessage());
            throw new BizException(502, "ppl error: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // POST /histogram
    // ------------------------------------------------------------------
    @PostMapping("/histogram")
    public Map<String, Object> histogram(@RequestBody Map<String, Object> req,
                                         @RequestHeader(value = "Authorization", required = false) String authorization) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        String tenant = security.resolveTenant(identity, str(req.get("tenant")));
        String idx = indexFor(tenant);
        Map<String, Object> timeRange = mapOf(req.get("timeRange"));
        Map<String, Object> filters = mapOf(req.get("filters"));
        List<Object> must = buildMust(timeRange, filters, false);

        // 与列表检索保持一致：默认字段 0 命中时直方图也回退到 log，避免"列表有、图空"
        if (!str(filters.get("keyword")).isEmpty()) {
            Map<String, Object> probe = new LinkedHashMap<>();
            probe.put("size", 0);
            probe.put("track_total_hits", true);
            probe.put("query", Map.of("bool", Map.of("must", must)));
            if (hitTotal(es.search(idx, probe)) == 0) {
                must = buildMust(timeRange, filters, true);
            }
        }
        String interval = str(req.get("interval"));
        if (interval.isEmpty()) {
            interval = "1h";
        }
        Map<String, Object> overTime = new LinkedHashMap<>();
        overTime.put("field", "@timestamp");
        overTime.put("min_doc_count", 0);
        overTime.put("time_zone", "+08:00");
        if ("1M".equals(interval)) {
            overTime.put("calendar_interval", "1M");
        } else {
            overTime.put("fixed_interval", interval);
        }
        String from = str(timeRange.get("from"));
        String to = str(timeRange.get("to"));
        if (!from.isEmpty() && !to.isEmpty()) {
            overTime.put("extended_bounds", Map.of("min", from, "max", to));
        }

        Map<String, Object> aggs = new LinkedHashMap<>();
        aggs.put("over_time", Map.of("date_histogram", overTime));
        aggs.put("by_level", Map.of("terms", Map.of("field", "level", "size", 10)));
        aggs.put("by_log_class", Map.of("terms", Map.of("field", "log_class", "size", 10)));
        aggs.put("by_source_type", Map.of("terms", Map.of("field", "source_type", "size", 20)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", 0);
        body.put("query", must.isEmpty() ? Map.of("match_all", Map.of())
                : Map.of("bool", Map.of("must", must)));
        body.put("aggs", aggs);

        try {
            Map<String, Object> resp = es.search(idx, body);
            Map<String, Object> aggr = mapOf(resp.get("aggregations"));
            List<Map<String, Object>> buckets = new ArrayList<>();
            for (Object o : listOf(mapOf(aggr.get("over_time")).get("buckets"))) {
                Map<String, Object> b = mapOf(o);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("time", b.get("key_as_string"));
                item.put("count", b.get("doc_count"));
                buckets.add(item);
            }
            List<Map<String, Object>> byLevel = new ArrayList<>();
            for (Object o : listOf(mapOf(aggr.get("by_level")).get("buckets"))) {
                Map<String, Object> b = mapOf(o);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("level", b.get("key"));
                item.put("count", b.get("doc_count"));
                byLevel.add(item);
            }
            List<Map<String, Object>> byClass = new ArrayList<>();
            for (Object o : listOf(mapOf(aggr.get("by_log_class")).get("buckets"))) {
                Map<String, Object> b = mapOf(o);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("logClass", b.get("key"));
                item.put("count", b.get("doc_count"));
                byClass.add(item);
            }
            List<Map<String, Object>> byType = new ArrayList<>();
            for (Object o : listOf(mapOf(aggr.get("by_source_type")).get("buckets"))) {
                Map<String, Object> b = mapOf(o);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("sourceType", b.get("key"));
                item.put("count", b.get("doc_count"));
                byType.add(item);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("interval", interval);
            out.put("buckets", buckets);
            out.put("by_level", byLevel);
            out.put("by_log_class", byClass);
            out.put("by_source_type", byType);
            return out;
        } catch (RuntimeException ex) {
            throw new BizException(502, "opensearch error: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // POST /context
    // ------------------------------------------------------------------
    @PostMapping("/context")
    public Map<String, Object> context(@RequestBody Map<String, Object> req,
                                       @RequestHeader(value = "Authorization", required = false) String authorization) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        String tenant = security.resolveTenant(identity, str(req.get("tenant")));
        String idx = indexFor(tenant);
        String time = str(req.get("time"));
        String source = str(req.get("source"));
        int before = intOf(req.get("before"), 2);
        int after = intOf(req.get("after"), 2);

        Map<String, String> code2name = tenantNames();
        Map<String, String> aliases = sourceAliases(tenant);
        List<Object> baseMust = new ArrayList<>();
        if (!source.isEmpty()) {
            baseMust.add(Map.of("term", Map.of("source", source)));
        }
        try {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("before", fetchContext(idx, baseMust, time, "before", before, code2name, aliases));
            out.put("after", fetchContext(idx, baseMust, time, "after", after, code2name, aliases));
            return out;
        } catch (RuntimeException ex) {
            throw new BizException(502, "opensearch error: " + ex.getMessage());
        }
    }

    private List<Map<String, Object>> fetchContext(String idx, List<Object> baseMust, String time,
                                                   String direction, int count,
                                                   Map<String, String> code2name,
                                                   Map<String, String> aliases) {
        List<Object> must = new ArrayList<>(baseMust);
        must.add(Map.of("range", Map.of("@timestamp",
                "before".equals(direction) ? Map.of("lt", time) : Map.of("gt", time))));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", count);
        body.put("query", Map.of("bool", Map.of("must", must)));
        body.put("sort", List.of(Map.of("@timestamp",
                Map.of("order", "before".equals(direction) ? "desc" : "asc"))));
        body.put("_source", LOG_FIELDS);
        Map<String, Object> resp = es.search(idx, body);
        List<Map<String, Object>> hits = new ArrayList<>();
        for (Object h : listOf(mapOf(resp.get("hits")).get("hits"))) {
            hits.add(normalizeHit(mapOf(h), code2name, aliases));
        }
        if ("before".equals(direction)) {
            java.util.Collections.reverse(hits);   // 逆序为时间正序（早→晚）
        }
        return hits;
    }

    // ------------------------------------------------------------------
    // saved-views
    // ------------------------------------------------------------------
    @GetMapping("/saved-views")
    public Map<String, Object> listSavedViews(@RequestParam(required = false) String tenant,
                                              @RequestHeader(value = "Authorization", required = false) String authorization) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        String effective = security.resolveTenant(identity, tenant);
        List<Map<String, Object>> rows = "all".equals(effective)
                ? jdbc.queryForList("SELECT * FROM saved_views WHERE owner=? ORDER BY updated_at DESC",
                identity.account())
                : jdbc.queryForList("SELECT * FROM saved_views WHERE tenant_id=? AND owner=? "
                + "ORDER BY updated_at DESC", effective, identity.account());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            items.add(publicView(row));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("tenant", effective);
        return out;
    }

    @PostMapping("/saved-views")
    public Map<String, Object> saveView(@RequestBody Map<String, Object> payload,
                                        @RequestParam(required = false) String tenant,
                                        @RequestHeader(value = "Authorization", required = false) String authorization) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("保存视图需指定具体租户");
        }
        String name = str(payload.get("name")).trim();
        if (name.isEmpty()) {
            throw BizException.badRequest("name 不能为空");
        }
        Map<String, Object> body = new LinkedHashMap<>(payload);
        body.remove("name");
        List<Map<String, Object>> rows = jdbc.queryForList("""
                INSERT INTO saved_views (tenant_id, owner, name, payload)
                VALUES (?, ?, ?, ?::jsonb)
                ON CONFLICT (tenant_id, owner, name) DO UPDATE
                SET payload=EXCLUDED.payload, updated_at=now()
                RETURNING *
                """, effective, identity.account(), name, JsonBridge.write(body));
        if (rows.isEmpty()) {
            throw new BizException(500, "保存视图失败");
        }
        return publicView(rows.get(0));
    }

    @DeleteMapping("/saved-views/{viewId}")
    public Map<String, Object> deleteView(@PathVariable long viewId,
                                          @RequestParam(required = false) String tenant,
                                          @RequestHeader(value = "Authorization", required = false) String authorization) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("删除视图需指定具体租户");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "DELETE FROM saved_views WHERE id=? AND tenant_id=? AND owner=? RETURNING id",
                viewId, effective, identity.account());
        if (rows.isEmpty()) {
            throw BizException.notFound("视图不存在");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "deleted");
        out.put("id", viewId);
        return out;
    }

    private static Map<String, Object> publicView(Map<String, Object> row) {
        Object payload = row.get("payload");
        Map<String, Object> parsed = payload instanceof Map<?, ?> ? JsonBridge.mapOf(payload) : JsonBridge.readMap(payload);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("tenant", row.get("tenant_id"));
        out.put("name", row.get("name"));
        out.put("payload", parsed == null ? new LinkedHashMap<>() : parsed);
        out.put("createdAt", row.get("created_at") == null ? null : String.valueOf(row.get("created_at")));
        out.put("updatedAt", row.get("updated_at") == null ? null : String.valueOf(row.get("updated_at")));
        return out;
    }

    // ------------------------------------------------------------------
    // 查询构造
    // ------------------------------------------------------------------
    /** 查询条件构造：检索页与异步导出共用，避免两处过滤口径漂移。 */
    static List<Object> buildMust(Map<String, Object> timeRange, Map<String, Object> filters,
                                  boolean keywordFulltext) {
        List<Object> must = new ArrayList<>();
        if (timeRange != null && !timeRange.isEmpty()) {
            String from = str(timeRange.get("from"));
            String to = str(timeRange.get("to"));
            if (!from.isEmpty() || !to.isEmpty()) {
                Map<String, Object> clause = new LinkedHashMap<>();
                if (!from.isEmpty()) {
                    clause.put("gte", from);
                }
                if (!to.isEmpty()) {
                    clause.put("lte", to);
                }
                must.add(Map.of("range", Map.of("@timestamp", clause)));
            }
        }
        if (filters != null && !filters.isEmpty()) {
            Object c = termsClause("log_class", firstPresent(filters, "logClass", "log_class"));
            if (c != null) {
                must.add(c);
            }
            c = termsClause("source_type", firstPresent(filters, "sourceType", "source_type"));
            if (c != null) {
                must.add(c);
            }
            c = termsClause("app", filters.get("app"));
            if (c != null) {
                must.add(c);
            }
            c = termsClause("level", filters.get("level"));
            if (c != null) {
                must.add(c);
            }
            c = multiTermClause("source", filters.get("source"));
            if (c != null) {
                must.add(c);
            }
            c = multiTermClause("host", filters.get("host"));
            if (c != null) {
                must.add(c);
            }
            c = multiTermClause("traceId", filters.get("traceId"));
            if (c != null) {
                must.add(c);
            }
            if (filters.get("status") != null) {
                c = multiTermClause("status", filters.get("status"));
                if (c != null) {
                    must.add(c);
                }
            }
            if (filters.get("statusGte") != null || filters.get("statusLte") != null) {
                Map<String, Object> rng = new LinkedHashMap<>();
                if (filters.get("statusGte") != null) {
                    rng.put("gte", filters.get("statusGte"));
                }
                if (filters.get("statusLte") != null) {
                    rng.put("lte", filters.get("statusLte"));
                }
                must.add(Map.of("range", Map.of("status", rng)));
            }
            String keyword = str(filters.get("keyword"));
            if (!keyword.isEmpty()) {
                List<String> fields = new ArrayList<>(List.of("message", "source", "host", "traceId"));
                if (keywordFulltext) {
                    fields.add("log");
                }
                // operator=and：ORD-20261120-9534 不能被拆词后任一词命中
                must.add(Map.of("multi_match", Map.of(
                        "query", keyword, "fields", fields, "operator", "and")));
            }
        }
        return must;
    }

    private static Object firstPresent(Map<String, Object> filters, String a, String b) {
        return filters.get(a) != null ? filters.get(a) : filters.get(b);
    }

    /** 单值 / 逗号串 / 数组三种入参统一收口，避免数组进 term 被 ES 400。 */
    private static Object termsClause(String field, Object value) {
        if (value == null || "".equals(value)) {
            return null;
        }
        if (value instanceof List<?> list) {
            List<Object> vals = new ArrayList<>();
            for (Object v : list) {
                if (v != null && !"".equals(v)) {
                    vals.add(String.valueOf(v));
                }
            }
            if (vals.isEmpty()) {
                return null;
            }
            return vals.size() == 1 ? Map.of("term", Map.of(field, vals.get(0)))
                    : Map.of("terms", Map.of(field, vals));
        }
        String text = String.valueOf(value);
        if (text.contains(",")) {
            List<String> vals = new ArrayList<>();
            for (String v : text.split(",")) {
                if (!v.trim().isEmpty()) {
                    vals.add(v.trim());
                }
            }
            if (vals.isEmpty()) {
                return null;
            }
            return vals.size() == 1 ? Map.of("term", Map.of(field, vals.get(0)))
                    : Map.of("terms", Map.of(field, vals));
        }
        return Map.of("term", Map.of(field, value));
    }

    /** 精确匹配维度：不按逗号拆、不做字符串化（来源名可能含逗号，status 可能是数值）。 */
    private static Object multiTermClause(String field, Object value) {
        if (value == null || "".equals(value)) {
            return null;
        }
        if (value instanceof List<?> list) {
            List<Object> vals = new ArrayList<>();
            for (Object v : list) {
                if (v != null && !"".equals(v)) {
                    vals.add(v);
                }
            }
            if (vals.isEmpty()) {
                return null;
            }
            return vals.size() == 1 ? Map.of("term", Map.of(field, vals.get(0)))
                    : Map.of("terms", Map.of(field, vals));
        }
        return Map.of("term", Map.of(field, value));
    }

    private static long hitTotal(Map<String, Object> resp) {
        Object total = mapOf(resp.get("hits")).get("total");
        if (total instanceof Map<?, ?> m) {
            total = m.get("value");
        }
        return total instanceof Number n ? n.longValue() : 0L;
    }

    /** ES hits.total.relation：精确计数为 eq，按窗口封顶时为 gte。 */
    static String hitTotalRelation(Map<String, Object> resp) {
        Object total = mapOf(resp.get("hits")).get("total");
        if (total instanceof Map<?, ?> m && m.get("relation") != null) {
            return String.valueOf(m.get("relation"));
        }
        return "eq";
    }

    private Map<String, Object> normalizeHit(Map<String, Object> hit, Map<String, String> code2name,
                                             Map<String, String> aliases) {
        Map<String, Object> s = mapOf(hit.get("_source"));
        String code = s.get("tenant_id") == null ? null : String.valueOf(s.get("tenant_id"));
        String source = s.get("source") == null ? null : String.valueOf(s.get("source"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", hit.get("_id"));
        out.put("ts", s.get("@timestamp"));          // 原始 UTC 时间戳，供上下文检索锚定
        out.put("time", toLocal(s.get("@timestamp")));
        out.put("level", s.get("level"));
        out.put("source", s.get("source"));
        out.put("sourceName", aliases.getOrDefault(source, source));
        out.put("host", s.get("host"));
        out.put("traceId", s.get("traceId"));
        out.put("message", s.get("message"));
        out.put("status", s.get("status"));
        out.put("tenant_id", code);
        out.put("tenant", code2name.getOrDefault(code, code));
        out.put("raw", s.get("raw"));
        out.put("log", s.get("log"));
        out.put("log_class", s.get("log_class"));
        out.put("source_type", s.get("source_type"));
        out.put("app", s.get("app"));
        out.put("instance", s.get("instance"));
        out.put("facility", s.get("facility"));
        out.put("severity", s.get("severity"));
        out.put("attrs", s.get("attrs"));
        for (String k : EXTRA_FIELDS) {
            if (s.get(k) != null) {
                out.put(k, s.get(k));
            }
        }
        return out;
    }

    /** 数据源显示名：source_key → display_name（与「数据接入 → 数据源」同一张表）。 */
    /** 租户目录（code→name 展示用）短缓存：TTL 由检索设置控制。 */
    private List<Map<String, String>> tenantDirectory() {
        long now = System.currentTimeMillis();
        long ttl = runtimePolicy.current().metaTtlMs();
        List<Map<String, String>> cur = tenantDir;
        if (!cur.isEmpty() && ttl > 0 && now - tenantDirAt < ttl) {
            return cur;
        }
        List<Map<String, String>> loaded = security.tenantDirectory();
        if (loaded != null) {
            tenantDir = loaded;
            tenantDirAt = now;
            return loaded;
        }
        return List.of();
    }

    private Map<String, String> tenantNames() {
        long now = System.currentTimeMillis();
        long ttl = runtimePolicy.current().metaTtlMs();
        Map<String, String> cur = tenantNameCache;
        if (!cur.isEmpty() && ttl > 0 && now - tenantNamesAt < ttl) {
            return cur;
        }
        Map<String, String> m = new LinkedHashMap<>();
        for (Map<String, String> t : tenantDirectory()) {
            m.put(t.get("code"), t.get("name"));
        }
        tenantNameCache = m;
        tenantNamesAt = now;
        return m;
    }

    private Map<String, String> sourceAliases(String tenant) {
        String key = tenant == null ? "" : tenant;
        long now = System.currentTimeMillis();
        long ttl = runtimePolicy.current().metaTtlMs();
        CachedAliases hit = aliasCache.get(key);
        if (hit != null && ttl > 0 && now - hit.at < ttl) {
            return hit.names;
        }
        Map<String, String> out = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = (tenant == null || tenant.isEmpty() || "all".equals(tenant))
                    ? jdbc.queryForList("SELECT source_key, display_name FROM data_sources "
                    + "WHERE display_name IS NOT NULL AND display_name <> ''")
                    : jdbc.queryForList("SELECT source_key, display_name FROM data_sources "
                    + "WHERE tenant IN (?, 'all') AND display_name IS NOT NULL AND display_name <> ''", tenant);
            for (Map<String, Object> r : rows) {
                out.put(String.valueOf(r.get("source_key")), String.valueOf(r.get("display_name")));
            }
        } catch (RuntimeException ex) {
            log.warn("数据源别名加载跳过（使用原始来源标识）：{}", ex.getMessage());
        }
        aliasCache.put(key, new CachedAliases(out, now));
        return out;
    }

    // ------------------------------------------------------------------
    // 租户虚拟维度翻译
    // ------------------------------------------------------------------
    private static String stripLiterals(String text) {
        List<String> segs = splitLiterals(text);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segs.size(); i++) {
            sb.append(i % 2 == 0 ? segs.get(i) : "''");
        }
        return sb.toString();
    }

    private static List<String> splitLiterals(String text) {
        List<String> segs = new ArrayList<>();
        Matcher m = LITERAL_SPLIT.matcher(text == null ? "" : text);
        int last = 0;
        while (m.find()) {
            segs.add(text.substring(last, m.start()));
            segs.add(m.group(0));
            last = m.end();
        }
        segs.add(text == null ? "" : text.substring(last));
        return segs;
    }

    private static String mapOutsideLiterals(String text, java.util.function.UnaryOperator<String> fn) {
        List<String> segs = splitLiterals(text);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segs.size(); i++) {
            sb.append(i % 2 == 0 ? fn.apply(segs.get(i)) : segs.get(i));
        }
        return sb.toString();
    }

    static String rewriteTenantDimension(String stmt, List<Map<String, String>> directory) {
        Map<String, String> name2code = new LinkedHashMap<>();
        for (Map<String, String> t : directory) {
            if (t.get("name") != null && !t.get("name").isEmpty()) {
                name2code.put(t.get("name"), t.get("code"));
            }
        }
        String out = mapOutsideLiterals(stmt, s -> TENANT_ALIAS.matcher(s).replaceAll("tenant_id"));
        if (name2code.isEmpty()) {
            return out;
        }
        Matcher m = TENANT_CMP.matcher(out);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String whole = m.group(0);
            String value = m.group(1);
            Matcher q = QUOTED.matcher(value);
            StringBuilder nv = new StringBuilder();
            while (q.find()) {
                String inner = q.group(1);
                q.appendReplacement(nv, Matcher.quoteReplacement(
                        name2code.containsKey(inner) ? "'" + name2code.get(inner) + "'" : q.group(0)));
            }
            q.appendTail(nv);
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    whole.substring(0, whole.length() - value.length()) + nv));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 结果 tenant_id 列改名 tenant，并把编码换回中文名。 */
    static Map<String, Object> localizeTenantColumns(Map<String, Object> data,
                                                     List<Map<String, String>> directory) {
        List<Object> schema = listOf(data.get("schema"));
        int idx = -1;
        for (int i = 0; i < schema.size(); i++) {
            if ("tenant_id".equals(String.valueOf(mapOf(schema.get(i)).get("name")))) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            return data;
        }
        Map<String, String> code2name = new LinkedHashMap<>();
        for (Map<String, String> t : directory) {
            if (t.get("name") != null && !t.get("name").isEmpty()) {
                code2name.put(t.get("code"), t.get("name"));
            }
        }
        Map<String, Object> col = new LinkedHashMap<>(mapOf(schema.get(idx)));
        col.put("name", "tenant");
        schema.set(idx, col);
        for (Object rowObj : listOf(data.get("datarows"))) {
            List<?> row = (List<?>) rowObj;
            if (idx < row.size() && row.get(idx) instanceof String code && code2name.containsKey(code)) {
                ((List<Object>) row).set(idx, code2name.get(code));
            }
        }
        data.put("schema", schema);
        return data;
    }

    // ------------------------------------------------------------------
    // 时间与指标
    // ------------------------------------------------------------------
    /** ES @timestamp（UTC ISO）→ 东八区 'YYYY-MM-DD HH:MM:SS'，前端直接展示。 */
    static Object toLocal(Object ts) {
        if (ts == null || "".equals(ts)) {
            return ts;
        }
        try {
            Instant instant;
            if (ts instanceof java.util.Date d) {
                instant = d.toInstant();
            } else if (ts instanceof OffsetDateTime odt) {
                instant = odt.toInstant();
            } else {
                String s = String.valueOf(ts).replace("Z", "+00:00");
                instant = OffsetDateTime.parse(s).toInstant();
            }
            return LOCAL_FMT.format(instant.atZone(CST));
        } catch (DateTimeParseException | IllegalArgumentException ex) {
            return ts;
        }
    }

    /** 时间范围 → 独立 PPL where 段；@timestamp 必须用带 Z 的 UTC 字面量。 */
    private static String pplTimeFilter(Map<String, Object> timeRange) {
        if (timeRange == null || timeRange.isEmpty()) {
            return null;
        }
        List<String> conds = new ArrayList<>();
        String[][] pairs = {{"from", ">="}, {"to", "<="}};
        for (String[] pair : pairs) {
            Object raw = timeRange.get(pair[0]);
            if (raw == null || "".equals(raw)) {
                continue;
            }
            try {
                String s = String.valueOf(raw).replace("Z", "+00:00");
                Instant instant;
                try {
                    instant = OffsetDateTime.parse(s).toInstant();
                } catch (DateTimeParseException naive) {
                    // 无时区按东八区解释（与 Python ppl_time_filter 一致）
                    instant = java.time.LocalDateTime.parse(s).atZone(CST).toInstant();
                }
                conds.add("@timestamp " + pair[1] + " '" + UTC_MILLIS.format(instant) + "'");
            } catch (DateTimeParseException ex) {
                throw BizException.badRequest("timeRange." + pair[0] + " 不是合法的 ISO 时间：" + raw);
            }
        }
        return conds.isEmpty() ? null : "where " + String.join(" and ", conds);
    }

    /** 聚合分组上限：composite 单页 1000，按 after_key 循环取到该上限为止。 */
    private static final int PPL_STATS_MAX_GROUPS =
            (int) doubleEnv("PPL_STATS_MAX_GROUPS", 10000);
    /** 分组翻页总耗时预算：避免大基数分组把一次查询拖成上百次往返。 */
    private static final long PPL_STATS_MAX_MS =
            (long) doubleEnv("PPL_STATS_MAX_MS", 3000);

    private record CompositePage(Map<String, Object> resp, boolean truncated) {
    }

    /**
     * stats by 分组翻页：composite 聚合单页最多 1000 组，之前只取第一页，
     * 分组数过千时结果静默截断。这里按 after_key 循环汇总，到达上限才停并标记 truncated。
     */
    @SuppressWarnings("unchecked")
    private CompositePage searchComposite(String idx, Map<String, Object> body, Map<String, Object> built) {
        Map<String, Object> resp = es.search(idx, body);
        Map<String, Object> aggs = mapOf(built.get("aggs"));
        if (!aggs.containsKey("groupby")) {
            return new CompositePage(resp, false);
        }
        List<Object> all = new ArrayList<>();
        boolean truncated = false;
        long deadline = System.currentTimeMillis() + PPL_STATS_MAX_MS;
        for (int i = 0; i < 100; i++) {
            if (i > 0 && System.currentTimeMillis() > deadline) {
                truncated = true;
                log.debug("PPL 分组翻页超过 {} ms，已返回前 {} 组", PPL_STATS_MAX_MS, all.size());
                break;
            }
            Map<String, Object> groupby = mapOf(mapOf(resp.get("aggregations")).get("groupby"));
            List<Object> buckets = listOf(groupby.get("buckets"));
            int remain = PPL_STATS_MAX_GROUPS - all.size();
            if (buckets.size() > remain) {
                all.addAll(buckets.subList(0, Math.max(remain, 0)));
                truncated = true;
                break;
            }
            all.addAll(buckets);
            Map<String, Object> after = mapOf(groupby.get("after_key"));
            if (after.isEmpty() || buckets.isEmpty() || all.size() >= PPL_STATS_MAX_GROUPS) {
                truncated = all.size() >= PPL_STATS_MAX_GROUPS;
                break;
            }
            Map<String, Object> gb = new LinkedHashMap<>(mapOf(aggs.get("groupby")));
            Map<String, Object> comp = new LinkedHashMap<>(mapOf(gb.get("composite")));
            comp.put("after", after);
            gb.put("composite", comp);
            Map<String, Object> aggsNext = new LinkedHashMap<>(aggs);
            aggsNext.put("groupby", gb);
            Map<String, Object> next = new LinkedHashMap<>(body);
            next.put("aggs", aggsNext);
            next.put("size", 0);
            resp = es.search(idx, next);
            body = next;
        }
        Map<String, Object> merged = new LinkedHashMap<>(resp);
        Map<String, Object> aggMerged = new LinkedHashMap<>(mapOf(resp.get("aggregations")));
        Map<String, Object> gbMerged = new LinkedHashMap<>(mapOf(aggMerged.get("groupby")));
        gbMerged.put("buckets", all);
        aggMerged.put("groupby", gbMerged);
        merged.put("aggregations", aggMerged);
        return new CompositePage(merged, truncated);
    }

    /** 检索指标：只做入队，写 ES 由后台单线程完成（队列满丢弃并计数，不影响检索结果）。 */
    private void recordMetric(String tenant, String idx, String kind, double latencyMs, boolean ok) {
        if (!metricsEnabled || metricsPrefix.isEmpty()) {
            return;
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("timestamp", UTC_MILLIS.format(Instant.now()));
        doc.put("latency_ms", latencyMs);
        doc.put("tenant", tenant);
        doc.put("indices", idx);
        doc.put("engine", "elasticsearch");
        doc.put("kind", kind);
        doc.put("ok", ok);
        if (!metricQueue.offer(doc)) {
            metricDropped.incrementAndGet();
        }
    }

    private void writeMetricNow(Map<String, Object> doc) {
        try {
            String index = metricsPrefix + "-" + LOCAL_FMT.format(Instant.now().atZone(CST))
                    .substring(0, 10).replace("-", ".");
            if (!metricsReady.containsKey(index)) {
                ensureMetricsPolicy();
                Map<String, Object> settings = new LinkedHashMap<>();
                settings.put("number_of_shards", 1);
                settings.put("number_of_replicas", 0);
                settings.put("index.lifecycle.name", "ruilog-metrics-30d");
                Map<String, Object> mapping = Map.of(
                        "settings", settings,
                        "mappings", Map.of("properties", Map.of(
                                "timestamp", Map.of("type", "date"),
                                "latency_ms", Map.of("type", "double"),
                                "tenant", Map.of("type", "keyword"),
                                "indices", Map.of("type", "keyword"),
                                "engine", Map.of("type", "keyword"),
                                "kind", Map.of("type", "keyword"),
                                "ok", Map.of("type", "boolean"))));
                try {
                    es.put("/" + index, mapping);
                } catch (RuntimeException ex) {
                    // 400 = 已存在；其他错误也只尝试一次，避免每次指标都建索引
                }
                metricsReady.put(index, true);
            }
            es.post("/" + index + "/_doc", doc, null);
            metricWritten.incrementAndGet();
        } catch (RuntimeException ex) {
            // 指标写失败不能影响检索，最多留一条告警
            metricDropped.incrementAndGet();
        }
    }

    /** 指标索引 30 天删除，避免 ruilog-metrics-* 无限增长。 */
    private void ensureMetricsPolicy() {
        if (!metricsPolicyReady.compareAndSet(false, true)) {
            return;
        }
        try {
            Map<String, Object> policy = Map.of("policy", Map.of("phases", Map.of(
                    "hot", Map.of("min_age", "0ms", "actions", Map.of()),
                    "delete", Map.of("min_age", "30d", "actions", Map.of("delete", Map.of())))));
            es.put("/_ilm/policy/ruilog-metrics-30d", policy);
        } catch (RuntimeException ex) {
            metricsPolicyReady.set(false);
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------
    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static int intOf(Object v, int fallback) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null || "".equals(v) ? fallback : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> listOf(Object v) {
        return v instanceof List<?> l ? (List<Object>) l : new ArrayList<>();
    }

    /** 简化 JSON 桥：避免 search 模块额外依赖 ingest 的工具类。 */
    static final class JsonBridge {
        private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .configure(com.fasterxml.jackson.databind.DeserializationFeature
                                .FAIL_ON_UNKNOWN_PROPERTIES, false);

        static String write(Object value) {
            try {
                return MAPPER.writeValueAsString(value);
            } catch (Exception ex) {
                throw new IllegalStateException("JSON 序列化失败", ex);
            }
        }

        static Map<String, Object> readMap(Object text) {
            if (text == null) {
                return new LinkedHashMap<>();
            }
            if (text instanceof Map<?, ?> m) {
                return mapOf(m);
            }
            try {
                return MAPPER.readValue(String.valueOf(text),
                        new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {
                        });
            } catch (Exception ex) {
                return new LinkedHashMap<>();
            }
        }

        @SuppressWarnings("unchecked")
        static Map<String, Object> mapOf(Object v) {
            return v instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
        }
    }
}
