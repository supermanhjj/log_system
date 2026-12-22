package com.nari.ruilog.ingest.web;

import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.db.IngestDb;
import com.nari.ruilog.ingest.es.EsClient;
import com.nari.ruilog.ingest.index.IndexManager;
import com.nari.ruilog.ingest.mq.IngestFallbackWriter;
import com.nari.ruilog.ingest.mq.MqConsumer;
import com.nari.ruilog.ingest.mq.MqRouter;
import com.nari.ruilog.ingest.pipeline.Pipeline;
import com.nari.ruilog.ingest.pipeline.PipelineStore;
import com.nari.ruilog.ingest.schema.LogSchema;
import com.nari.ruilog.ingest.security.IngestSecurity;
import com.nari.ruilog.ingest.source.MqHealth;
import com.nari.ruilog.ingest.source.SourceService;
import com.nari.ruilog.ingest.source.TenantResolver;
import com.nari.ruilog.ingest.storage.ChWriter;
import com.nari.ruilog.ingest.util.Json;
import com.nari.ruilog.ingest.util.Times;

/**
 * 数据面 + 数据源管理（Python ingest-service main.py 的端点逐条移植）。
 *
 * <p>写入链路：租户归属必须在入口定死，没有 logs-unknown 兜底桶；
 * 应用直报按凭证绑定租户，采集器通道按 namespace/hosts/文件名推导。
 */
@RestController
public class IngestController {

    private static final Logger log = LoggerFactory.getLogger(IngestController.class);
    private static final Logger logBiz = LoggerFactory.getLogger("biz." + IngestController.class.getName());

    private static final List<String> TIME_KEYS =
            List.of("@timestamp", "time", "timestamp", "ts", "event_time", "date");

    private static final int MAX_BATCH = Env.getInt("INGEST_MAX_BATCH", 1000);
    private static final int MAX_PAYLOAD = Env.getInt("INGEST_MAX_PAYLOAD", 50000);
    /** 单请求体上限（字节）：与网关 client_max_body_size 对齐，超限直接给准确原因，不让网关先甩 413。 */
    private static final long MAX_BODY_BYTES = Math.max(1,
            Env.getInt("INGEST_MAX_BODY_MB", 64)) * 1024L * 1024L;
    /** 消费专用实例：只跑 MQ 消费，不对外提供写入入口（角色见 INGEST_ROLE）。 */
    private static final boolean CONSUMER_ONLY = MqConsumer.consumerOnly();

    private final IngestSecurity security;
    private final SourceService sources;
    private final TenantResolver tenants;
    private final Pipeline pipeline;
    private final PipelineStore pipelineStore;
    private final EsClient es;
    private final IndexManager index;
    private final MqRouter mq;
    private final MqHealth mqHealth;
    private final MqConsumer consumer;
    private final ChWriter ch;
    private final IngestDb db;
    private final Backpressure backpressure;
    private final TenantGuard guard;
    private final IngestFallbackWriter fallback;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    private volatile long mqFailLogAt;

    public IngestController(IngestSecurity security, SourceService sources, TenantResolver tenants,
                            Pipeline pipeline, PipelineStore pipelineStore, EsClient es, IndexManager index,
                            MqRouter mq, MqHealth mqHealth, MqConsumer consumer, ChWriter ch, IngestDb db,
                            Backpressure backpressure, TenantGuard guard, IngestFallbackWriter fallback) {
        this.security = security;
        this.sources = sources;
        this.tenants = tenants;
        this.pipeline = pipeline;
        this.pipelineStore = pipelineStore;
        this.es = es;
        this.index = index;
        this.mq = mq;
        this.mqHealth = mqHealth;
        this.consumer = consumer;
        this.ch = ch;
        this.db = db;
        this.backpressure = backpressure;
        this.guard = guard;
        this.fallback = fallback;
    }

