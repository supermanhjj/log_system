package com.nari.ruilog.ai.web;

import com.nari.ruilog.common.config.Config;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nari.ruilog.ai.nl2ppl.Nl2Ppl;
import com.nari.ruilog.common.db.Jsonb;
import com.nari.ruilog.ai.security.AiSecurity;
import com.nari.ruilog.common.security.TenantSecurity;
import com.nari.ruilog.common.web.BizException;

/**
 * AI 能力配置中心（Python ai-service main.py 移植）。
 *
 * <p>三类配置：模型来源接入（平台级，所有租户共用）、PPL 语法规则库（按租户）、
 * AI 能力注册表。运行时能力只有 NL→PPL，且仅生成与校验语句，不执行检索、不访问日志原文。
 *
 * <p>模型接入是平台级资产，只有平台管理员可改；探测是只读操作，普通登录用户也可用。
 */
@RestController
public class AiController {

    private static final Logger log = LoggerFactory.getLogger(AiController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    private static final String INGEST_META_URL = env("AI_INGEST_META_URL", "http://ingest-service:8000/meta");
    /** 模型接入是平台级配置，落在保留"租户"下，便于与真正的租户数据区分。 */
    private static final String PROVIDER_SCOPE = "platform";

    private static final List<Map<String, String>> KINDS = List.of(
            kind("commercial", "商用 API", "DeepSeek 等云端大模型，走OpenAI兼容协议", "需填 Base URL、模型名、API Key。"),
            kind("local", "本地自定义", "Ollama、oMLX 等本机 / 内网自建模型服务", ""));

    private static final Map<String, Map<String, String>> PROVIDER_PRESETS = new LinkedHashMap<>();

    static {
        PROVIDER_PRESETS.put("deepseek", preset("DeepSeek", "commercial", "https://api.deepseek.com",
                "deepseek-chat", "/models"));
        PROVIDER_PRESETS.put("openai-compatible", preset("OpenAI 兼容接口", "commercial", "", "",
                "/v1/models"));
        PROVIDER_PRESETS.put("ollama", preset("Ollama", "local", "http://host.docker.internal:11434",
                "qwen2.5:7b", "/api/tags"));
        PROVIDER_PRESETS.put("omlx", preset("oMLX (MLX)", "local", "http://host.docker.internal:8080",
                "", "/v1/models"));
    }

    private static final Map<String, String> DEFAULT_PROBE_PATH = Map.of(
            "deepseek", "/models",
            "openai-compatible", "/v1/models",
            "ollama", "/api/tags",
            "omlx", "/v1/models",
            "custom", "/v1/models");

    private static final List<Map<String, String>> GRAMMAR_CATEGORIES = List.of(
            category("command", "命令白名单"),
            category("field_alias", "字段别名"),
            category("term_mapping", "业务词映射"),
            category("time_rule", "时间规则"),
            category("example", "NL→PPL 示例"),
            category("deny", "禁止项"));

    private static final List<String> CATEGORY_KEYS = GRAMMAR_CATEGORIES.stream()
            .map(c -> c.get("key")).toList();
    private static final List<String> KIND_KEYS = KINDS.stream().map(k -> k.get("key")).toList();

    private final AiSecurity security;
    private final JdbcTemplate jdbc;

    public AiController(AiSecurity security, JdbcTemplate jdbc) {
        this.security = security;
        this.jdbc = jdbc;
    }

    // ==================================================================
    // 基础
    // ==================================================================
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("service", "ai-service");
        out.put("version", com.nari.ruilog.common.config.Config.get("RUILOG_VERSION", "0.2.2"));
        return out;
    }

