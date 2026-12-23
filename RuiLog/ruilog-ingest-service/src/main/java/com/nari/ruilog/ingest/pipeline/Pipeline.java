package com.nari.ruilog.ingest.pipeline;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.schema.LogSchema;
import com.nari.ruilog.ingest.util.Json;
import com.nari.ruilog.ingest.util.Times;

/**
 * 服务端解析管线执行层：匹配 → 抽取 → 映射 → 归属建议（Python pipeline.py 移植）。
 *
 * <p>三种模式（PIPELINE_MODE）：
 * <ul>
 *   <li>active（默认）解析结果覆盖 level / host / message 等契约字段；source / app / tenant_id 身份字段已有值时不覆盖</li>
 *   <li>shadow 只写 attrs.__shadow，主字段走老链路，便于逐条比对</li>
 *   <li>off 完全停用</li>
 * </ul>
 * 未匹配仍保留原文并标 parse_status=unmatched，绝不丢弃。规则缓存 30 秒。
 */
@Component
public class Pipeline {

    private static final Logger log = LoggerFactory.getLogger(Pipeline.class);

    public static final String MODE;
    public static final int CACHE_TTL;

    static {
        String mode = Env.get("PIPELINE_MODE", "active").toLowerCase(Locale.ROOT);
        MODE = List.of("off", "shadow", "active").contains(mode) ? mode : "active";
        CACHE_TTL = Env.getInt("PIPELINE_CACHE_TTL", 30);
    }

    private final PipelineStore store;

    private volatile long cacheAt;
    private volatile List<Map<String, Object>> rules = List.of();
    private volatile Map<Integer, Map<String, Object>> parsers = Map.of();

    private final AtomicLong processed = new AtomicLong();
    private final AtomicLong matched = new AtomicLong();
    private final AtomicLong unmatched = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();

    /** 采集端/配置确定的身份字段：解析规则只能补充空值，不能覆盖已有值。 */
    private static final Set<String> IDENTITY_FIELDS = Set.of("source", "app", "tenant_id");

