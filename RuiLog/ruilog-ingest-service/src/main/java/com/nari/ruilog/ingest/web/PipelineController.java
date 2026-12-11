package com.nari.ruilog.ingest.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.ingest.db.IngestDb;
import com.nari.ruilog.ingest.es.EsClient;
import com.nari.ruilog.ingest.pipeline.Parsers;
import com.nari.ruilog.ingest.pipeline.Pipeline;
import com.nari.ruilog.ingest.pipeline.PipelineStore;
import com.nari.ruilog.ingest.schema.LogSchema;
import com.nari.ruilog.ingest.security.IngestSecurity;
import com.nari.ruilog.ingest.source.SourceService;
import com.nari.ruilog.ingest.source.TenantResolver;
import com.nari.ruilog.ingest.util.Json;
import com.nari.ruilog.ingest.util.Times;

/**
 * 解析管线管理（Python api_pipelines.py 移植）：解析器/规则 CRUD、试解析、历史重放。
 *
 * <p>现场适配闭环：贴一段真实日志 → 试解析看字段 → 存规则 → 影子模式验证 → 切 active → 重放补齐。
 * 重放写回保持 _id 不变（update 而非 index），不破坏 event_id 幂等语义。
 */
@RestController
@RequestMapping("/pipelines")
public class PipelineController {

    private final IngestSecurity security;
    private final Pipeline pipeline;
    private final PipelineStore store;
    private final EsClient es;
    private final IngestDb db;

    public PipelineController(IngestSecurity security, Pipeline pipeline, PipelineStore store,
                              EsClient es, IngestDb db) {
        this.security = security;
        this.pipeline = pipeline;
        this.store = store;
        this.es = es;
        this.db = db;
    }

    private void requireAdmin(String authorization) {
        IngestSecurity.Identity identity = security.currentIdentity(authorization);
        if (!security.isAdmin(identity)) {
            throw BizException.forbidden("解析规则管理仅平台管理员可用");
        }
    }