    @GetMapping("/")
    public Map<String, Object> root() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("service", "ai-service");
        out.put("version", com.nari.ruilog.common.config.Config.get("RUILOG_VERSION", "0.2.2"));
        out.put("scope", "模型接入配置 / PPL 语法规则库 / AI 能力注册表 / NL→PPL 生成（仅生成与校验，不执行检索）");
        out.put("endpoints", List.of("/meta", "/providers", "/grammar", "/capabilities", "/nl2ppl"));
        return out;
    }

    @GetMapping("/meta")
    public Map<String, Object> meta() {
        Map<String, Object> counts;
        try {
            counts = new LinkedHashMap<>();
            counts.put("providers", count("SELECT count(*) FROM ai_model_providers"));
            counts.put("grammar_rules", count("SELECT count(*) FROM ai_grammar_rules"));
            counts.put("capabilities", count("SELECT count(*) FROM ai_capabilities"));
        } catch (RuntimeException ex) {
            counts = Map.of("error", "配置库暂不可用：" + ex.getMessage());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kinds", KINDS);
        out.put("presets", PROVIDER_PRESETS);
        out.put("grammarCategories", GRAMMAR_CATEGORIES);
        out.put("capabilityStatus", Map.of(
                "planned", "仅登记配置，运行时能力待接入",
                "available", "运行时能力已接入"));
        out.put("counts", counts);
        out.put("note", "连通性测试为真实探测；语法规则为可编辑默认模板，可用 /grammar/sync-fields 同步真实字段。");
        return out;
    }

    private long count(String sql) {
        Number n = jdbc.queryForObject(sql, Number.class);
        return n == null ? 0 : n.longValue();
    }

    // ==================================================================
    // 模型来源接入
    // ==================================================================
    @GetMapping("/providers")
    public Map<String, Object> listProviders(@RequestParam(defaultValue = "") String kind,
                                             @RequestParam(required = false) String tenant,
                                             @RequestHeader(value = "Authorization", required = false) String auth) {
        // tenant 参数仅为兼容旧前端（前端会在所有 /api/ai 请求上自动补租户），这里一律忽略：
        // 模型不是某个业务系统的私有资源，按租户切只会带来"管理员看不到配置"的无谓摩擦
        security.currentIdentity(auth);
        if (!kind.isEmpty()) {
            requireKind(kind);
        }
        String sql = "SELECT * FROM ai_model_providers WHERE 1=1";
        List<Object> params = new ArrayList<>();
        if (!kind.isEmpty()) {
            sql += " AND kind = ?";
            params.add(kind);
        }
        sql += " ORDER BY id";
        List<Map<String, Object>> rows = jdbc.queryForList(sql, params.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(publicProvider(r));
        }
        Map<String, Object> byKind = new LinkedHashMap<>();
        for (String k : KIND_KEYS.stream().sorted().toList()) {
            byKind.put(k, items.stream().filter(i -> k.equals(i.get("kind"))).count());
        }
        Object defaultId = null;
        for (Map<String, Object> i : items) {
            if (Boolean.TRUE.equals(i.get("is_default"))) {
                defaultId = i.get("id");
                break;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        out.put("tenant", PROVIDER_SCOPE);
        out.put("byKind", byKind);
        out.put("defaultId", defaultId);
        return out;
    }

    @PostMapping("/providers")
    public Map<String, Object> createProvider(@RequestBody Map<String, Object> payload,
                                              @RequestParam(required = false) String tenant,
                                              @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        requireProviderAdmin(identity);
        String kind = str(payload.get("kind"));
        requireKind(kind);
        String name = str(payload.get("name")).trim();
        if (name.isEmpty()) {
            throw BizException.badRequest("名称不能为空");
        }
        String baseUrl = str(payload.get("base_url")).trim();
        if (!baseUrl.toLowerCase().startsWith("http://") && !baseUrl.toLowerCase().startsWith("https://")) {
            throw BizException.badRequest("商用 API / 本地模型需填 http(s) 开头的 Base URL");
        }
        // 名称在平台范围内唯一：历史数据可能散落在各租户下，跨租户做冲突检查
        List<Map<String, Object>> exists = jdbc.queryForList(
                "SELECT id FROM ai_model_providers WHERE lower(name) = lower(?)", name);
        if (!exists.isEmpty()) {
            throw BizException.conflict("同名接入已存在");
        }
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList("""
                    INSERT INTO ai_model_providers
                        (tenant_id, name, kind, provider, base_url, model_name, api_key,
                         timeout, enabled, note, extra)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb) RETURNING *
                    """, values(PROVIDER_SCOPE, payload, str(payload.get("api_key")).trim()));
        } catch (RuntimeException ex) {
            if (isUniqueViolation(ex)) {
                throw BizException.conflict("同名接入已存在");
            }
            throw new BizException(500, "保存失败：" + ex.getMessage());
        }
        return publicProvider(rows.get(0));
    }

    @PutMapping("/providers/{pid}")
    public Map<String, Object> updateProvider(@PathVariable long pid,
                                              @RequestBody Map<String, Object> payload,
                                              @RequestParam(required = false) String tenant,
                                              @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        requireProviderAdmin(identity);
        requireKind(str(payload.get("kind")));
        List<Map<String, Object>> old = jdbc.queryForList("SELECT * FROM ai_model_providers WHERE id = ?", pid);
        if (old.isEmpty()) {
            throw BizException.notFound("接入配置不存在");
        }
        // 空或脱敏占位均表示"保持原密钥不变"
        String incoming = str(payload.get("api_key")).trim();
        String oldKey = str(old.get(0).get("api_key"));
        String keyValue = (incoming.isEmpty() || incoming.equals(maskKey(oldKey))) ? oldKey : incoming;
        Object[] args = values(PROVIDER_SCOPE, payload, keyValue);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE ai_model_providers SET
                    name = ?, kind = ?, provider = ?, base_url = ?, model_name = ?, api_key = ?,
                    timeout = ?, enabled = ?, note = ?, extra = ?::jsonb, updated_at = now()
                 WHERE id = ? RETURNING *
                """, args[1], args[2], args[3], args[4], args[5], args[6], args[7], args[8], args[9],
                args[10], pid);
        return publicProvider(rows.get(0));
    }

    @DeleteMapping("/providers/{pid}")
    public Map<String, Object> deleteProvider(@PathVariable long pid,
                                              @RequestParam(required = false) String tenant,
                                              @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        requireProviderAdmin(identity);
        List<Long> rows = jdbc.queryForList(
                "DELETE FROM ai_model_providers WHERE id = ? RETURNING id", Long.class, pid);
        if (rows.isEmpty()) {
            throw BizException.notFound("接入配置不存在");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "deleted");
        out.put("id", pid);
        return out;
    }

    @PostMapping("/providers/{pid}/default")
    public Map<String, Object> setDefaultProvider(@PathVariable long pid,
                                                  @RequestParam(required = false) String tenant,
                                                  @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        requireProviderAdmin(identity);
        if (jdbc.queryForList("SELECT id FROM ai_model_providers WHERE id = ?", pid).isEmpty()) {
            throw BizException.notFound("接入配置不存在");
        }
        // 平台只保留一个默认实例（全平台共享）
        jdbc.update("UPDATE ai_model_providers SET is_default = FALSE");
        jdbc.update("UPDATE ai_model_providers SET is_default = TRUE, updated_at = now() WHERE id = ?", pid);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("defaultId", pid);
        return out;
    }

    /** 真实探测：对商用 / 本地接入的 HTTP 端点发一次真实请求，失败如实返回原因。 */
    @PostMapping("/providers/{pid}/test")
    public Map<String, Object> testProvider(@PathVariable long pid,
                                            @RequestParam(required = false) String tenant,
                                            @RequestHeader(value = "Authorization", required = false) String auth) {
        // 探测是只读操作，所有登录用户可用；模型配置本身是平台级，不按租户查找
        security.currentIdentity(auth);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ai_model_providers WHERE id = ?", pid);
        if (rows.isEmpty()) {
            throw BizException.notFound("接入配置不存在");
        }
        Map<String, Object> row = rows.get(0);
        long started = System.currentTimeMillis();
        Object[] probe = probe(row);
        int elapsed = (int) (System.currentTimeMillis() - started);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", probe[0]);
        result.put("kind", row.get("kind"));
        result.put("provider", row.get("provider"));
        result.put("detail", probe[1]);
        result.put("elapsedMs", elapsed);
        result.put("checkedAt", nowStr());
        @SuppressWarnings("unchecked")
        Map<String, Object> extra = (Map<String, Object>) probe[2];
        result.putAll(extra);

        String label = str(row.get("provider")) + "/"
                + (str(row.get("name")).isEmpty() ? "-" : str(row.get("name")));
        if (Boolean.TRUE.equals(probe[0])) {
            log.info("模型测试成功：{}（类型 {}），耗时 {}ms，返回：{}",
                    label, row.get("kind"), elapsed, snippet(str(probe[1]), 80));
        } else {
            log.warn("模型测试失败：{}（类型 {}），耗时 {}ms，原因：{}",
                    label, row.get("kind"), elapsed, snippet(str(probe[1]), 120));
        }

        Map<String, Object> recent = new LinkedHashMap<>();
        recent.put("ok", probe[0]);
        recent.put("detail", snippet(str(probe[1]), 200));
        recent.put("elapsedMs", elapsed);
        recent.put("checkedAt", result.get("checkedAt"));
        try {
            Map<String, Object> merged = Jsonb.map(row.get("extra"));
            merged.put("lastProbe", recent);
            jdbc.update("UPDATE ai_model_providers SET extra = ?::jsonb, updated_at = now() WHERE id = ?",
                    writeJson(merged), pid);
        } catch (RuntimeException ex) {
            log.warn("模型探针结果保存失败：{}", ex.getMessage());
        }
        return result;
    }

    private Object[] probe(Map<String, Object> row) {
        String kind = str(row.get("kind"));
        Map<String, Object> ex = Jsonb.map(row.get("extra"));
        if (!"commercial".equals(kind) && !"local".equals(kind)) {
            return new Object[] {false, "不支持的接入类型：" + kind, Map.of()};
        }
        String base = str(row.get("base_url")).trim();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (!base.toLowerCase().startsWith("http://") && !base.toLowerCase().startsWith("https://")) {
            return new Object[] {false, "Base URL 非法（需 http:// 或 https://）", Map.of()};
        }
        String path = str(ex.get("probe_path")).isEmpty()
                ? DEFAULT_PROBE_PATH.getOrDefault(str(row.get("provider")), "/v1/models")
                : str(ex.get("probe_path"));
        String url = base + path;
        int timeout = Math.min(intOf(row.get("timeout"), 30), 15);

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(timeout)).GET();
        Map<String, Object> headers = ex.get("headers") instanceof Map<?, ?> h ? asDict(h) : Map.of();
        headers.forEach((k, v) -> builder.header(k, String.valueOf(v)));
        if (!str(row.get("api_key")).isEmpty()) {
            builder.header("Authorization", "Bearer " + str(row.get("api_key")));
        }
        HttpResponse<String> resp;
        try {
            resp = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new Object[] {false, "请求失败：InterruptedException", Map.of("url", url)};
        } catch (Exception e) {
            return new Object[] {false, "请求失败：" + e.getClass().getSimpleName() + ": " + e.getMessage(),
                    Map.of("url", url)};
        }
        Long modelCount = null;
        try {
            Map<String, Object> payload = MAPPER.readValue(resp.body(),
                    new TypeReference<LinkedHashMap<String, Object>>() {
                    });
            for (String k : List.of("data", "models")) {
                if (payload.get(k) instanceof List<?> list) {
                    modelCount = (long) list.size();
                    break;
                }
            }
        } catch (Exception ignored) {
            // 响应不是 JSON：只报 HTTP 状态与片段，不编造模型数量
        }
        String detail = "HTTP " + resp.statusCode() + " · " + url;
        if (modelCount != null) {
            detail += " · 返回 " + modelCount + " 个模型";
        }
        detail += " · 响应：" + snippet(resp.body(), 240);

        Map<String, Object> extraOut = new LinkedHashMap<>();
        extraOut.put("url", url);
        extraOut.put("statusCode", resp.statusCode());
        extraOut.put("modelCount", modelCount);
        boolean ok = resp.statusCode() >= 200 && resp.statusCode() < 300;
        return new Object[] {ok, detail, extraOut};
    }

    // ==================================================================
    // PPL 语法规则库
    // ==================================================================
    @GetMapping("/grammar")
    public Map<String, Object> listGrammar(@RequestParam(defaultValue = "") String category,
                                           @RequestParam(defaultValue = "") String keyword,
                                           @RequestParam(defaultValue = "") String enabled,
                                           @RequestParam(required = false) String tenant,
                                           @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        StringBuilder sql = new StringBuilder("SELECT * FROM ai_grammar_rules WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (!"all".equals(effective)) {
            sql.append(" AND tenant_id = ?");
            params.add(effective);
        }
        if (!category.isEmpty()) {
            requireCategory(category);
            sql.append(" AND category = ?");
            params.add(category);
        }
        if (!keyword.isEmpty()) {
            sql.append(" AND (rule_key ILIKE ? OR rule_value ILIKE ?)");
            params.add("%" + keyword + "%");
            params.add("%" + keyword + "%");
        }
        if ("true".equals(enabled) || "false".equals(enabled)) {
            sql.append(" AND enabled = ?");
            params.add("true".equals(enabled));
        }
        sql.append(" ORDER BY category, priority DESC, id");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), params.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(grammarRow(r));
        }
        Map<String, Object> byCategory = new LinkedHashMap<>();
        for (String c : CATEGORY_KEYS) {
            byCategory.put(c, items.stream().filter(i -> c.equals(i.get("category"))).count());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        out.put("tenant", effective);
        out.put("byCategory", byCategory);
        return out;
    }

    @PostMapping("/grammar")
    public Map<String, Object> createGrammar(@RequestBody Map<String, Object> payload,
                                             @RequestParam(required = false) String tenant,
                                             @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("新增规则需指定具体租户");
        }
        String category = str(payload.get("category"));
        requireCategory(category);
        String ruleKey = str(payload.get("rule_key")).trim();
        if (ruleKey.isEmpty()) {
            throw BizException.badRequest("规则键不能为空");
        }
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    INSERT INTO ai_grammar_rules (tenant_id, category, rule_key, rule_value, priority, enabled, note)
                    VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING *
                    """, effective, category, ruleKey, str(payload.get("rule_value")),
                    intOf(payload.get("priority"), 0), boolOf(payload.get("enabled"), true),
                    str(payload.get("note")));
            return grammarRow(rows.get(0));
        } catch (RuntimeException ex) {
            if (isUniqueViolation(ex)) {
                throw BizException.conflict("同分类下规则键已存在");
            }
            throw new BizException(500, "保存失败：" + ex.getMessage());
        }
    }

    @GetMapping("/grammar/export")
    public ResponseEntity<byte[]> exportGrammar(@RequestParam(required = false) String tenant,
                                                @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        List<Map<String, Object>> rows = "all".equals(effective)
                ? jdbc.queryForList("SELECT tenant_id, category, rule_key, rule_value, priority, enabled, note "
                        + "FROM ai_grammar_rules ORDER BY category, id")
                : jdbc.queryForList("SELECT category, rule_key, rule_value, priority, enabled, note "
                        + "FROM ai_grammar_rules WHERE tenant_id = ? ORDER BY category, id", effective);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("version", 1);
        payload.put("exportedAt", nowStr());
        payload.put("rules", rows);
        byte[] content = prettyJson(payload).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header("Content-Disposition", "attachment; filename=\"ai-grammar-rules.json\"")
                .body(content);
    }

    @PostMapping("/grammar/import")
    public Map<String, Object> importGrammar(@RequestBody Map<String, Object> payload,
                                             @RequestParam(required = false) String tenant,
                                             @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("导入规则需指定具体租户");
        }
        String mode = str(payload.get("mode")).isEmpty() ? "merge" : str(payload.get("mode"));
        if (!"merge".equals(mode) && !"replace".equals(mode)) {
            throw BizException.badRequest("mode 只能是 merge 或 replace");
        }
        if ("replace".equals(mode)) {
            jdbc.update("DELETE FROM ai_grammar_rules WHERE tenant_id = ?", effective);
        }
        int created = 0;
        int updated = 0;
        for (Object o : listOf(payload.get("rules"))) {
            Map<String, Object> r = mapOf(o);
            String category = str(r.get("category"));
            requireCategory(category);
            String ruleKey = str(r.get("rule_key")).trim();
            if (ruleKey.isEmpty()) {
                continue;
            }
            List<Map<String, Object>> exists = jdbc.queryForList(
                    "SELECT id FROM ai_grammar_rules WHERE tenant_id = ? AND category = ? AND rule_key = ?",
                    effective, category, ruleKey);
            if (!exists.isEmpty()) {
                jdbc.update("""
                        UPDATE ai_grammar_rules SET rule_value = ?, priority = ?, enabled = ?, note = ?,
                               updated_at = now()
                         WHERE tenant_id = ? AND category = ? AND rule_key = ?
                        """, str(r.get("rule_value")), intOf(r.get("priority"), 0),
                        boolOf(r.get("enabled"), true), str(r.get("note")), effective, category, ruleKey);
                updated++;
            } else {
                jdbc.update("""
                        INSERT INTO ai_grammar_rules (tenant_id, category, rule_key, rule_value, priority, enabled, note)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """, effective, category, ruleKey, str(r.get("rule_value")),
                        intOf(r.get("priority"), 0), boolOf(r.get("enabled"), true), str(r.get("note")));
                created++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", created);
        out.put("updated", updated);
        out.put("mode", mode);
        out.put("tenant", effective);
        return out;
    }

    /** 从 ingest-service /meta 读真实 mapping，写入字段别名（不编造字段）。 */
    @PostMapping("/grammar/sync-fields")
    public Map<String, Object> syncFields(@RequestParam(required = false) String tenant,
                                          @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("同步字段需指定具体租户");
        }
        Map<String, Object> metaData;
        try {
            String url = INGEST_META_URL + (INGEST_META_URL.contains("?") ? "&" : "?") + "tenant="
                    + URLEncoder.encode(effective, StandardCharsets.UTF_8);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8)).GET();
            // ingest 的 /meta 需要登录态：把调用者令牌透传过去，否则同步永远 401
            if (auth != null && !auth.isBlank()) {
                builder.header("Authorization", auth);
            }
            HttpRequest req = builder.build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new IllegalStateException("HTTP " + resp.statusCode());
            }
            metaData = MAPPER.readValue(resp.body(), new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BizException(502, "读取 ingest-service /meta 失败：" + ex.getMessage());
        } catch (Exception ex) {
            throw new BizException(502, "读取 ingest-service /meta 失败：" + ex.getMessage());
        }

        Object fieldsRaw = metaData.get("fields");
        Map<String, String> normalized = new LinkedHashMap<>();
        if (fieldsRaw instanceof Map<?, ?> fm) {
            for (Map.Entry<?, ?> e : fm.entrySet()) {
                Object info = e.getValue();
                normalized.put(String.valueOf(e.getKey()),
                        info instanceof Map<?, ?> im ? str(im.get("type")) : String.valueOf(info));
            }
        } else if (fieldsRaw instanceof List<?> fl) {
            for (Object f : fl) {
                Map<String, Object> fm = mapOf(f);
                normalized.put(str(fm.get("name")), str(fm.get("type")));
            }
        }
        // .keyword 子字段不是独立业务字段；租户字段是检索上下文不是查询条件，
        // 导进来只会诱导模型生成无效过滤
        normalized.entrySet().removeIf(e -> e.getKey().isEmpty()
                || e.getKey().endsWith(".keyword")
                || Nl2Ppl.TENANT_FIELDS.contains(e.getKey()));
        if (normalized.isEmpty()) {
            throw new BizException(502, "/meta 未返回字段清单，未写入任何规则");
        }
        for (Map.Entry<String, String> e : normalized.entrySet()) {
            jdbc.update("""
                    INSERT INTO ai_grammar_rules (tenant_id, category, rule_key, rule_value, priority, enabled, note)
                    VALUES (?, 'field_alias', ?, ?, 10, TRUE, ?)
                    ON CONFLICT (tenant_id, category, rule_key) DO UPDATE
                    SET note = EXCLUDED.note, updated_at = now()
                    """, effective, e.getKey(), e.getKey(),
                    "来自 " + effective + " 索引真实 mapping（" + e.getValue()
                            + "）；同步不会覆盖人工编辑的映射值");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("synced", normalized.size());
        out.put("source", "ingest-service /meta");
        out.put("tenant", effective);
        out.put("index", metaData.get("index"));
        out.put("fields", normalized.keySet().stream().sorted().toList());
        return out;
    }

    /** 规则键字面命中预览：展示将注入模型的语法片段，不调用模型。 */
    @PostMapping("/grammar/preview")
    public Map<String, Object> previewGrammar(@RequestBody Map<String, Object> payload,
                                              @RequestParam(required = false) String tenant,
                                              @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        String q = str(payload.get("question")).trim();
        if (q.isEmpty()) {
            throw BizException.badRequest("question 不能为空");
        }
        String sql = "SELECT * FROM ai_grammar_rules WHERE enabled = TRUE "
                + "AND category IN ('term_mapping','field_alias','example','time_rule')";
        List<Object> params = new ArrayList<>();
        if (!"all".equals(effective)) {
            sql += " AND tenant_id = ?";
            params.add(effective);
        }
        sql += " ORDER BY priority DESC, id";
        List<Map<String, Object>> rows = jdbc.queryForList(sql, params.toArray());

        List<Map<String, Object>> hits = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String key = str(r.get("rule_key"));
            if (!key.isEmpty() && q.contains(key)) {
                Map<String, Object> hit = new LinkedHashMap<>();
                hit.put("category", r.get("category"));
                hit.put("ruleKey", key);
                hit.put("ruleValue", str(r.get("rule_value")));
                hits.add(hit);
                lines.add("[" + r.get("category") + "] " + key + " → " + str(r.get("rule_value")));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("question", q);
        out.put("matched", hits.size());
        out.put("hits", hits);
        out.put("promptContext", String.join("\n", lines));
        out.put("note", "仅做规则键字面命中预览，不调用模型；真实转换请点「转换为 PPL」。");
        return out;
    }

    @PutMapping("/grammar/{rid}")
    public Map<String, Object> updateGrammar(@PathVariable long rid,
                                             @RequestBody Map<String, Object> payload,
                                             @RequestParam(required = false) String tenant,
                                             @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("更新规则需指定具体租户");
        }
        String category = str(payload.get("category"));
        requireCategory(category);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE ai_grammar_rules SET category = ?, rule_key = ?, rule_value = ?,
                       priority = ?, enabled = ?, note = ?, updated_at = now()
                 WHERE id = ? AND tenant_id = ? RETURNING *
                """, category, str(payload.get("rule_key")).trim(), str(payload.get("rule_value")),
                intOf(payload.get("priority"), 0), boolOf(payload.get("enabled"), true),
                str(payload.get("note")), rid, effective);
        if (rows.isEmpty()) {
            throw BizException.notFound("规则不存在");
        }
        return grammarRow(rows.get(0));
    }

    @DeleteMapping("/grammar/{rid}")
    public Map<String, Object> deleteGrammar(@PathVariable long rid,
                                             @RequestParam(required = false) String tenant,
                                             @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("删除规则需指定具体租户");
        }
        List<Long> rows = jdbc.queryForList(
                "DELETE FROM ai_grammar_rules WHERE id = ? AND tenant_id = ? RETURNING id",
                Long.class, rid, effective);
        if (rows.isEmpty()) {
            throw BizException.notFound("规则不存在");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "deleted");
        out.put("id", rid);
        return out;
    }

    // ==================================================================
    // NL→PPL
    // ==================================================================
    @PostMapping("/nl2ppl")
    public Map<String, Object> nl2ppl(@RequestBody Map<String, Object> payload,
                                      @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, str(payload.get("tenant")));
        if ("all".equals(effective)) {
            throw BizException.badRequest("NL→PPL 需指定具体租户");
        }
        String q = str(payload.get("question")).trim();
        if (q.isEmpty()) {
            throw BizException.badRequest("question 不能为空");
        }
        // 模型接入为平台级配置：优先用指定接入，否则取全平台默认/首个已启用接入。
        // 租户只决定要生成哪个租户索引的语句，不决定用哪套模型。
        Long providerId = payload.get("provider_id") instanceof Number n ? n.longValue() : null;
        List<Map<String, Object>> rows = providerId != null
                ? jdbc.queryForList("SELECT * FROM ai_model_providers WHERE id = ? AND enabled = TRUE", providerId)
                : jdbc.queryForList("SELECT * FROM ai_model_providers WHERE enabled = TRUE "
                        + "ORDER BY is_default DESC, id LIMIT 1");
        if (rows.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", false);
            out.put("stage", "config");
            out.put("question", q);
            out.put("error", providerId != null ? "指定的模型接入不存在或已停用" : "没有已启用的模型接入配置");
            out.put("detail", "");
            out.put("hint", "到「模型接入」新增或启用一个接入");
            out.put("elapsedMs", 0);
            return out;
        }
        List<Map<String, Object>> rules;
        try {
            // 新租户（如 log-system）没有规则时按默认模板补一份，否则模型缺少术语映射，
            // 会把「告警日志」这类限定词直接丢掉，生成一条没有过滤条件的语句。
            AiBootstrap.ensureDefaultGrammar(jdbc, effective);
            rules = jdbc.queryForList("SELECT category, rule_key, rule_value, enabled FROM ai_grammar_rules "
                    + "WHERE enabled = TRUE AND tenant_id = ? ORDER BY priority DESC, id", effective);
        } catch (RuntimeException ex) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", false);
            out.put("stage", "grammar");
            out.put("question", q);
            out.put("error", "读取 PPL 语法规则库失败：" + ex.getMessage());
            out.put("detail", "");
            out.put("hint", "");
            out.put("elapsedMs", 0);
            return out;
        }
        // 租户清单用于"问句点名租户 vs 当前检索租户"一致性提示；查不到不影响主流程
        List<Map<String, Object>> tenants;
        try {
            tenants = jdbc.queryForList("SELECT code, name FROM tenants WHERE enabled ORDER BY id");
        } catch (RuntimeException ex) {
            tenants = List.of();
        }
        Map<String, Object> row = rows.get(0);
        String modelLabel = str(row.get("provider")) + "/"
                + (str(row.get("name")).isEmpty() ? "-" : str(row.get("name")));
        Map<String, Object> result = Nl2Ppl.generate(q, row, rules, effective,
                str(payload.get("model_name")), boolOf(payload.get("include_prompt"), false), tenants);
        if (Boolean.TRUE.equals(result.get("ok"))) {
            log.info("智能检索生成成功：模型 {}，问句「{}」，生成语句 {}",
                    modelLabel, snippet(q, 100), snippet(str(result.get("ppl")), 160));
        } else {
            log.warn("智能检索生成失败：模型 {}，阶段 {}，问句「{}」，原因 {}",
                    modelLabel, result.get("stage"), snippet(q, 100), result.get("error"));
        }
        return result;
    }

    // ==================================================================
    // AI 能力注册表
    // ==================================================================
    @GetMapping("/capabilities")
    public Map<String, Object> listCapabilities(@RequestParam(required = false) String tenant,
                                                @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        List<Map<String, Object>> rows = "all".equals(effective)
                ? jdbc.queryForList("SELECT * FROM ai_capabilities ORDER BY tenant_id, sort_order, cap_key")
                : jdbc.queryForList("SELECT * FROM ai_capabilities WHERE tenant_id = ? "
                        + "ORDER BY sort_order, cap_key", effective);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>(r);
            if (item.get("updated_at") != null) {
                item.put("updated_at", str(item.get("updated_at")));
            }
            if (!(item.get("config") instanceof Map)) {
                item.put("config", Jsonb.map(item.get("config")));
            }
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        out.put("tenant", effective);
        out.put("note", "status=available 表示运行时已接入；nl2ppl（自然语言转 PPL）已可用，其余能力待接入。");
        return out;
    }

    @PutMapping("/capabilities/{key}")
    public Map<String, Object> updateCapability(@PathVariable String key,
                                                @RequestBody Map<String, Object> payload,
                                                @RequestParam(required = false) String tenant,
                                                @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("更新能力需指定具体租户");
        }
        if (jdbc.queryForList("SELECT cap_key FROM ai_capabilities WHERE cap_key = ? AND tenant_id = ?",
                key, effective).isEmpty()) {
            throw BizException.notFound("能力不存在");
        }
        List<String> sets = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (payload.containsKey("enabled") && payload.get("enabled") != null) {
            sets.add("enabled = ?");
            params.add(boolOf(payload.get("enabled"), false));
        }
        if (payload.containsKey("config") && payload.get("config") != null) {
            sets.add("config = ?::jsonb");
            params.add(writeJson(payload.get("config")));
        }
        if (payload.containsKey("note") && payload.get("note") != null) {
            sets.add("note = ?");
            params.add(payload.get("note"));
        }
        if (sets.isEmpty()) {
            throw BizException.badRequest("没有需要更新的字段");
        }
        sets.add("updated_at = now()");
        params.add(key);
        params.add(effective);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "UPDATE ai_capabilities SET " + String.join(", ", sets)
                        + " WHERE cap_key = ? AND tenant_id = ? RETURNING *", params.toArray());
        Map<String, Object> item = new LinkedHashMap<>(rows.get(0));
        if (item.get("updated_at") != null) {
            item.put("updated_at", str(item.get("updated_at")));
        }
        if (!(item.get("config") instanceof Map)) {
            item.put("config", Jsonb.map(item.get("config")));
        }
        return item;
    }

    // ==================================================================
    // 工具
    // ==================================================================
    private void requireProviderAdmin(TenantSecurity.Identity identity) {
        if (!security.isAdmin(identity)) {
            throw BizException.forbidden("模型接入为平台级配置，仅平台管理员可修改");
        }
    }

    private static void requireKind(String kind) {
        if (!KIND_KEYS.contains(kind)) {
            throw BizException.badRequest("kind 必须是 " + KIND_KEYS + " 之一");
        }
    }

    private static void requireCategory(String category) {
        if (!CATEGORY_KEYS.contains(category)) {
            throw BizException.badRequest("category 必须是 " + CATEGORY_KEYS + " 之一");
        }
    }

    /** 顺序必须与 INSERT/UPDATE 的占位符完全对应：tenant_id + 9 个字段 + extra。 */
    private static Object[] values(String scope, Map<String, Object> payload, String apiKey) {
        return new Object[] {
                scope,
                str(payload.get("name")).trim(),
                str(payload.get("kind")),
                str(payload.get("provider")).trim().isEmpty() ? "custom" : str(payload.get("provider")).trim(),
                str(payload.get("base_url")).trim(),
                str(payload.get("model_name")).trim(),
                apiKey,
                Math.max(1, Math.min(intOf(payload.get("timeout"), 30), 300)),
                boolOf(payload.get("enabled"), true),
                str(payload.get("note")).trim(),
                writeJson(payload.get("extra") == null ? Map.of() : payload.get("extra"))};
    }

    private Map<String, Object> publicProvider(Map<String, Object> row) {
        Map<String, Object> r = new LinkedHashMap<>(row);
        // CLI 接入已下线：cli_path / cli_args / work_dir 仅保留在 DB 列中兼容旧数据
        r.remove("cli_args");
        r.remove("cli_path");
        r.remove("work_dir");
        r.put("tenant", r.get("tenant_id"));
        r.put("api_key", maskKey(str(r.get("api_key"))));
        r.put("api_key_set", !str(row.get("api_key")).isEmpty());
        for (String k : List.of("created_at", "updated_at")) {
            if (r.get(k) != null) {
                r.put(k, str(r.get(k)));
            }
        }
        Object extra = r.get("extra");
        // jsonb 由驱动取回时是 PGobject，必须显式解析，否则前端拿到 {"type":"jsonb","value":"..."}
        if (!(extra instanceof Map)) {
            r.put("extra", Jsonb.map(extra));
        }
        return r;
    }

    private Map<String, Object> grammarRow(Map<String, Object> r) {
        Map<String, Object> item = new LinkedHashMap<>(r);
        if (item.get("updated_at") != null) {
            item.put("updated_at", str(item.get("updated_at")));
        }
        return item;
    }

    private static String maskKey(String key) {
        String k = key == null ? "" : key;
        if (k.isEmpty()) {
            return "";
        }
        if (k.length() <= 8) {
            return "****";
        }
        return k.substring(0, 3) + "****" + k.substring(k.length() - 4);
    }

    private static boolean isUniqueViolation(Throwable ex) {
        Throwable t = ex;
        while (t != null) {
            String msg = String.valueOf(t.getMessage()).toLowerCase();
            if (msg.contains("duplicate key") || msg.contains("unique constraint")
                    || msg.contains("duplicate entry")) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    private static String nowStr() {
        return OffsetDateTime.now(CST).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private static String snippet(String text, int limit) {
        String t = text == null ? "" : text.trim().replace("\n", " ");
        return t.length() > limit ? t.substring(0, limit) : t;
    }

    private static String env(String name, String fallback) {
        return Config.get(name, fallback);
    }

    private static Map<String, String> kind(String key, String label, String desc, String hint) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("label", label);
        m.put("desc", desc);
        m.put("hint", hint);
        return m;
    }

    private static Map<String, String> preset(String label, String kind, String baseUrl,
                                              String model, String probePath) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("kind", kind);
        m.put("base_url", baseUrl);
        m.put("model_name", model);
        m.put("probe_path", probePath);
        return m;
    }

    private static Map<String, String> category(String key, String label) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("label", label);
        return m;
    }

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

    private static boolean boolOf(Object v, boolean fallback) {
        if (v == null) {
            return fallback;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(v));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asDict(Object value) {
        if (value instanceof Map<?, ?> m) {
            return new LinkedHashMap<>((Map<String, Object>) m);
        }
        if (value instanceof String s && !s.isEmpty()) {
            try {
                return MAPPER.readValue(s, new TypeReference<LinkedHashMap<String, Object>>() {
                });
            } catch (Exception ex) {
                return new LinkedHashMap<>();
            }
        }
        return new LinkedHashMap<>();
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

    private static String prettyJson(Object value) {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("JSON 序列化失败", ex);
        }
    }
}