    // ------------------------------------------------------------------
    // 基础
    // ------------------------------------------------------------------
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("service", "ingest-service");
        out.put("role", CONSUMER_ONLY ? "consumer" : "ingest");
        out.put("storageMode", mq.mode());
        // storageMode 是"直写 / 双写 / 走 MQ"的旧口径，华为云 MQ 是 ActiveMQ 而非 Kafka，
        // 单独暴露真实后端，避免看健康检查时误以为在跑 Kafka。
        out.put("mqBackend", mq.backend());
        out.put("pipeline", pipeline.health());
        Map<String, Object> kw = new LinkedHashMap<>(mq.health());
        kw.put("mode", mq.mode());
        kw.put("topic", mq.topicFor());
        out.put("kafkaWriter", kw);
        out.put("mqConsumer", consumer.health());
        out.put("mq", mqHealth.snapshot());
        out.put("backpressure", backpressure.health());
        out.put("fallbackWriter", fallback.health());
        out.put("mqReceipt", mq.receiptStats());
        out.put("tenantGuard", guard.health());
        return out;
    }

    @GetMapping("/")
    public Map<String, Object> root() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("service", "ingest-service");
        out.put("docs", "/docs");
        out.put("endpoints", List.of("/ingest (通用日志写入)", "/meta", "/sources (自动发现 + 配置合并)",
                "/sources/{key}", "/sources/test", "/sources/batch-status", "/export", "/settings"));
        return out;
    }

    // ------------------------------------------------------------------
    // 数据面：POST /ingest
    // ------------------------------------------------------------------
    @PostMapping("/ingest")
    public Map<String, Object> ingest(@RequestBody Map<String, Object> payload,
                                      @RequestHeader(value = "Authorization", required = false) String authorization,
                                      @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                                      @RequestHeader(value = "Content-Length", required = false) String contentLength) {
        guardBodySize(contentLength);
        if (CONSUMER_ONLY) {
            throw new BizException(503, "当前实例仅运行 MQ 消费端（CONSUMER_ONLY=true），不接收写入，请调用接入实例");
        }
        Object raw = payload.get("records");
        if (raw == null) {
            raw = payload.get("logs");
        }
        List<Object> records = new ArrayList<>();
        if (raw == null) {
            if (payload.containsKey("message") || payload.containsKey("msg") || payload.containsKey("raw")) {
                records.add(payload);
            }
        } else if (raw instanceof List<?> list) {
            records.addAll(list);
        } else {
            throw BizException.badRequest("records 不能为空（需为非空数组或单条日志对象）");
        }
        if (records.isEmpty()) {
            throw BizException.badRequest("records 不能为空（需为非空数组或单条日志对象）");
        }
        if (records.size() > MAX_BATCH) {
            throw BizException.badRequest("单批最多 " + MAX_BATCH + " 条，请拆分后再发送");
        }

        String tenant;
        if (apiKey != null && !apiKey.isBlank()) {
            String keyTenant = security.tenantByApiKey(apiKey);
            if (keyTenant == null) {
                throw BizException.unauthorized("API Key 无效");
            }
            tenant = security.tenantEnabled(keyTenant) ? keyTenant : "";
        } else {
            IngestSecurity.Identity identity = security.currentIdentity(authorization);
            tenant = security.resolveIngestTenant(identity, LogSchema.str(payload.get("tenant")));
        }
        if (tenant.isEmpty()) {
            throw BizException.badRequest("无法判定租户：请在请求体指定 tenant，或使用绑定了有效租户的 API Key");
        }

        // 准入前置：额度/限速/背压都在解析之前判，被拒的请求不再白烧解析与富化 CPU
        guard.admit(tenant, records.size());
        Backpressure.Permit permit = backpressure.acquire(records.size());
        try {
            List<Map<String, Object>> recs = new ArrayList<>();
            for (Object o : records) {
                if (o instanceof Map<?, ?> m) {
                    recs.add(Json.mapOf(m));
                }
            }
            List<Map<String, Object>> docs = new ArrayList<>();
            for (Map<String, Object> r : LogSchema.mergeContinuations(recs)) {
                docs.add(normalizeRecord(r, tenant));
            }
            if (docs.isEmpty()) {
                throw BizException.badRequest("records 中没有有效的日志对象");
            }
            pipeline.process(docs, tenant);
            return writeAdmitted(docs, tenant);
        } finally {
            permit.close();
        }
    }

    /** 请求体超限时给出可读原因；Content-Length 缺失（分块传输）则交给容器兜底。 */
    private static void guardBodySize(String contentLength) {
        if (contentLength == null || contentLength.isBlank()) {
            return;
        }
        try {
            long len = Long.parseLong(contentLength.trim());
            if (len > MAX_BODY_BYTES) {
                throw new BizException(413, "单请求体 " + (len / 1024 / 1024) + "MB 超过上限 "
                        + (MAX_BODY_BYTES / 1024 / 1024) + "MB，请减小采集批大小或拆成多次上报");
            }
        } catch (NumberFormatException ignore) {
            // 非数字交给容器处理
        }
    }

    /** 已拿到背压名额后的实际写入：ES / MQ / CH 任一路成功即算受理。 */
    private Map<String, Object> writeAdmitted(List<Map<String, Object>> docs, String tenant) {
        Map<String, Object> written = new LinkedHashMap<>();
        written.put("elasticsearch", false);
        written.put("opensearch", false);
        written.put("kafka", false);
        written.put("clickhouse", false);
        List<String> errors = new ArrayList<>();
        String idx = "logs-" + tenant + "-write";

        if (mq.useOpensearch()) {
            try {
                idx = index.ensureWriteTarget(es, tenant);
                es.bulk(actions(idx, docs));
                written.put("elasticsearch", true);
                written.put("opensearch", true);
            } catch (RuntimeException ex) {
                errors.add("opensearch: " + ex.getMessage());
            }
        }
        if (mq.useKafka()) {
            try {
                mq.publish(docs, tenant);
                written.put("mq", true);
                mqHealth.noteSuccess(db::exec);
            } catch (RuntimeException ex) {
                String backend = mq.backend();
                errors.add(backend + ": " + ex.getMessage());
                mqHealth.noteFailure(backend, ex.getClass().getSimpleName() + ": " + ex.getMessage(), db::exec);
                long now = System.currentTimeMillis() / 1000;
                if (now - mqFailLogAt >= 30) {
                    mqFailLogAt = now;
                    logBiz.warn("MQ 写入失败：{} 不可用，改走直写队列（后台异步落 ES），原因 {}: {}",
                            backend, ex.getClass().getSimpleName(), ex.getMessage());
                }
                if (fallback.offer(tenant, idx, docs)) {
                    written.put("elasticsearch", true);
                    written.put("opensearch", true);
                    written.put("fallback", "queued");
                } else {
                    errors.add("opensearch: 降级队列已满，请稍后重试");
                }
            }
        }
        if (ch.enabled() && !"kafka".equals(mq.mode())) {
            try {
                ch.publish(docs, tenant);
                written.put("clickhouse", true);
            } catch (RuntimeException ex) {
                errors.add("clickhouse: " + ex.getMessage());
            }
        }
        boolean any = written.values().stream().anyMatch(v -> Boolean.TRUE.equals(v));
        if (!errors.isEmpty() && !any) {
            throw new BizException(502, String.join("; ", errors.subList(0, Math.min(5, errors.size()))));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", any);
        out.put("accepted", docs.size());
        out.put("tenant", tenant);
        out.put("index", idx);
        out.put("written", written);
        out.put("storageMode", mq.mode());
        out.putAll(mqHealth.statusFields());
        out.put("message", Boolean.TRUE.equals(written.get("elasticsearch"))
                ? "已写入 " + idx : "已写入 MQ（由内置消费端/Flink 落 Elasticsearch/ClickHouse）");
        return out;
    }

    private static List<Map<String, Object>> actions(String idx, List<Map<String, Object>> docs) {
        List<Map<String, Object>> out = new ArrayList<>(docs.size());
        for (Map<String, Object> d : docs) {
            String id = LogSchema.str(d.get("event_id"));
            if (id.isEmpty()) {
                out.add(Map.of("_index", idx, "_source", d));
            } else {
                out.add(Map.of("_index", idx, "_id", id, "_source", d));
            }
        }
        return out;
    }

    /** 时间归一化 + 租户强制覆盖 + 日志语义归一（字段顺序与 Python 一致）。 */
    public static Map<String, Object> normalizeRecord(Map<String, Object> rec, String tenant) {
        Map<String, Object> doc = new LinkedHashMap<>(rec);
        Object rawTs = null;
        for (String k : TIME_KEYS) {
            Object v = doc.get(k);
            if (v != null && !"".equals(v)) {
                rawTs = v;
                break;
            }
        }
        String iso = Times.toIsoUtc(rawTs);
        if (iso == null) {
            iso = Times.isoUtcNow();
        }
        doc.put("@timestamp", iso);
        for (String k : TIME_KEYS) {
            if (!"@timestamp".equals(k)) {
                doc.remove(k);
            }
        }
        try {
            doc = LogSchema.normalize(doc);
        } catch (RuntimeException ex) {
            log.warn("日志归一化失败，已保留原始记录：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
        if (!tenant.isEmpty()) {
            doc.put("tenant_id", tenant);
        }
        if (LogSchema.str(doc.get("event_id")).isEmpty()) {
            doc.put("event_id", LogSchema.eventId(doc, tenant));
        }
        return doc;
    }

    // ------------------------------------------------------------------
    // 采集器通道：POST /ingest/collector
    // ------------------------------------------------------------------
    @PostMapping("/ingest/collector")
    public Map<String, Object> ingestCollector(@RequestBody List<Object> records,
                                               @RequestHeader(value = "X-Collector-Key", required = false) String key) {
        if (CONSUMER_ONLY) {
            throw new BizException(503, "当前实例仅运行 MQ 消费端（CONSUMER_ONLY=true），不接收采集上报，请调用接入实例");
        }
        TenantResolver.Collector collector = tenants.authorizeCollector(key);
        if (collector == null) {
            throw BizException.unauthorized("采集器凭证无效");
        }
        long t0 = System.nanoTime();
        if (records == null || records.isEmpty()) {
            throw BizException.badRequest("records 不能为空");
        }
        if (records.size() > MAX_PAYLOAD) {
            throw new BizException(413, "单次上报超过 " + MAX_PAYLOAD + " 条，请减小采集批大小");
        }
        Set<String> known = tenants.knownTenants();
        Map<String, List<Map<String, Object>>> rawBuckets = new LinkedHashMap<>();
        int rejected = 0;
        int mismatches = 0;
        int unassigned = 0;
        Map<String, Integer> reasons = new LinkedHashMap<>();
        List<Map<String, Object>> samples = new ArrayList<>();

        for (Object o : records) {
            if (!(o instanceof Map<?, ?> m)) {
                rejected++;
                continue;
            }
            Map<String, Object> rec = Json.mapOf(m);
            TenantResolver.Decision decision = tenants.derive(rec, collector);
            if ("out_of_scope".equals(decision.action())) {
                rejected++;
                continue;
            }
            if ("mismatch".equals(decision.action())) {
                mismatches++;
            }
            String tenant = decision.tenant();
            if (tenant.isEmpty() || !known.contains(tenant)) {
                // 归属不清晰就拒收：宁可少采，也不制造归属不明的数据
                unassigned++;
                String why = tenants.rejectReason(rec, tenant, known);
                reasons.merge(why, 1, Integer::sum);
                if (samples.size() < 5) {
                    Map<String, Object> sample = new LinkedHashMap<>();
                    sample.put("reason", why);
                    sample.put("host", LogSchema.truncate(LogSchema.str(rec.get("host")), 64));
                    sample.put("srcFile", LogSchema.truncate(LogSchema.str(rec.get("src_file")), 200));
                    samples.add(sample);
                }
                continue;
            }
            rawBuckets.computeIfAbsent(tenant, k -> new ArrayList<>()).add(rec);
        }

        // 准入前置：先按租户做额度/限速，按原始条数取背压名额，再合并归一化与富化；
        // 超限的 flush 直接 429，不再消耗解析 CPU
        int rawTotal = rawBuckets.values().stream().mapToInt(List::size).sum();
        for (Map.Entry<String, List<Map<String, Object>>> e : rawBuckets.entrySet()) {
            guard.admit(e.getKey(), e.getValue().size());
        }
        Backpressure.Permit permit = backpressure.acquire(rawTotal);

        // 先合并续行再归一化：堆栈续行必须紧邻上一条才有意义，归一化会改写 message
        Map<String, List<Map<String, Object>>> buckets = new LinkedHashMap<>();
        int emptyDropped = 0;
        int accepted = 0;
        int kafkaOk = 0;
        int osOk = 0;
        int chOk = 0;
        List<String> errors = new ArrayList<>();
        try {
            for (Map.Entry<String, List<Map<String, Object>>> e : rawBuckets.entrySet()) {
                List<Map<String, Object>> docs = new ArrayList<>();
                for (Map<String, Object> r : LogSchema.mergeContinuations(e.getValue())) {
                    // 空行 / 半截行不入库：既不产生可检索内容，又会制造空 source 的伪数据源
                    if (LogSchema.isContentless(r)) {
                        emptyDropped++;
                        continue;
                    }
                    docs.add(normalizeRecord(r, e.getKey()));
                }
                buckets.put(e.getKey(), docs);
            }
            for (Map.Entry<String, List<Map<String, Object>>> e : buckets.entrySet()) {
                pipeline.process(e.getValue(), e.getKey());
            }

            for (Map.Entry<String, List<Map<String, Object>>> e : buckets.entrySet()) {
                String tenant = e.getKey();
                List<Map<String, Object>> docs = e.getValue();
                // 采集器一次 flush 可能上千条：按 MAX_BATCH 分片，避免单批过大整批被拒
                for (int i = 0; i < docs.size(); i += MAX_BATCH) {
                    List<Map<String, Object>> part = docs.subList(i, Math.min(docs.size(), i + MAX_BATCH));
                    if (mq.useOpensearch()) {
                        try {
                            String idx = index.ensureWriteTarget(es, tenant);
                            es.bulk(actions(idx, part));
                            osOk += part.size();
                        } catch (RuntimeException ex) {
                            errors.add("opensearch[" + tenant + "]: " + ex.getMessage());
                        }
                    }
                    if (mq.useKafka()) {
                        try {
                            kafkaOk += mq.publish(part, tenant);
                            mqHealth.noteSuccess(db::exec);
                        } catch (RuntimeException ex) {
                            String backend = mq.backend();
                            errors.add(backend + "[" + tenant + "]: " + ex.getMessage());
                            mqHealth.noteFailure(backend,
                                    ex.getClass().getSimpleName() + ": " + ex.getMessage(), db::exec);
                            long now = System.currentTimeMillis() / 1000;
                            if (now - mqFailLogAt >= 30) {
                                mqFailLogAt = now;
                                logBiz.warn("MQ 写入失败：{} 不可用，已降级直写 Elasticsearch，原因 {}: {}",
                                        backend, ex.getClass().getSimpleName(), ex.getMessage());
                            }
                            try {
                                String idx = index.ensureWriteTarget(es, tenant);
                                es.bulk(actions(idx, part));
                                osOk += part.size();
                            } catch (RuntimeException ex2) {
                                errors.add("opensearch[" + tenant + "]: " + ex2.getMessage());
                            }
                        }
                    }
                    if (ch.enabled()) {
                        try {
                            chOk += ch.publish(part, tenant);
                        } catch (RuntimeException ex) {
                            errors.add("clickhouse[" + tenant + "]: " + ex.getMessage());
                        }
                    }
                    accepted += part.size();
                }
            }
        } finally {
            permit.close();
        }
        if (!errors.isEmpty() && osOk == 0 && kafkaOk == 0 && chOk == 0) {
            throw new BizException(502, String.join("; ", errors.subList(0, Math.min(5, errors.size()))));
        }

        if (unassigned > 0) {
            StringBuilder detail = new StringBuilder();
            int n = 0;
            for (Map.Entry<String, Integer> r : reasons.entrySet()) {
                if (n++ >= 3) {
                    break;
                }
                if (detail.length() > 0) {
                    detail.append("；");
                }
                detail.append(r.getKey()).append("（").append(r.getValue()).append(" 条）");
            }
            logBiz.warn("采集器上报 {} 条日志无法归属租户，已拒收，请补齐归属配置：{}", unassigned, detail);
        }

        Map<String, Object> written = new LinkedHashMap<>();
        written.put("elasticsearch", osOk);
        written.put("opensearch", osOk);
        written.put("kafka", kafkaOk);
        written.put("clickhouse", chOk);
        Map<String, Object> byTenant = new LinkedHashMap<>();
        buckets.forEach((k, v) -> byTenant.put(k, v.size()));
        StringBuilder message = new StringBuilder("已按服务端推导的租户写入");
        if (mismatches > 0) {
            message.append("，").append(mismatches).append(" 条注入租户与推导冲突已纠正");
        }
        if (rejected > 0) {
            message.append("，").append(rejected).append(" 条越出采集器租户白名单被拒收");
        }
        if (unassigned > 0) {
            message.append("，").append(unassigned).append(" 条无法归属已拒收（详见 rejectReasons）");
        }
        if (emptyDropped > 0) {
            message.append("，").append(emptyDropped).append(" 条空内容（空行/半截行）已丢弃");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", osOk > 0 || kafkaOk > 0 || chOk > 0);
        out.put("accepted", accepted);
        out.put("rejected", rejected + unassigned);
        out.put("tenantMismatches", mismatches);
        out.put("emptyDropped", emptyDropped);
        out.put("written", written);
        out.put("storageMode", mq.mode());
        out.putAll(mqHealth.statusFields());
        out.put("byTenant", byTenant);
        out.put("unassigned", unassigned);
        out.put("rejectReasons", reasons);
        out.put("rejectSamples", samples);
        out.put("message", message.toString());
        out.put("durationMs", Math.round((System.nanoTime() - t0) / 100000.0) / 10.0);
        return out;
    }

    // ------------------------------------------------------------------
    // 元信息与设置
    // ------------------------------------------------------------------
    @GetMapping("/meta")
    public Map<String, Object> meta(@RequestParam(required = false) String tenant,
                                    @RequestHeader(value = "Authorization", required = false) String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, tenant);
        String idx = SourceService.indexFor(t, "");
        Map<String, String> fields = sources.fieldsFor(idx);
        Map<String, Object> settings = sources.loadSettings();
        Map<String, String> auto = sources.detectRoles(fields);
        List<String> aggregatable = new ArrayList<>();
        for (String f : fields.keySet()) {
            if (SourceService.aggField(fields, f) != null) {
                aggregatable.add(f);
            }
        }
        aggregatable.sort(String::compareTo);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("index", idx);
        out.put("fields", fields);
        out.put("roles", sources.resolveRoles(fields, settings, null));
        out.put("roleCandidates", SourceService.ROLE_CANDIDATES);
        out.put("autoDetected", auto);
        out.put("aggregatableFields", aggregatable);
        out.put("typeOptions", SourceService.INGEST_TYPES);
        out.put("settings", settings);
        out.put("capabilities", sources.capabilities());
        List<String> tenantOptions = new ArrayList<>();
        if (security.isAdmin(identity)) {
            try {
                for (Map<String, Object> r : db.query("SELECT code FROM tenants WHERE enabled ORDER BY id")) {
                    tenantOptions.add(LogSchema.str(r.get("code")));
                }
            } catch (RuntimeException ex) {
                log.warn("租户列表读取失败：{}", ex.getMessage());
            }
            tenantOptions.add("all");
        } else {
            tenantOptions.add(t);
        }
        out.put("tenantOptions", tenantOptions);
        out.put("note", "字段角色按索引真实 mapping 自动探测；上线后日志字段命名不同，可在接入设置里覆盖");
        out.put("tenant", t);
        return out;
    }

    @GetMapping("/settings")
    public Map<String, Object> getSettings(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        security.currentIdentity(authorization);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("settings", sources.loadSettings());
        out.put("defaults", SourceService.DEFAULT_SETTINGS);
        return out;
    }

    @PutMapping("/settings")
    public Map<String, Object> putSettings(@RequestBody Map<String, Object> payload,
                                           @RequestHeader(value = "Authorization", required = false) String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        if (!security.isAdmin(identity)) {
            throw BizException.forbidden("仅平台管理员可修改接入设置");
        }
        Object value = payload.get("settings");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("settings", sources.saveSettings(value instanceof Map<?, ?> m ? Json.mapOf(m) : payload));
        return out;
    }

    // ------------------------------------------------------------------
    // 数据源列表 / 详情
    // ------------------------------------------------------------------
    @GetMapping("/sources")
    public Map<String, Object> listSources(
            @RequestParam(required = false) String tenant,
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String region,
            @RequestParam(required = false) String registered,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(defaultValue = "false") boolean force,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, tenant);
        Map<String, Object> settings = sources.loadSettings();
        if (force) {
            sources.clearCache();
        }
        Map<String, Object> data = sources.mergeSources(t, settings, true);
        List<Map<String, Object>> items = Json.listOf(data.get("items")).stream()
                .map(Json::mapOf).collect(java.util.stream.Collectors.toList());
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        if (!kw.isEmpty()) {
            items.removeIf(x -> !(LogSchema.str(x.get("name")).toLowerCase(Locale.ROOT).contains(kw)
                    || LogSchema.str(x.get("sourceKey")).toLowerCase(Locale.ROOT).contains(kw)
                    || Json.write(x.get("tags")).toLowerCase(Locale.ROOT).contains(kw)));
        }
        if (type != null && !type.isEmpty()) {
            items.removeIf(x -> !type.equals(LogSchema.str(x.get("ingestType"))));
        }
        if (status != null && !status.isEmpty()) {
            items.removeIf(x -> !status.equals(LogSchema.str(x.get("status"))));
        }
        if (region != null && !region.isEmpty()) {
            items.removeIf(x -> !region.equals(LogSchema.str(x.get("region"))));
        }
        if ("true".equals(registered) || "false".equals(registered)) {
            boolean want = "true".equals(registered);
            items.removeIf(x -> !Boolean.valueOf(want).equals(x.get("registered")));
        }
        int total = items.size();
        int from = Math.max(0, (Math.max(1, page) - 1) * pageSize);
        int to = Math.min(total, from + pageSize);
        List<Map<String, Object>> pageItems = from >= total ? List.of() : items.subList(from, to);

        List<Map<String, Object>> all = Json.listOf(data.get("items")).stream()
                .map(Json::mapOf).collect(java.util.stream.Collectors.toList());
        int discoveredCount = (int) all.stream()
                .filter(x -> Boolean.TRUE.equals(x.get("discovered")) && !Boolean.TRUE.equals(x.get("registered")))
                .count();
        int registeredCount = (int) all.stream().filter(x -> Boolean.TRUE.equals(x.get("registered"))).count();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("page", page);
        out.put("pageSize", pageSize);
        out.put("items", pageItems);
        out.put("discoveredCount", discoveredCount);
        out.put("registeredCount", registeredCount);
        out.put("index", data.get("index"));
        out.put("fields", data.get("fields"));
        out.put("roles", data.get("roles"));
        out.put("settings", settings);
        out.put("discovery", data.get("discovery"));
        out.put("capabilities", data.get("capabilities"));
        out.put("updatedAt", data.get("updatedAt"));
        return out;
    }

    @GetMapping("/sources/{sourceKey}")
    public Map<String, Object> sourceDetail(@PathVariable String sourceKey,
                                            @RequestParam(required = false) String tenant,
                                            @RequestHeader(value = "Authorization", required = false) String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, tenant);
        Map<String, Object> settings = sources.loadSettings();
        Map<String, Object> data = sources.mergeSources(t, settings, true);
        Map<String, Object> item = null;
        for (Object o : Json.listOf(data.get("items"))) {
            Map<String, Object> x = Json.mapOf(o);
            if (sourceKey.equals(LogSchema.str(x.get("sourceKey")))) {
                item = x;
                break;
            }
        }
        if (item == null) {
            throw BizException.notFound("该来源在当前租户索引中未发现且无登记配置");
        }
        Map<String, String> fields = Json.mapOf(data.get("fields")).entrySet().stream()
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,
                        e -> LogSchema.str(e.getValue()), (a, b) -> a, LinkedHashMap::new));
        Map<String, Map<String, Object>> roles =
                sources.resolveRoles(fields, settings, Json.mapOf(item.get("fieldMap")));
        String sf = SourceService.aggField(fields, roleField(roles, "source"));
        String tf = roleField(roles, "time");
        String idx = SourceService.indexFor(t, LogSchema.str(item.get("targetIndex")));

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("config", item);
        detail.put("roles", roles);
        detail.put("index", idx);
        detail.put("trend", new ArrayList<>());
        detail.put("fieldCoverage", new LinkedHashMap<>());
        detail.put("samples", new ArrayList<>());
        detail.put("note", "该来源当前无日志，详情仅展示登记配置");
        if (sf == null || sf.isEmpty() || tf == null || tf.isEmpty()
                || !Boolean.TRUE.equals(item.get("discovered"))) {
            return detail;
        }

        long to = Times.nowMs();
        long frm = to - 24 * 3600_000L;
        Map<String, Object> trendAgg = new LinkedHashMap<>();
        trendAgg.put("date_histogram", mapOf(
                "field", tf, "fixed_interval", "1h", "min_doc_count", 0,
                "time_zone", "+08:00", "extended_bounds", mapOf("min", frm, "max", to)));
        Map<String, Object> aggs = new LinkedHashMap<>();
        aggs.put("trend", trendAgg);
        Map<String, String> covKeys = new LinkedHashMap<>();
        int i = 0;
        List<String> sorted = new ArrayList<>();
        for (String f : fields.keySet()) {
            if (!f.contains(".") && !"raw".equals(f)) {
                sorted.add(f);
            }
        }
        sorted.sort(String::compareTo);
        for (String f : sorted) {
            String aggKey = "cov" + i++;
            covKeys.put(aggKey, f);
            aggs.put(aggKey, Map.of("filter", Map.of("exists", Map.of("field", f))));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", 5);
        body.put("query", Map.of("bool", Map.of("must", List.of(
                Map.of("range", Map.of(tf, Map.of("gte", frm, "lte", to))),
                Map.of("term", Map.of(sf, sourceKey))))));
        body.put("sort", List.of(Map.of(tf, Map.of("order", "desc"))));
        body.put("aggs", aggs);
        body.put("_source", true);

        Map<String, Object> resp;
        try {
            resp = es.search(idx, body);
        } catch (RuntimeException ex) {
            throw new BizException(502, "opensearch detail error: " + ex.getMessage());
        }
        List<Map<String, Object>> trend = new ArrayList<>();
        for (Object o : Json.listOf(Json.mapOf(Json.mapOf(resp.get("aggregations")).get("trend")).get("buckets"))) {
            Map<String, Object> b = Json.mapOf(o);
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("t", Times.toLocal(b.get("key")));
            point.put("v", b.getOrDefault("doc_count", 0));
            trend.add(point);
        }
        detail.put("trend", trend);

        Map<String, Object> aggr = Json.mapOf(resp.get("aggregations"));
        Map<String, Object> total = Json.mapOf(Json.mapOf(resp.get("hits")).get("total"));
        long docTotal = total.get("value") instanceof Number n ? n.longValue() : 0L;
        Map<String, Object> coverage = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : covKeys.entrySet()) {
            long cnt = Json.mapOf(aggr.get(e.getKey())).get("doc_count") instanceof Number n ? n.longValue() : 0L;
            coverage.put(e.getValue(), docTotal > 0 ? Math.round(cnt * 1000.0 / docTotal) / 10.0 : 0.0);
        }
        detail.put("fieldCoverage", coverage);

        List<Map<String, Object>> samples = new ArrayList<>();
        for (Object o : Json.listOf(Json.mapOf(resp.get("hits")).get("hits"))) {
            Map<String, Object> h = Json.mapOf(o);
            Map<String, Object> src = Json.mapOf(h.get("_source"));
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("id", h.get("_id"));
            s.put("time", Times.toLocal(src.get(tf)));
            s.put("raw", LogSchema.firstNonEmpty(src.get("raw"), Json.write(src)));
            s.put("source", src);
            samples.add(s);
        }
        detail.put("samples", samples);
        detail.put("note", "全部指标来自 Elasticsearch 真实聚合（近 24 小时）");
        return detail;
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return out;
    }

    private static String roleField(Map<String, Map<String, Object>> roles, String role) {
        Map<String, Object> one = roles.get(role);
        return one == null ? null : (String) one.get("field");
    }

    // ------------------------------------------------------------------
    // 主机台账
    // ------------------------------------------------------------------
    @GetMapping("/hosts")
    public Map<String, Object> listHosts(@RequestParam(required = false) String tenant,
                                         @RequestParam(defaultValue = "") String keyword,
                                         @RequestHeader(value = "Authorization", required = false) String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        List<String> where = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        where.add("1=1");
        if (tenant != null && !tenant.isEmpty()) {
            if (!security.isAdmin(identity) && !tenant.equals(identity.tenantCode())) {
                throw BizException.forbidden("无权访问其他租户的主机台账");
            }
            where.add("h.tenant=?");
            params.add(tenant);
        } else if (!security.isAdmin(identity)) {
            where.add("h.tenant=?");
            params.add(identity.tenantCode());
        }
        if (keyword != null && !keyword.trim().isEmpty()) {
            where.add("(h.host ILIKE ? OR h.role ILIKE ? OR h.note ILIKE ?)");
            String kw = "%" + keyword.trim() + "%";
            params.add(kw);
            params.add(kw);
            params.add(kw);
        }
        List<Map<String, Object>> rows = db.query("""
                SELECT h.host, h.tenant, h.env, h.role, h.note, h.updated_at,
                       t.name AS tenant_name, t.enabled AS tenant_enabled
                  FROM hosts h LEFT JOIN tenants t ON t.code = h.tenant
                 WHERE """ + " " + String.join(" AND ", where) + " ORDER BY h.host",
                params.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("host", r.get("host"));
            o.put("tenant", r.get("tenant"));
            o.put("tenantName", LogSchema.firstNonEmpty(r.get("tenant_name"), ""));
            o.put("tenantEnabled", Boolean.TRUE.equals(r.get("tenant_enabled")));
            o.put("env", LogSchema.firstNonEmpty(r.get("env"), ""));
            o.put("role", LogSchema.firstNonEmpty(r.get("role"), ""));
            o.put("note", LogSchema.firstNonEmpty(r.get("note"), ""));
            o.put("updatedAt", r.get("updated_at") == null ? "" : Times.toLocal(r.get("updated_at")));
            items.add(o);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("note", "hosts 台账只用于没有业务租户字段的系统/中间件日志；业务容器日志优先按 namespace_tenant 判定。");
        return out;
    }

    @PostMapping("/hosts")
    public Map<String, Object> upsertHost(@RequestBody Map<String, Object> payload,
                                          @RequestHeader(value = "Authorization", required = false) String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        if (!security.isAdmin(identity)) {
            throw BizException.forbidden("仅平台管理员可维护主机台账");
        }
        String host = LogSchema.str(payload.get("host")).trim();
        String tenant = LogSchema.str(payload.get("tenant")).trim().toLowerCase(Locale.ROOT);
        if (host.isEmpty() || tenant.isEmpty()) {
            throw BizException.badRequest("host 与 tenant 不能为空");
        }
        if (!security.tenantEnabled(tenant)) {
            throw BizException.badRequest("租户 " + tenant + " 不存在或已停用");
        }
        String env = LogSchema.firstNonEmpty(payload.get("env"), "prod").trim();
        String role = LogSchema.str(payload.get("role")).trim();
        String note = LogSchema.str(payload.get("note")).trim();
        db.exec("""
                INSERT INTO hosts (host, tenant, env, role, note, updated_at)
                VALUES (?, ?, ?, ?, ?, now())
                ON CONFLICT (host) DO UPDATE
                   SET tenant=EXCLUDED.tenant, env=EXCLUDED.env,
                       role=EXCLUDED.role, note=EXCLUDED.note, updated_at=now()
                """, host, tenant, env.isEmpty() ? "prod" : env,
                role.isEmpty() ? null : role, note.isEmpty() ? null : note);
        tenants.invalidateHosts();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("host", host);
        out.put("tenant", tenant);
        out.put("message", host + " 的系统日志将归属租户 " + tenant);
        return out;
    }

    @DeleteMapping("/hosts/{host}")
    public Map<String, Object> deleteHost(@PathVariable String host,
                                          @RequestHeader(value = "Authorization", required = false) String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        if (!security.isAdmin(identity)) {
            throw BizException.forbidden("仅平台管理员可维护主机台账");
        }
        List<Map<String, Object>> rows = db.query("SELECT host, tenant FROM hosts WHERE host=?", host);
        if (rows.isEmpty()) {
            throw BizException.notFound("主机台账记录不存在");
        }
        db.exec("DELETE FROM hosts WHERE host=?", host);
        tenants.invalidateHosts();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("message", "已删除 " + host + " 的主机归属（租户 " + LogSchema.str(rows.get(0).get("tenant")) + "）");
        return out;
    }

    // ------------------------------------------------------------------
    // 数据源配置 CRUD
    // ------------------------------------------------------------------
    @PostMapping("/sources")
    public ResponseEntity<Map<String, Object>> createSource(
            @RequestBody Map<String, Object> payload,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        String tenant = security.resolveTenant(identity, LogSchema.str(payload.get("tenant")));
        String sourceKey = LogSchema.str(payload.get("source_key")).trim();
        if (sourceKey.isEmpty()) {
            throw BizException.badRequest("source_key 不能为空");
        }
        Long id;
        try {
            id = upsert(tenant, sourceKey, payload);
        } catch (RuntimeException ex) {
            throw new BizException(500, "保存数据源配置失败：" + ex.getMessage());
        }
        if (id == null) {
            // 只有真的拿到主键才算建成功，否则宁可 500 也不能骗前端
            throw new BizException(500, "保存数据源配置失败：未取回记录主键");
        }
        sources.clearCache();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("id", id);
        out.put("sourceKey", sourceKey);
        return ResponseEntity.status(201).body(out);
    }

    @PutMapping("/sources/{sourceKey}")
    public Map<String, Object> updateSource(@PathVariable String sourceKey,
                                            @RequestBody Map<String, Object> payload,
                                            @RequestHeader(value = "Authorization", required = false) String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        String tenant = security.resolveTenant(identity, LogSchema.str(payload.get("tenant")));
        Long id;
        try {
            id = upsert(tenant, sourceKey, payload);
        } catch (RuntimeException ex) {
            throw new BizException(500, "更新数据源配置失败：" + ex.getMessage());
        }
        sources.clearCache();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("id", id);
        out.put("sourceKey", sourceKey);
        return out;
    }

    private Long upsert(String tenant, String sourceKey, Map<String, Object> p) {
        String sql = """
                INSERT INTO data_sources
                    (tenant, source_key, display_name, ingest_type, endpoint, region, encoding,
                     parser_rule, sample_rate, target_index, field_map, tags, extra,
                     status_override, silence_warn_min, silence_offline_min, owner, note)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant, source_key) DO UPDATE SET
                    display_name=EXCLUDED.display_name, ingest_type=EXCLUDED.ingest_type,
                    endpoint=EXCLUDED.endpoint, region=EXCLUDED.region, encoding=EXCLUDED.encoding,
                    parser_rule=EXCLUDED.parser_rule, sample_rate=EXCLUDED.sample_rate,
                    target_index=EXCLUDED.target_index, field_map=EXCLUDED.field_map,
                    tags=EXCLUDED.tags, extra=EXCLUDED.extra,
                    status_override=EXCLUDED.status_override,
                    silence_warn_min=EXCLUDED.silence_warn_min,
                    silence_offline_min=EXCLUDED.silence_offline_min,
                    owner=EXCLUDED.owner, note=EXCLUDED.note, updated_at=now()
                RETURNING id
                """;
        return db.insertReturningId(sql,
                tenant,
                sourceKey,
                blankToNull(p.get("display_name")),
                LogSchema.firstNonEmpty(p.get("ingest_type"), "Agent"),
                blankToNull(p.get("endpoint")),
                blankToNull(p.get("region")),
                LogSchema.firstNonEmpty(p.get("encoding"), "UTF-8"),
                blankToNull(p.get("parser_rule")),
                LogSchema.toInt(p.get("sample_rate"), 100),
                blankToNull(p.get("target_index")),
                Json.write(p.getOrDefault("field_map", new LinkedHashMap<>())),
                Json.write(p.getOrDefault("tags", new ArrayList<>())),
                Json.write(p.getOrDefault("extra", new LinkedHashMap<>())),
                blankToNull(p.get("status_override")),
                LogSchema.toInt(p.get("silence_warn_min")),
                LogSchema.toInt(p.get("silence_offline_min")),
                LogSchema.firstNonEmpty(p.get("owner"), "黄金金"),
                blankToNull(p.get("note")));
    }

    private static Object blankToNull(Object v) {
        String s = LogSchema.str(v);
        return s.isEmpty() ? null : v;
    }

    @DeleteMapping("/sources/{sourceKey}")
    public Map<String, Object> deleteSource(@PathVariable String sourceKey,
                                            @RequestParam(required = false) String tenant,
                                            @RequestHeader(value = "Authorization", required = false) String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, tenant);
        db.exec("DELETE FROM data_sources WHERE tenant=? AND source_key=?", t, sourceKey);
        sources.clearCache();
        // 重新对账一次来源列表：若该来源已无日志且不再出现，其静默告警立即收口。
        try {
            sources.mergeSources(t, sources.loadSettings(), false);
        } catch (RuntimeException ex) {
            log.warn("删除数据源后刷新监测状态失败（{}）：{}: {}",
                    sourceKey, ex.getClass().getSimpleName(), ex.getMessage());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("sourceKey", sourceKey);
        out.put("note", "仅移除登记配置；已接入的日志仍会在自动发现中显示");
        return out;
    }

    @PostMapping("/sources/batch-status")
    public Map<String, Object> batchStatus(@RequestBody Map<String, Object> payload,
                                           @RequestHeader(value = "Authorization", required = false) String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        List<Object> keys = Json.listOf(payload.get("keys"));
        String status = LogSchema.str(payload.get("status"));
        String tenant = security.resolveTenant(identity, LogSchema.str(payload.get("tenant")));
        if (keys.isEmpty()) {
            throw BizException.badRequest("keys 不能为空");
        }
        String override = "维护中".equals(status) ? "维护中" : "已停用".equals(status) ? "已停用" : null;
        int changed = 0;
        for (Object k : keys) {
            String key = String.valueOf(k);
            List<Map<String, Object>> existing = db.query(
                    "SELECT id FROM data_sources WHERE tenant=? AND source_key=?", tenant, key);
            if (!existing.isEmpty()) {
                db.exec("UPDATE data_sources SET status_override=?, updated_at=now() WHERE id=?",
                        override, existing.get(0).get("id"));
            } else if (override != null) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("ingest_type", "自定义");
                p.put("status_override", override);
                p.put("note", "批量操作自动生成的最小登记");
                upsert(tenant, key, p);
            }
            changed++;
        }
        sources.clearCache();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("changed", changed);
        out.put("status", status == null || status.isEmpty() ? "正常" : status);
        return out;
    }

    /** 云厂商元数据/实例凭据地址黑名单（SSRF 最小防护；网络层仍建议限制出向）。 */
    private static boolean isMetadataHost(String host) {
        String h = host.trim().toLowerCase(Locale.ROOT);
        return h.equals("169.254.169.254") || h.equals("100.100.100.200")
                || h.equals("metadata.google.internal") || h.startsWith("metadata.");
    }

    // ------------------------------------------------------------------
    // 连通性校验
    // ------------------------------------------------------------------
    @PostMapping("/sources/test")
    public Map<String, Object> testConnectivity(@RequestBody Map<String, Object> req,
                                                @RequestHeader(value = "Authorization", required = false) String authorization) {
        long started = System.nanoTime();
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        String type = LogSchema.firstNonEmpty(req.get("ingest_type"), "Agent");
        String endpoint = LogSchema.str(req.get("endpoint"));
        String sourceKey = LogSchema.str(req.get("source_key"));
        String tenant = LogSchema.str(req.get("tenant"));
        String targetIndex = LogSchema.str(req.get("target_index"));

        // 租户归属以登录态为准：普通账号只能自测本租户，管理员可指定租户巡检
        if (tenant.isEmpty()) {
            tenant = identity.tenantCode();
        } else if (!security.isAdmin(identity) && !tenant.equals(identity.tenantCode())) {
            throw BizException.forbidden("无权探测其他租户的接入地址");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("type", type);
        result.put("endpoint", endpoint);
        result.put("checkedAt", Times.toLocal(Times.nowMs()));
        result.put("evidence", new LinkedHashMap<String, Object>());
        result.put("detail", "");
        @SuppressWarnings("unchecked")
        Map<String, Object> evidence = (Map<String, Object>) result.get("evidence");

        if ("Agent".equals(type)) {
            String idx = SourceService.indexFor(tenant, targetIndex);
            Map<String, String> fields = sources.fieldsFor(idx);
            Map<String, Map<String, Object>> roles = sources.resolveRoles(fields, sources.loadSettings(), null);
            String sf = SourceService.aggField(fields, roleField(roles, "source"));
            String tf = roleField(roles, "time");
            if (sourceKey.isEmpty()) {
                return done(result, false, "Agent 类型需要指定「来源标识」，用于匹配真实日志中的来源字段值", started);
            }
            if (sf == null || tf == null) {
                return done(result, false, "索引缺少可用的来源/时间字段，请先在接入设置里指定字段角色", started);
            }
            long frm = Times.nowMs() - 24 * 3600_000L;
            Map<String, Object> body = Map.of(
                    "size", 0,
                    "query", Map.of("bool", Map.of("must", List.of(
                            Map.of("range", Map.of(tf, Map.of("gte", frm))),
                            Map.of("term", Map.of(sf, sourceKey))))),
                    "aggs", Map.of("last", Map.of("max", Map.of("field", tf))));
            Map<String, Object> r;
            try {
                r = es.search(idx, body);
            } catch (RuntimeException ex) {
                return done(result, false, "Elasticsearch 查询失败：" + ex.getMessage(), started);
            }
            Map<String, Object> total = Json.mapOf(Json.mapOf(r.get("hits")).get("total"));
            long n = total.get("value") instanceof Number num ? num.longValue() : 0L;
            evidence.put("index", idx);
            evidence.put("matchField", sf);
            evidence.put("matchValue", sourceKey);
            evidence.put("last24hCount", n);
            evidence.put("lastReceive", Times.toLocal(
                    Json.mapOf(Json.mapOf(r.get("aggregations")).get("last")).get("value")));
            try {
                String url = Env.get("AGENT_SERVICE_URL", "http://agent-service:8000") + "/agents?pageSize=200";
                HttpResponse<String> resp = http.send(HttpRequest.newBuilder().uri(URI.create(url))
                        .timeout(Duration.ofMillis(1500)).GET().build(), HttpResponse.BodyHandlers.ofString());
                Map<String, Object> st = Json.mapOf(Json.readMap(resp.body()).get("stats"));
                evidence.put("agents", "注册 " + st.getOrDefault("total", 0) + " 台 / 运行中 "
                        + st.getOrDefault("online", 0) + " 台 / 离线 " + st.getOrDefault("offline", 0) + " 台");
            } catch (Exception ex) {
                evidence.put("agents", "管控服务暂不可达");
            }
            if (n > 0) {
                return done(result, true, "接入正常：近 24 小时在 " + idx + " 检测到 " + n + " 条 "
                        + sf + "=" + sourceKey + " 的日志", started);
            }
            return done(result, false, "近 24 小时未在 " + idx + " 检测到 " + sf + "=" + sourceKey
                    + " 的日志（可先登记，等日志写入后自动转为运行中）", started);
        }

        String ep = endpoint.trim();
        if (ep.isEmpty()) {
            return done(result, false, "请填写接收地址（host:port 或完整 URL）", started);
        }
        URI uri;
        try {
            uri = URI.create(ep.contains("://") ? ep : "//" + ep);
        } catch (RuntimeException ex) {
            return done(result, false, "无法从「" + ep + "」解析出主机名", started);
        }
        String host = uri.getHost();
        int port = uri.getPort();
        if (port <= 0) {
            port = "Syslog".equals(type) ? 514 : "Kafka".equals(type) ? 9092
                    : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        }
        if (host == null || host.isEmpty()) {
            return done(result, false, "无法从「" + ep + "」解析出主机名", started);
        }
        // 云元数据地址一律拒绝：登录用户也不允许把探测当成读取实例凭据的跳板
        if (isMetadataHost(host)) {
            throw BizException.forbidden("不允许探测云元数据地址");
        }
        if (!MqRouter.tcpReachable(host, port, 2500)) {
            return done(result, false, "TCP 连接 " + host + ":" + port + " 失败：连接超时或被拒绝", started);
        }
        evidence.put("tcp", host + ":" + port + " 可达");

        if (("HTTP".equals(type) || "自定义".equals(type))
                && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
            try {
                HttpResponse<String> resp = http.send(HttpRequest.newBuilder().uri(uri)
                        .timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
                evidence.put("httpStatus", resp.statusCode());
                return done(result, true, "HTTP 探测成功：" + ep + " 返回 " + resp.statusCode()
                        + "（服务在监听即视为连通）", started);
            } catch (Exception ex) {
                evidence.put("httpError", ex.getClass().getSimpleName() + ": " + ex.getMessage());
            }
        }
        return done(result, true, "TCP 连接 " + host + ":" + port + " 成功（真实探测，未做应用层握手）", started);
    }

    private static Map<String, Object> done(Map<String, Object> result, boolean ok, String detail, long startedNs) {
        result.put("ok", ok);
        result.put("detail", detail);
        result.put("latencyMs", Math.round((System.nanoTime() - startedNs) / 100000.0) / 10.0);
        return result;
    }

    // ------------------------------------------------------------------
    // 导出
    // ------------------------------------------------------------------
    @GetMapping("/export")
    public ResponseEntity<byte[]> export(@RequestParam(required = false) String tenant,
                                         @RequestHeader(value = "Authorization", required = false) String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        String t = security.resolveTenant(identity, tenant);
        Map<String, Object> settings = sources.loadSettings();
        Map<String, Object> data = sources.mergeSources(t, settings, false);

        List<Map<String, Object>> registered = new ArrayList<>();
        List<String> discovered = new ArrayList<>();
        for (Object o : Json.listOf(data.get("items"))) {
            Map<String, Object> x = Json.mapOf(o);
            if (Boolean.TRUE.equals(x.get("registered"))) {
                Map<String, Object> copy = new LinkedHashMap<>(x);
                copy.remove("levels");
                copy.remove("hosts");
                copy.remove("tenants");
                registered.add(copy);
            }
            if (Boolean.TRUE.equals(x.get("discovered")) && !Boolean.TRUE.equals(x.get("registered"))) {
                discovered.add(LogSchema.str(x.get("sourceKey")));
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("exportedAt", Times.toLocal(Times.nowMs()));
        payload.put("tenant", t);
        payload.put("index", data.get("index"));
        payload.put("settings", settings);
        payload.put("fieldRoles", data.get("roles"));
        payload.put("sources", registered);
        payload.put("discovered", discovered);
        payload.put("note", "由 ingest-service 从 Elasticsearch 与 PostgreSQL 实时导出，非静态样例");

        String content = Json.pretty(payload);
        String fname = "data-sources-" + t + "-"
                + ZonedDateTime.now(Times.CST).format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".json";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fname + "\"")
                .contentType(new MediaType("application", "json", StandardCharsets.UTF_8))
                .body(content.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // 供启动器使用
    // ------------------------------------------------------------------
    public PipelineStore pipelineStore() {
        return pipelineStore;
    }
}