    @GetMapping("/status")
    public Map<String, Object> status(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        requireAdmin(authorization);
        Object[] loaded = pipeline.load();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) loaded[0];
        @SuppressWarnings("unchecked")
        Map<Integer, Map<String, Object>> pmap = (Map<Integer, Map<String, Object>>) loaded[1];
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", Pipeline.MODE);
        out.put("cacheTtlSeconds", Pipeline.CACHE_TTL);
        out.put("ruleCount", rules.size());
        out.put("parserCount", pmap.size());
        out.put("note", "shadow：新解析只写 attrs.__shadow，主字段保持老逻辑；active：解析结果覆盖契约字段；off：停用");
        return out;
    }

    // ---- 解析器 ----
    @GetMapping("/parsers")
    public List<Map<String, Object>> listParsers(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        requireAdmin(authorization);
        return store.listParsers(false);
    }

    @PostMapping("/parsers")
    public Map<String, Object> saveParser(@RequestBody Map<String, Object> req,
                                          @RequestHeader(value = "Authorization", required = false) String authorization) {
        requireAdmin(authorization);
        String code = LogSchema.str(req.get("code")).trim();
        String name = LogSchema.str(req.get("name"));
        String type = LogSchema.str(req.get("type"));
        if (code.isEmpty()) {
            throw BizException.badRequest("解析器编码不能为空");
        }
        Map<String, Object> definition = new LinkedHashMap<>(Json.mapOf(req.get("definition")));
        definition.put("type", type);
        try {
            Parsers.validate(definition);
        } catch (IllegalArgumentException ex) {
            throw BizException.badRequest(ex.getMessage());
        }
        Map<String, Object> row = store.upsertParser(code, name, type, definition,
                LogSchema.str(req.get("description")),
                req.get("enabled") == null || Boolean.parseBoolean(String.valueOf(req.get("enabled"))));
        pipeline.invalidate();
        return row;
    }

    @DeleteMapping("/parsers/{code}")
    public Map<String, Object> removeParser(@PathVariable String code,
                                            @RequestHeader(value = "Authorization", required = false) String authorization) {
        requireAdmin(authorization);
        store.deleteParser(code);
        pipeline.invalidate();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("code", code);
        return out;
    }

    // ---- 规则 ----
    @GetMapping("/rules")
    public List<Map<String, Object>> listRules(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        requireAdmin(authorization);
        return store.listPipelines(false);
    }

    @PostMapping("/rules")
    public Map<String, Object> saveRule(@RequestBody Map<String, Object> req,
                                        @RequestHeader(value = "Authorization", required = false) String authorization) {
        requireAdmin(authorization);
        String code = LogSchema.str(req.get("code")).trim();
        String parserCode = LogSchema.str(req.get("parserCode"));
        if (code.isEmpty()) {
            throw BizException.badRequest("规则编码不能为空");
        }
        Map<String, Object> row;
        try {
            row = store.upsertPipeline(code,
                    LogSchema.str(req.get("name")),
                    LogSchema.toInt(req.get("priority"), 100),
                    Json.mapOf(req.get("match")),
                    parserCode,
                    Json.mapOf(req.get("mapping")),
                    LogSchema.str(req.get("tenantCode")),
                    req.get("enabled") == null || Boolean.parseBoolean(String.valueOf(req.get("enabled"))));
        } catch (IllegalArgumentException ex) {
            throw BizException.badRequest(ex.getMessage());
        }
        pipeline.invalidate();
        return row;
    }

    @DeleteMapping("/rules/{code}")
    public Map<String, Object> removeRule(@PathVariable String code,
                                          @RequestHeader(value = "Authorization", required = false) String authorization) {
        requireAdmin(authorization);
        store.deletePipeline(code);
        pipeline.invalidate();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("code", code);
        return out;
    }

    // ---- 试解析 ----
    @PostMapping("/preview")
    public Map<String, Object> preview(@RequestBody Map<String, Object> req,
                                       @RequestHeader(value = "Authorization", required = false) String authorization) {
        requireAdmin(authorization);
        Map<String, Object> parser = Json.mapOf(req.get("parser"));
        try {
            Parsers.validate(parser);
        } catch (IllegalArgumentException ex) {
            throw BizException.badRequest(ex.getMessage());
        }
        return Pipeline.preview(parser, LogSchema.str(req.get("sample")), Json.mapOf(req.get("mapping")));
    }

    // ---- 历史重放 ----
    @PostMapping("/replay")
    public Map<String, Object> replay(@RequestBody Map<String, Object> req,
                                      @RequestHeader(value = "Authorization", required = false) String authorization) {
        requireAdmin(authorization);
        String tenant = LogSchema.str(req.get("tenant"));
        int days = LogSchema.toInt(req.get("days"), 1);
        int limit = LogSchema.toInt(req.get("limit"), 10000);
        boolean dryRun = req.get("dryRun") == null || Boolean.parseBoolean(String.valueOf(req.get("dryRun")));
        if (days < 1 || days > 30) {
            throw BizException.badRequest("重放窗口限 1-30 天");
        }
        if (limit < 1 || limit > 10000) {
            throw BizException.badRequest("单次重放上限 10000 条，更多请分批");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", limit);
        body.put("query", Map.of("range", Map.of("@timestamp", Map.of("gte", "now-" + days + "d"))));
        body.put("_source", List.of("raw", "message", "@timestamp", "level", "source",
                "host", "log_class", "source_type", "src_file", "parse_status"));
        Map<String, Object> resp;
        try {
            resp = es.search(SourceService.indexFor(tenant, ""), body);
        } catch (RuntimeException ex) {
            throw new BizException(502, "Elasticsearch 查询失败：" + ex.getMessage());
        }

        List<Object> hits = Json.listOf(Json.mapOf(resp.get("hits")).get("hits"));
        Object[] loaded = pipeline.load();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) loaded[0];
        @SuppressWarnings("unchecked")
        Map<Integer, Map<String, Object>> pmap = (Map<Integer, Map<String, Object>>) loaded[1];
        int matched = 0;
        List<Map<String, Object>> samples = new ArrayList<>();
        List<Map<String, Object>> actions = new ArrayList<>();

        for (Object o : hits) {
            Map<String, Object> h = Json.mapOf(o);
            Map<String, Object> src = Json.mapOf(h.get("_source"));
            Map<String, Object> result = Pipeline.executeOne(src, rules, pmap);
            if (!Boolean.TRUE.equals(result.get("matched"))) {
                continue;
            }
            matched++;
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("parse_status", "parsed");
            Map<String, Object> mapped = Json.mapOf(result.get("mapped"));
            for (Map.Entry<String, Object> e : mapped.entrySet()) {
                String key = e.getKey();
                if (key.startsWith("attrs.")) {
                    Map<String, Object> attrs = Json.mapOf(doc.get("attrs"));
                    if (attrs.isEmpty()) {
                        attrs = new LinkedHashMap<>();
                        doc.put("attrs", attrs);
                    }
                    attrs.put(key.substring("attrs.".length()), e.getValue());
                } else {
                    doc.put(key, e.getValue());
                }
            }
            if (samples.size() < 20) {
                Map<String, Object> sample = new LinkedHashMap<>();
                sample.put("id", h.get("_id"));
                sample.put("fields", result.get("fields"));
                sample.put("mapped", result.get("mapped"));
                sample.put("previous", src.get("parse_status"));
                samples.add(sample);
            }
            if (!dryRun) {
                Map<String, Object> action = new LinkedHashMap<>();
                action.put("_op_type", "update");
                action.put("_index", h.get("_index"));
                action.put("_id", h.get("_id"));
                action.put("doc", doc);
                actions.add(action);
            }
        }

        int updated = 0;
        if (!actions.isEmpty()) {
            try {
                es.bulk(actions, false);
                updated = actions.size();
            } catch (RuntimeException ex) {
                throw new BizException(502, "写回失败：" + ex.getMessage());
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenant", tenant);
        out.put("scanned", hits.size());
        out.put("matched", matched);
        out.put("updated", updated);
        out.put("dryRun", dryRun);
        out.put("samples", samples);
        return out;
    }

    // ---- 采集器凭证 ----
    @GetMapping("/collectors")
    public List<Map<String, Object>> listCollectors(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        requireAdmin(authorization);
        List<Map<String, Object>> rows = store.listCollectors();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            // 凭证哈希绝不下发到前端
            Map<String, Object> copy = new LinkedHashMap<>(r);
            copy.remove("key_hash");
            out.add(copy);
        }
        return out;
    }

    @PostMapping("/collectors")
    public Map<String, Object> saveCollector(@RequestBody Map<String, Object> req,
                                             @RequestHeader(value = "Authorization", required = false) String authorization) {
        requireAdmin(authorization);
        String code = LogSchema.str(req.get("code")).trim();
        if (code.isEmpty()) {
            throw BizException.badRequest("采集器编码不能为空");
        }
        String key = LogSchema.str(req.get("key"));
        String keyHash = key.isEmpty() ? "" : TenantResolver.sha256(key);
        List<String> allow = new ArrayList<>();
        for (Object o : Json.listOf(req.get("tenantAllow"))) {
            allow.add(String.valueOf(o));
        }
        Map<String, Object> row = store.upsertCollector(code, LogSchema.str(req.get("name")), allow, keyHash);
        Map<String, Object> out = new LinkedHashMap<>(row);
        out.remove("key_hash");
        return out;
    }

    // ---- 归属安全审计 ----
    @GetMapping("/security-audit")
    public List<Map<String, Object>> securityAudit(
            @RequestParam(defaultValue = "100") int limit,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        requireAdmin(authorization);
        if (limit < 1 || limit > 1000) {
            throw BizException.badRequest("limit 限 1-1000");
        }
        List<Map<String, Object>> rows = db.query("""
                SELECT id, ts, collector_code, action, injected, inferred, final_tenant,
                       host, src_file
                  FROM ingest_security_audit ORDER BY ts DESC LIMIT ?
                """, limit);
        for (Map<String, Object> r : rows) {
            Object ts = r.get("ts");
            if (ts != null) {
                r.put("ts", Times.toLocal(ts));
            }
        }
        return rows;
    }
}
