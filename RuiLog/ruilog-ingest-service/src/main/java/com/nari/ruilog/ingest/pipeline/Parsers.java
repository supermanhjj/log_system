package com.nari.ruilog.ingest.pipeline;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;

import com.nari.ruilog.ingest.schema.LogSchema;
import com.nari.ruilog.ingest.util.Json;

/**
 * 五类解析器：json / grok / regex / delimiter / kv（Python parsers.py 移植）。
 *
 * <p>统一契约：返回 null 表示「这条日志不匹配该解析器」，调用方据此标
 * parse_status=unmatched，日志本身仍要入库——静默丢弃会让现场「配了没生效」无从发现。
 */
public final class Parsers {

    public static final List<String> PARSER_TYPES = List.of("json", "grok", "regex", "delimiter", "kv");

    private Parsers() {
    }

    private static Object getPath(Object obj, String path) {
        Object cur = obj;
        for (String part : path.split("\\.")) {
            if (!(cur instanceof Map<?, ?> map) || !map.containsKey(part)) {
                return null;
            }
            cur = map.get(part);
        }
        return cur;
    }

    private static Map<String, Object> parseJson(Map<String, Object> definition, Object text) {
        Map<String, Object> obj;
        if (text instanceof Map<?, ?>) {
            obj = Json.mapOf(text);
        } else {
            Object parsed = Json.readAny(String.valueOf(text == null ? "" : text));
            if (!(parsed instanceof Map<?, ?>)) {
                return null;
            }
            obj = Json.mapOf(parsed);
        }
        Map<String, Object> extract = Json.mapOf(definition.get("extract"));
        Map<String, Object> out = new LinkedHashMap<>();
        if (!extract.isEmpty()) {
            for (Map.Entry<String, Object> e : extract.entrySet()) {
                Object v = getPath(obj, String.valueOf(e.getValue()));
                if (v != null) {
                    out.put(e.getKey(), v);
                }
            }
            return out;
        }
        for (Map.Entry<String, Object> e : obj.entrySet()) {
            Object v = e.getValue();
            if (v instanceof String || v instanceof Number || v instanceof Boolean) {
                out.put(e.getKey(), v);
            }
        }
        return out;
    }

    private static Map<String, Object> parseRegex(Map<String, Object> definition, String text) {
        String pattern = LogSchema.str(definition.get("pattern"));
        if (pattern.isEmpty()) {
            throw new IllegalArgumentException("regex 解析器缺少 pattern");
        }
        Grok.Compiled compiled = Grok.compileRegex(pattern);
        Matcher m = compiled.pattern().matcher(text == null ? "" : text);
        if (!m.find()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<Integer, String> e : compiled.namedIndexes().entrySet()) {
            String v = m.group(e.getKey());
            if (v != null) {
                out.put(e.getValue(), v);
            }
        }
        return out;
    }

    private static List<String> splitCsv(String line, String separator) {
        // 与 Python csv.reader 一致：支持双引号包裹与 "" 转义
        List<String> cells = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (separator.indexOf(c) >= 0) {
                cells.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        cells.add(cur.toString());
        return cells;
    }

    private static Map<String, Object> parseDelimiter(Map<String, Object> definition, String text) {
        String sep = LogSchema.str(definition.getOrDefault("separator", ","));
        List<Object> fields = Json.listOf(definition.get("fields"));
        if (fields.isEmpty()) {
            throw new IllegalArgumentException("delimiter 解析器缺少 fields");
        }
        String firstLine = text == null ? "" : text.split("\n", 2)[0];
        List<String> row = splitCsv(firstLine, sep.isEmpty() ? "," : sep);
        if (row.isEmpty()) {
            return null;
        }
        if (row.size() != fields.size()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < fields.size(); i++) {
            out.put(String.valueOf(fields.get(i)), row.get(i).strip());
        }
        return out;
    }

    private static Map<String, Object> parseKv(Map<String, Object> definition, String text) {
        String sep = LogSchema.str(definition.getOrDefault("separator", "="));
        String split = LogSchema.str(definition.getOrDefault("split", " "));
        List<Object> fieldList = Json.listOf(definition.get("fields"));
        Map<String, Object> out = new LinkedHashMap<>();
        String[] items = (text == null ? "" : text).split(split.isEmpty() ? " " : split, -1);
        for (String item : items) {
            if (item.isEmpty() || !item.contains(sep)) {
                continue;
            }
            int idx = item.indexOf(sep);
            String k = item.substring(0, idx).strip();
            String v = item.substring(idx + sep.length()).strip();
            if (!fieldList.isEmpty() && !fieldList.contains(k)) {
                continue;
            }
            if (v.startsWith("\"") && v.endsWith("\"") && v.length() >= 2) {
                v = v.substring(1, v.length() - 1);
            } else if (v.startsWith("'") && v.endsWith("'") && v.length() >= 2) {
                v = v.substring(1, v.length() - 1);
            }
            out.put(k, v);
        }
        return out.isEmpty() ? null : out;
    }

    /** 按解析器类型抽取字段。未匹配返回 null；定义错误抛 IllegalArgumentException。 */
    public static Map<String, Object> parse(Map<String, Object> definition, Object text) {
        if (definition == null) {
            throw new IllegalArgumentException("解析器定义必须是 JSON 对象");
        }
        String kind = LogSchema.str(definition.get("type")).toLowerCase();
        if (!PARSER_TYPES.contains(kind)) {
            throw new IllegalArgumentException("不支持的解析器类型：" + kind
                    + "（可选 " + String.join("/", PARSER_TYPES) + "）");
        }
        String asText = text instanceof String s ? s : LogSchema.str(text);
        return switch (kind) {
            case "json" -> parseJson(definition, text);
            case "grok" -> Grok.parse(LogSchema.str(definition.get("pattern")), asText);
            case "regex" -> parseRegex(definition, asText);
            case "delimiter" -> parseDelimiter(definition, asText);
            default -> parseKv(definition, asText);
        };
    }

    /** 保存解析器前的校验：编译一次，返回字段列表供 UI 提示。 */
    public static Map<String, Object> validate(Map<String, Object> definition) {
        String kind = LogSchema.str((definition == null ? Map.of() : definition).get("type")).toLowerCase();
        if (!PARSER_TYPES.contains(kind)) {
            throw new IllegalArgumentException("不支持的解析器类型：" + kind);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        switch (kind) {
            case "grok" -> {
                return Grok.validatePattern(LogSchema.str(definition.get("pattern")));
            }
            case "regex" -> {
                try {
                    Grok.Compiled compiled = Grok.compileRegex(LogSchema.str(definition.get("pattern")));
                    out.put("fields", new ArrayList<>(new TreeSet<>(compiled.namedIndexes().values())));
                } catch (Grok.GrokException ex) {
                    throw new IllegalArgumentException(ex.getMessage());
                }
                return out;
            }
            case "delimiter" -> {
                List<Object> fields = Json.listOf(definition.get("fields"));
                if (fields.isEmpty()) {
                    throw new IllegalArgumentException("delimiter 解析器需要 fields");
                }
                out.put("fields", fields.stream().map(String::valueOf).toList());
                return out;
            }
            case "kv" -> {
                List<Object> fields = Json.listOf(definition.get("fields"));
                out.put("fields", fields.stream().map(String::valueOf).toList());
                return out;
            }
            default -> {
                out.put("fields", new ArrayList<>(new TreeSet<>(Json.mapOf(definition.get("extract")).keySet())));
                return out;
            }
        }
    }
}
