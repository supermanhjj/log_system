package com.nari.ruilog.ingest.pipeline;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 轻量 grok 引擎：%{PATTERN:field} → 命名捕获组（Python grok.py 的移植）。
 *
 * <p>不引入第三方 grok 包：现场是内网，新增依赖意味着交付包多带 jar。
 * grok 本质是「命名的正则片段集合」，标准库正则即可实现，模式表可按需扩展。
 *
 * <p>与 Python 的差异只在实现细节：Java 命名捕获组不允许下划线，
 * 这里把字段名统一替换成 g0/g1… 再映射回原名，因此 body_ts、severity_name
 * 这类字段仍可正常使用。
 */
public final class Grok {

    private static final Map<String, String> PATTERNS = new LinkedHashMap<>();

    static {
        PATTERNS.put("WORD", "\\w+");
        PATTERNS.put("DATA", ".*?");
        PATTERNS.put("GREEDYDATA", ".*");
        PATTERNS.put("NOTSPACE", "\\S+");
        PATTERNS.put("SPACE", "\\s*");
        PATTERNS.put("INT", "[+-]?\\d+");
        PATTERNS.put("NUMBER", "[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)");
        PATTERNS.put("BASE10NUM", "[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)");
        PATTERNS.put("QUOTEDSTRING", "\"(?:[^\"\\\\]|\\\\.)*\"");
        PATTERNS.put("UUID", "[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}");
        PATTERNS.put("IP", "(?:\\d{1,3}\\.){3}\\d{1,3}");
        PATTERNS.put("HOSTNAME", "[A-Za-z0-9][A-Za-z0-9_.-]*");
        PATTERNS.put("PATH", "(?:/[\\w._+~-]+)+/?");
        PATTERNS.put("MAC", "(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}");
        PATTERNS.put("YEAR", "\\d{4}");
        PATTERNS.put("MONTHNUM", "(?:0?[1-9]|1[0-2])");
        PATTERNS.put("MONTHDAY", "(?:0?[1-9]|[12]\\d|3[01])");
        PATTERNS.put("HOUR", "(?:[01]\\d|2[0-3])");
        PATTERNS.put("MINUTE", "[0-5]\\d");
        PATTERNS.put("SECOND", "(?:[0-5]\\d|60)");
        PATTERNS.put("TIMESTAMP_ISO8601",
                "\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d{2}:?\\d{2})?");
        PATTERNS.put("SYSLOGTIMESTAMP", "[A-Z][a-z]{2}\\s+\\d{1,2}\\s+\\d{2}:\\d{2}:\\d{2}");
        PATTERNS.put("HTTPDATE", "\\d{2}/[A-Za-z]{3}/\\d{4}:\\d{2}:\\d{2}:\\d{2}\\s[+-]\\d{4}");
        PATTERNS.put("LOGLEVEL",
                "(?:TRACE|DEBUG|INFO|NOTICE|WARN|WARNING|ERROR|ERR|FATAL|CRITICAL|SEVERE)");
        PATTERNS.put("JAVACLASS", "[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*");
        PATTERNS.put("JAVATHREAD", "[^\\]]+");
        PATTERNS.put("PYTHONFUNC", "[\\w.]+");
        PATTERNS.put("SYSLOG5424PRI", "<(?:\\d{1,3})>");
        PATTERNS.put("HTTPSTATUS", "[1-5]\\d{2}");
        PATTERNS.put("HTTPMETHOD", "(?:GET|POST|PUT|DELETE|HEAD|OPTIONS|PATCH|TRACE|CONNECT)");
        PATTERNS.put("URIPATH", "/\\S*");
        PATTERNS.put("COMMONAPACHELOG",
                "%{IP:clientip}\\s+%{NOTSPACE:ident}\\s+%{NOTSPACE:auth}\\s+"
                        + "\\[%{HTTPDATE:ts}\\]\\s+\"%{HTTPMETHOD:method}\\s+%{URIPATH:request}\\s+%{NOTSPACE:proto}\"\\s+"
                        + "%{HTTPSTATUS:status}\\s+%{INT:bytes}");
    }

    private static final Pattern TOKEN = Pattern.compile("%\\{(\\w+)(?::([A-Za-z_]\\w*))?\\}");
    private static final Pattern FIELD = Pattern.compile("^[A-Za-z_]\\w*$");
    private static final Pattern PY_NAMED = Pattern.compile("\\(\\?P<([A-Za-z_]\\w*)>");
    private static final Map<String, Compiled> CACHE = new ConcurrentHashMap<>();
    private static final int CACHE_MAX = 512;

    private Grok() {
    }

    public static class GrokException extends RuntimeException {
        public GrokException(String message) {
            super(message);
        }

        public GrokException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 编译产物：正则 + 捕获组下标 → 原字段名。 */
    public record Compiled(Pattern pattern, Map<Integer, String> namedIndexes, String source) {
    }

    private static final class Builder {
        final StringBuilder sb = new StringBuilder();
        final List<String[]> names = new ArrayList<>();
    }