    public Pipeline(PipelineStore store) {
        this.store = store;
    }

    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", MODE);
        out.put("enabled", !"off".equals(MODE));
        out.put("rules", rules.size());
        out.put("cacheAgeSec", cacheAt > 0
                ? Math.round(Math.max(0, (System.currentTimeMillis() - cacheAt) / 100.0)) / 10.0 : null);
        out.put("processed", processed.get());
        out.put("matched", matched.get());
        out.put("unmatched", unmatched.get());
        out.put("errors", errors.get());
        return out;
    }

    public void invalidate() {
        cacheAt = 0;
    }

    /** 供管理接口与重放使用：当前生效的规则与解析器。 */
    public synchronized Object[] load() {
        long now = System.currentTimeMillis();
        if (!rules.isEmpty() && now - cacheAt < CACHE_TTL * 1000L) {
            return new Object[] {rules, parsers};
        }
        List<Map<String, Object>> loaded = PipelineStore.normalizeRows(store.listPipelines(true));
        List<Map<String, Object>> parserRows = PipelineStore.normalizeRows(store.listParsers(false));
        Map<Integer, Map<String, Object>> map = new LinkedHashMap<>();
        for (Map<String, Object> p : parserRows) {
            Integer id = LogSchema.toInt(p.get("id"));
            if (id != null) {
                map.put(id, p);
            }
        }
        rules = loaded;
        parsers = map;
        cacheAt = now;
        return new Object[] {rules, parsers};
    }

    public List<Map<String, Object>> rules() {
        return rules;
    }

    public Map<Integer, Map<String, Object>> parsers() {
        return parsers;
    }

    private static String isoUtc(Object value) {
        if (value == null || "".equals(value)) {
            return null;
        }
        if (value instanceof Number) {
            return Times.toIsoUtc(value);
        }
        String s = String.valueOf(value).trim();
        if (Times.isNumeric(s)) {
            try {
                return Times.toIsoUtc(Double.parseDouble(s));
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        for (String fmt : List.of("yyyy-MM-dd HH:mm:ss.SSS", "yyyy-MM-dd HH:mm:ss")) {
            try {
                java.time.LocalDateTime dt = java.time.LocalDateTime.parse(s,
                        java.time.format.DateTimeFormatter.ofPattern(fmt));
                return Times.isoUtc(dt.toInstant(java.time.ZoneOffset.UTC));
            } catch (Exception ignored) {
                // 继续尝试 ISO
            }
        }
        try {
            return Times.isoUtc(java.time.OffsetDateTime.parse(s).toInstant());
        } catch (Exception ignored) {
            // 带 Z 结尾的标准串无需解析
        }
        return s.contains("T") && s.endsWith("Z") ? s : null;
    }

    /** 规则匹配：所有条件 AND；列表值表示任一命中。 */
    public static boolean matches(Map<String, Object> rule, Map<String, Object> doc) {
        Map<String, Object> m = Json.mapOf(rule.get("match"));
        for (String key : List.of("log_class", "source_type", "app", "source", "host", "level")) {
            Object want = m.get(key);
            if (want == null || "".equals(want)) {
                continue;
            }
            List<Object> wanted = want instanceof List<?> list ? new ArrayList<>(list) : List.of(want);
            String got = LogSchema.str(doc.get(key));
            boolean hit = false;
            for (Object w : wanted) {
                if (String.valueOf(w).equals(got)) {
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                return false;
            }
        }
        Object globs = m.get("path_glob");
        if (globs != null && !"".equals(globs)) {
            String src = LogSchema.str(doc.get("src_file"));
            List<Object> patterns = globs instanceof List<?> list ? new ArrayList<>(list) : List.of(globs);
            boolean any = false;
            for (Object g : patterns) {
                if (globMatch(src, String.valueOf(g))) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                return false;
            }
        }
        return true;
    }

    private static boolean globMatch(String text, String glob) {
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            switch (c) {
                case '*' -> regex.append(".*");
                case '?' -> regex.append('.');
                case '.', '(', ')', '+', '|', '^', '$', '@', '%', '{', '}', '\\' -> regex.append('\\').append(c);
                case '[' -> {
                    int end = glob.indexOf(']', i + 1);
                    if (end > 0) {
                        String body = glob.substring(i + 1, end);
                        regex.append('[').append(body.startsWith("!") ? "^" + body.substring(1) : body).append(']');
                        i = end;
                    } else {
                        regex.append("\\[");
                    }
                }
                default -> regex.append(c);
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString(), Pattern.DOTALL).matcher(text).matches();
    }

    /** 映射：目标字段 ← 解析字段。支持 "字段:int" / ":float" / ":str" 类型转换。 */
    public static Map<String, Object> applyMapping(Map<String, Object> fields, Map<String, Object> mapping) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (mapping == null) {
            return out;
        }
        for (Map.Entry<String, Object> e : mapping.entrySet()) {
            String src = String.valueOf(e.getValue());
            String cast = null;
            int colon = src.lastIndexOf(':');
            if (colon > 0 && List.of("int", "float", "str").contains(src.substring(colon + 1))) {
                cast = src.substring(colon + 1);
                src = src.substring(0, colon);
            }
            Object value = fields.get(src);
            if (value == null) {
                int dot = src.lastIndexOf('.');
                value = fields.get(dot >= 0 ? src.substring(dot + 1) : src);
            }
            if (value == null || "".equals(value)) {
                continue;
            }
            try {
                if ("int".equals(cast)) {
                    value = (int) Double.parseDouble(String.valueOf(value));
                } else if ("float".equals(cast)) {
                    value = Double.parseDouble(String.valueOf(value));
                } else if ("str".equals(cast)) {
                    value = String.valueOf(value);
                }
            } catch (NumberFormatException ex) {
                continue;
            }
            out.put(e.getKey(), value);
        }
        return out;
    }

    private static int priority(Map<String, Object> rule) {
        Object raw = rule.get("priority");
        if (raw == null || "".equals(raw)) {
            return 100;
        }
        Integer v = LogSchema.toInt(raw);
        return v == null ? 100 : v;
    }

    /** 按 priority 从小到大找第一条命中的规则并执行。 */
    public static Map<String, Object> executeOne(Map<String, Object> doc,
                                                 List<Map<String, Object>> rules,
                                                 Map<Integer, Map<String, Object>> parserMap) {
        Object rawObj = doc.get("raw");
        if (rawObj == null || "".equals(rawObj) || (rawObj instanceof String s && s.isEmpty())) {
            rawObj = doc.get("message");
        }
        if (rawObj == null || "".equals(rawObj)) {
            rawObj = doc.get("log");
        }
        String raw = rawObj == null ? "" : String.valueOf(rawObj);

        List<Map<String, Object>> ordered = new ArrayList<>(rules);
        ordered.sort(Comparator.comparingInt(Pipeline::priority));
        for (Map<String, Object> rule : ordered) {
            if (!matches(rule, doc)) {
                continue;
            }
            Integer parserId = LogSchema.toInt(rule.get("parser_id"));
            Map<String, Object> pdef = parserId == null ? null : parserMap.get(parserId);
            if (pdef == null) {
                continue;
            }
            Map<String, Object> fields;
            try {
                fields = Parsers.parse(Json.mapOf(pdef.get("definition")), raw);
            } catch (RuntimeException ex) {
                continue; // 单条规则定义写错不能阻断整批日志
            }
            if (fields == null || fields.isEmpty()) {
                continue;
            }
            Map<String, Object> mapped = applyMapping(fields, Json.mapOf(rule.get("mapping")));
            if (mapped.get("@timestamp") != null) {
                String iso = isoUtc(mapped.get("@timestamp"));
                if (iso != null) {
                    mapped.put("@timestamp", iso);
                }
            }
            if (mapped.get("level") != null) {
                mapped.put("level", LogSchema.normalizeLevel(Map.of("level", LogSchema.str(mapped.get("level")))));
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("matched", true);
            result.put("pipelineId", rule.get("id"));
            result.put("pipelineName", rule.get("name"));
            result.put("parserId", pdef.get("id"));
            result.put("fields", fields);
            result.put("mapped", mapped);
            result.put("tenantCode", LogSchema.str(rule.get("tenant_code")));
            return result;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("matched", false);
        result.put("pipelineId", null);
        result.put("fields", new LinkedHashMap<>());
        result.put("mapped", new LinkedHashMap<>());
        result.put("tenantCode", "");
        return result;
    }

    /** 就地处理一批日志。 */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> process(List<Map<String, Object>> docs, String tenant) {
        process(docs, tenant, null);
        return docs;
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> process(List<Map<String, Object>> docs, String tenant, String mode) {
        String useMode = (mode == null ? MODE : mode.toLowerCase(Locale.ROOT));
        if ("off".equals(useMode) || docs == null || docs.isEmpty()) {
            return docs;
        }
        processed.addAndGet(docs.size());
        try {
            load();
        } catch (RuntimeException ex) {
            log.warn("解析规则加载失败，本批跳过解析：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            return docs;
        }
        if (rules.isEmpty()) {
            return docs;
        }
        for (Map<String, Object> doc : docs) {
            Map<String, Object> result;
            try {
                result = executeOne(doc, rules, parsers);
            } catch (RuntimeException ex) {
                log.warn("日志解析异常，已保留原始记录：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
                attrs(doc).put("__parse_error", LogSchema.truncate(ex.getMessage(), 120));
                errors.incrementAndGet();
                continue;
            }
            boolean isMatched = Boolean.TRUE.equals(result.get("matched"));
            if ("active".equals(useMode) && isMatched) {
                applyMappedFields(doc, Json.mapOf(result.get("mapped")));
                doc.put("parse_status", "parsed");
            } else {
                Map<String, Object> shadow = new LinkedHashMap<>();
                shadow.put("pipelineId", result.get("pipelineId"));
                shadow.put("fields", result.get("fields"));
                shadow.put("mapped", result.get("mapped"));
                attrs(doc).put("__shadow", shadow);
                doc.put("parse_status", isMatched ? "parsed" : "unmatched");
            }
            if (isMatched) {
                matched.incrementAndGet();
            } else {
                unmatched.incrementAndGet();
            }
            String tenantCode = LogSchema.str(result.get("tenantCode"));
            if (!tenantCode.isEmpty()) {
                // 归属建议只记录：真正归属由安全校验决定，解析规则不能直接写租户
                attrs(doc).put("__tenant_hint", tenantCode);
            }
        }
        return docs;
    }

    /** 把解析映射写回文档；source/app/tenant_id 等身份字段不允许被解析结果覆盖。 */
    static void applyMappedFields(Map<String, Object> doc, Map<String, Object> mapped) {
        for (Map.Entry<String, Object> e : mapped.entrySet()) {
            String key = e.getKey();
            if (key.startsWith("attrs.")) {
                attrs(doc).put(key.substring("attrs.".length()), e.getValue());
                continue;
            }
            if (IDENTITY_FIELDS.contains(key)) {
                Object current = doc.get(key);
                if (current != null && !String.valueOf(current).isBlank()) {
                    continue;
                }
            }
            doc.put(key, e.getValue());
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> attrs(Map<String, Object> doc) {
        Object existing = doc.get("attrs");
        if (existing instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        doc.put("attrs", created);
        return created;
    }

    /** 试解析：贴一段真实日志，实时看抽取和映射结果。 */
    public static Map<String, Object> preview(Map<String, Object> parserDef, String sample,
                                              Map<String, Object> mapping) {
        Map<String, Object> fields = Parsers.parse(parserDef, sample);
        Map<String, Object> out = new LinkedHashMap<>();
        if (fields == null) {
            out.put("matched", false);
            out.put("fields", new LinkedHashMap<>());
            out.put("mapped", new LinkedHashMap<>());
            return out;
        }
        Map<String, Object> mapped = applyMapping(fields, mapping == null ? Map.of() : mapping);
        if (mapped.get("@timestamp") != null) {
            String iso = isoUtc(mapped.get("@timestamp"));
            mapped.put("@timestamp", iso != null ? iso : mapped.get("@timestamp"));
        }
        out.put("matched", true);
        out.put("fields", fields);
        out.put("mapped", mapped);
        return out;
    }
}