    /** 展开 %{PATTERN:field}：带别名保留为捕获组，无名引用只当分组。 */
    private static void expand(String pattern, Builder builder, int depth) {
        if (depth > 5) {
            throw new GrokException("grok 模式嵌套超过 5 层，可能存在循环引用");
        }
        Matcher m = TOKEN.matcher(pattern);
        int last = 0;
        while (m.find()) {
            builder.sb.append(pattern, last, m.start());
            last = m.end();
            String name = m.group(1);
            String field = m.group(2);
            String inner = PATTERNS.get(name);
            if (inner == null) {
                throw new GrokException("未知 grok 模式：" + name);
            }
            String generated = "g" + builder.names.size();
            if (field != null) {
                builder.sb.append("(?<").append(generated).append('>');
                builder.names.add(new String[] {generated, field});
                expand(inner, builder, depth + 1);
                builder.sb.append(')');
            } else {
                builder.sb.append("(?:");
                expand(inner, builder, depth + 1);
                builder.sb.append(")");
            }
        }
        builder.sb.append(pattern.substring(last));
    }

    /** Python (?P<name>...) 写法转 Java（字段含下划线时同样改名后再映射回来）。 */
    private static String translatePythonGroups(String pattern, List<String[]> names) {
        Matcher m = PY_NAMED.matcher(pattern);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (m.find()) {
            out.append(pattern, last, m.start());
            last = m.end();
            String field = m.group(1);
            if (!FIELD.matcher(field).matches()) {
                throw new GrokException("非法捕获字段名：" + field);
            }
            String generated = "g" + names.size();
            names.add(new String[] {generated, field});
            out.append("(?<").append(generated).append('>');
        }
        out.append(pattern.substring(last));
        return out.toString();
    }

    /**
     * 扫描正则文本，算出每个命名组的捕获下标。
     * 只处理本引擎会生成的形态：(?<name> / (?: / (?= / (?! / (?&lt;= / (?&lt;!
     */
    private static Map<Integer, String> indexOf(String regex, List<String[]> names) {
        Map<String, String> byName = new LinkedHashMap<>();
        for (String[] pair : names) {
            byName.put(pair[0], pair[1]);
        }
        Map<Integer, String> out = new LinkedHashMap<>();
        int group = 0;
        boolean inClass = false;
        for (int i = 0; i < regex.length(); i++) {
            char c = regex.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (inClass) {
                if (c == ']') {
                    inClass = false;
                }
                continue;
            }
            if (c == '[') {
                inClass = true;
                continue;
            }
            if (c != '(') {
                continue;
            }
            if (i + 1 < regex.length() && regex.charAt(i + 1) == '?') {
                if (i + 2 < regex.length() && regex.charAt(i + 2) == '<') {
                    int gt = regex.indexOf('>', i);
                    if (gt < 0) {
                        continue;
                    }
                    String name = regex.substring(i + 3, gt);
                    if (name.startsWith("=") || name.startsWith("!")) {
                        continue; // 后行断言，不是捕获组
                    }
                    group++;
                    String field = byName.get(name);
                    if (field != null) {
                        out.put(group, field);
                    }
                }
                continue;
            }
            group++;
        }
        return out;
    }

    public static Compiled compile(String pattern) {
        if (pattern == null || pattern.isBlank()) {
            throw new GrokException("grok pattern 不能为空");
        }
        Compiled cached = CACHE.get(pattern);
        if (cached != null) {
            return cached;
        }
        Builder builder = new Builder();
        expand(pattern, builder, 0);
        String regex = builder.sb.toString();
        Compiled compiled;
        try {
            compiled = new Compiled(Pattern.compile(regex), indexOf(regex, builder.names), regex);
        } catch (PatternSyntaxException ex) {
            throw new GrokException("grok 表达式不是合法正则：" + ex.getDescription(), ex);
        }
        if (CACHE.size() < CACHE_MAX) {
            CACHE.put(pattern, compiled);
        }
        return compiled;
    }

    public static Map<String, Object> parse(String pattern, String text) {
        Compiled compiled = compile(pattern);
        Matcher m = compiled.pattern().matcher(text == null ? "" : text);
        if (!m.find()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<Integer, String> e : compiled.namedIndexes().entrySet()) {
            String value = m.group(e.getKey());
            if (value != null) {
                out.put(e.getValue(), value);
            }
        }
        int total = m.groupCount();
        int unnamed = 0;
        for (int i = 1; i <= total; i++) {
            if (compiled.namedIndexes().containsKey(i)) {
                continue;
            }
            String value = m.group(i);
            if (value == null) {
                continue;
            }
            String key = "group" + i;
            out.putIfAbsent(key, value);
        }
        return out;
    }

    /** 保存解析器前的校验：返回捕获字段列表，前端可即时提示。 */
    public static Map<String, Object> validatePattern(String pattern) {
        Compiled compiled = compile(pattern);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fields", new ArrayList<>(new TreeSet<>(compiled.namedIndexes().values())));
        out.put("regex", compiled.source());
        return out;
    }

    /** 正则解析器：Python (?P<x>) 写法同样支持。 */
    public static Compiled compileRegex(String pattern) {
        if (pattern == null || pattern.isBlank()) {
            throw new GrokException("regex 解析器缺少 pattern");
        }
        Compiled cached = CACHE.get("regex:" + pattern);
        if (cached != null) {
            return cached;
        }
        List<String[]> names = new ArrayList<>();
        String translated = translatePythonGroups(pattern, names);
        Compiled compiled;
        try {
            compiled = new Compiled(Pattern.compile(translated), indexOf(translated, names), translated);
        } catch (PatternSyntaxException ex) {
            throw new GrokException("regex 表达式不是合法正则：" + ex.getDescription(), ex);
        }
        if (CACHE.size() < CACHE_MAX) {
            CACHE.put("regex:" + pattern, compiled);
        }
        return compiled;
    }
}
