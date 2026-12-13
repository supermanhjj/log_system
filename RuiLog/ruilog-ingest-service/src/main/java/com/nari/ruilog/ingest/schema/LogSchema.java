package com.nari.ruilog.ingest.schema;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.util.Times;

/**
 * 多类型日志的字段契约与归一化规则（Python log_schema.py 的逐条移植，纯函数）。
 *
 * <p>系统日志带 facility/severity、中间件带 upstream 状态、数据库带慢查询耗时，
 * 它们的"级别"表达方式完全不同（authpriv.warn / # / [Warning]）。不归一就入库，
 * 检索页的 level 维度会乱、告警规则也没法写。
 */
public final class LogSchema {

    public static final String DEFAULT_FALLBACK = "INFO";
    public static final String FALLBACK_LEVEL;

    static {
        String configured = Env.get("INGEST_FALLBACK_LEVEL", DEFAULT_FALLBACK).toUpperCase(Locale.ROOT);
        FALLBACK_LEVEL = Set.of("DEBUG", "INFO", "WARN", "ERROR", "FATAL").contains(configured)
                ? configured : DEFAULT_FALLBACK;
    }

    public static final double CONTINUATION_WINDOW_SEC = Env.getDouble("INGEST_CONTINUATION_WINDOW_SEC", 5.0);
    public static final int CONTINUATION_MAX_CHARS = Env.getInt("INGEST_CONTINUATION_MAX_CHARS", 8000);

    public static final Set<String> LOG_CLASSES =
            Set.of("system", "middleware", "database", "business", "network", "container");

    public static final Map<String, String> SOURCE_TYPE_CLASS = Map.ofEntries(
            Map.entry("syslog", "system"), Map.entry("auth", "system"), Map.entry("kern", "system"),
            Map.entry("cron", "system"), Map.entry("journald", "system"), Map.entry("dmesg", "system"),
            Map.entry("nginx-access", "middleware"), Map.entry("nginx-error", "middleware"),
            Map.entry("redis", "middleware"), Map.entry("kafka", "middleware"),
            Map.entry("tomcat", "middleware"), Map.entry("rabbitmq", "middleware"),
            Map.entry("zookeeper", "middleware"), Map.entry("haproxy", "middleware"),
            Map.entry("mysql-error", "database"), Map.entry("mysql-slow", "database"),
            Map.entry("postgres", "database"), Map.entry("oracle-alert", "database"),
            Map.entry("mssql-error", "database"), Map.entry("app", "business"),
            Map.entry("firewall", "network"), Map.entry("switch", "network"));

    public static final Map<String, String> FACILITY_SOURCE_TYPE = Map.of(
            "auth", "auth", "authpriv", "auth", "security", "auth",
            "kern", "kern", "cron", "cron", "dmesg", "kern");

    public static final Map<Integer, String> SEVERITY_TO_LEVEL = Map.of(
            0, "FATAL", 1, "FATAL", 2, "FATAL", 3, "ERROR", 4, "WARN",
            5, "INFO", 6, "INFO", 7, "DEBUG");

    public static final Map<String, String> LEVEL_WORDS = Map.ofEntries(
            Map.entry("emerg", "FATAL"), Map.entry("emergency", "FATAL"), Map.entry("alert", "FATAL"),
            Map.entry("crit", "FATAL"), Map.entry("critical", "FATAL"), Map.entry("panic", "FATAL"),
            Map.entry("fatal", "FATAL"), Map.entry("err", "ERROR"), Map.entry("error", "ERROR"),
            Map.entry("severe", "ERROR"), Map.entry("warn", "WARN"), Map.entry("warning", "WARN"),
            Map.entry("notice", "INFO"), Map.entry("info", "INFO"), Map.entry("log", "INFO"),
            Map.entry("statement", "INFO"), Map.entry("system", "INFO"), Map.entry("note", "INFO"),
            Map.entry("detail", "INFO"), Map.entry("debug", "DEBUG"), Map.entry("trace", "DEBUG"));

    public static final Map<String, String> REDIS_LEVEL_CHAR =
            Map.of("#", "WARN", "*", "INFO", "-", "INFO", ".", "DEBUG");

    public static final List<String> ATTR_KEYS = List.of(
            "query_time", "lock_time", "rows_sent", "rows_examined", "dbuser",
            "remote_addr", "remote_user", "request", "body_bytes", "referer", "user_agent",
            "err_code", "thread", "conn_id", "tid", "role", "duration_ms", "syslog_severity");

    /** 续行形态：Java 栈帧（at x.y(...)、Caused by、... N common frames）、Python traceback 行。 */
    private static final Pattern CONT = Pattern.compile(
            "^\\s*(?:at [\\w$.]+\\(|\\.{3} \\d+ (?:more|common frames omitted)|Caused by:|Suppressed:|"
                    + "Traceback \\(most recent call last\\):|File \"[^\"]+\", line \\d+)");

    private static final List<String> STREAM_KEYS = List.of("src_file", "file", "filename", "path");
    private static final List<String> TEXT_KEYS = List.of("message", "msg", "log", "raw");
    private static final List<String> TS_KEYS = List.of("date", "time", "timestamp", "@timestamp", "ts");

    private static final List<Pattern> SECRET_PATTERNS = List.of(
            Pattern.compile("(?i)\\b(password|passwd|pwd)\\s*[=:]\\s*(['\"]?)([^\\s'\"&;,]+)\\2"),
            Pattern.compile("(?i)(--password[= ]+)([^\\s'\"]+)"),
            Pattern.compile("(?i)\\b(authorization)\\s*:\\s*(bearer|basic)\\s+[A-Za-z0-9._\\-+/=]+"),
            Pattern.compile("(?i)\\b(token|secret|access_key|accesskey|api_key|apikey)\\s*[=:]\\s*(['\"]?)([^\\s'\"&;,]+)\\2"),
            Pattern.compile("(?i)\\b([a-z][a-z0-9+.\\-]*://[^/\\s:@]+):([^/\\s@]+)@"));

    private LogSchema() {
    }

    public record LevelSource(String level, String source) {
    }

    public static String inferLogClass(Map<String, Object> doc) {
        String raw = str(doc.get("log_class")).trim().toLowerCase(Locale.ROOT);
        if (LOG_CLASSES.contains(raw)) {
            return raw;
        }
        String st = str(doc.get("source_type")).trim().toLowerCase(Locale.ROOT);
        String mapped = SOURCE_TYPE_CLASS.get(st);
        return mapped != null ? mapped : "business";
    }

    public static String inferSourceType(Map<String, Object> doc, String logClass) {
        String st = str(doc.get("source_type")).trim().toLowerCase(Locale.ROOT);
        String facility = str(doc.get("facility")).trim().toLowerCase(Locale.ROOT);
        if (FACILITY_SOURCE_TYPE.containsKey(facility)) {
            return FACILITY_SOURCE_TYPE.get(facility);
        }
        if (SOURCE_TYPE_CLASS.containsKey(st)) {
            return st;
        }
        return switch (logClass) {
            case "system" -> "syslog";
            case "middleware" -> "middleware";
            case "database" -> "database";
            default -> "app";
        };
    }

    /** 归一级别并给出判定依据；不再产出 UNKNOWN，兜底显式标 fallback。 */
    public static LevelSource levelWithSource(Map<String, Object> doc) {
        String lv = str(doc.get("level")).trim();
        String upper = lv.toUpperCase(Locale.ROOT);
        if (Set.of("DEBUG", "INFO", "WARN", "ERROR", "FATAL").contains(upper)) {
            return new LevelSource(upper, "explicit");
        }
        if (!lv.isEmpty()) {
            String mapped = LEVEL_WORDS.get(lv.toLowerCase(Locale.ROOT));
            if (mapped != null) {
                return new LevelSource(mapped, "explicit");
            }
        }

        Object sev = doc.get("severity");
        if (sev != null && !"".equals(sev)) {
            Integer n = toInt(sev);
            if (n != null && SEVERITY_TO_LEVEL.containsKey(n)) {
                return new LevelSource(SEVERITY_TO_LEVEL.get(n), "severity");
            }
        }

        String sevName = str(doc.get("severity_name")).trim().toLowerCase(Locale.ROOT);
        if (LEVEL_WORDS.containsKey(sevName)) {
            return new LevelSource(LEVEL_WORDS.get(sevName), "severity_name");
        }

        String ch = str(doc.get("level_char")).trim();
        if (REDIS_LEVEL_CHAR.containsKey(ch)) {
            return new LevelSource(REDIS_LEVEL_CHAR.get(ch), "level_char");
        }

        Integer status = toInt(doc.get("status"));
        int code = status == null ? 0 : status;
        if (code >= 500) {
            return new LevelSource("ERROR", "http_status");
        }
        if (code >= 400) {
            return new LevelSource("WARN", "http_status");
        }
        if (code >= 200 && code < 400
                && (!str(doc.get("request")).isEmpty() || !str(doc.get("path")).isEmpty())) {
            return new LevelSource("INFO", "http_status");
        }

        String ev = str(doc.get("event")).trim();
        if (!ev.isEmpty()) {
            if (ev.endsWith(".failed") || ev.endsWith(".error") || ev.endsWith(".fatal")) {
                return new LevelSource("ERROR", "event");
            }
            if (ev.endsWith(".warn")) {
                return new LevelSource("WARN", "event");
            }
            return new LevelSource("INFO", "event");
        }
        return new LevelSource(FALLBACK_LEVEL, "fallback");
    }

    public static String normalizeLevel(Map<String, Object> doc) {
        return levelWithSource(doc).level();
    }

    public static Integer severityNumber(Map<String, Object> doc) {
        for (String key : List.of("severity", "syslog_severity")) {
            Object v = doc.get(key);
            if (v == null || "".equals(v)) {
                continue;
            }
            Integer n = toInt(v);
            if (n != null && n >= 0 && n <= 7) {
                return n;
            }
        }
        String name = str(doc.get("severity_name")).trim().toLowerCase(Locale.ROOT);
        return switch (name) {
            case "emerg" -> 0;
            case "alert" -> 1;
            case "crit" -> 2;
            case "err" -> 3;
            case "warning" -> 4;
            case "notice" -> 5;
            case "info" -> 6;
            case "debug" -> 7;
            default -> null;
        };
    }

    // ------------------------------------------------------------------
    // 多行日志续行合并
    // ------------------------------------------------------------------
    private static String recText(Map<String, Object> rec) {
        for (String k : TEXT_KEYS) {
            Object v = rec.get(k);
            if (v instanceof String s && !s.isBlank()) {
                return s;
            }
        }
        return "";
    }

    private static String textKey(Map<String, Object> rec) {
        for (String k : TEXT_KEYS) {
            Object v = rec.get(k);
            if (v instanceof String s && !s.isBlank()) {
                return k;
            }
        }
        return "message";
    }

    private static String streamKey(Map<String, Object> rec) {
        for (String k : STREAM_KEYS) {
            Object v = rec.get(k);
            if (v != null && !"".equals(v)) {
                return k + "=" + v;
            }
        }
        String owner = firstNonEmpty(rec.get("service"), rec.get("app"), rec.get("source"));
        return "owner=" + owner;
    }

    private static Double recTs(Map<String, Object> rec) {
        for (String k : TS_KEYS) {
            Object v = rec.get(k);
            if (v == null || "".equals(v)) {
                continue;
            }
            if (v instanceof Number n) {
                return n.doubleValue();
            }
            String iso = Times.toIsoUtc(v);
            if (iso != null) {
                try {
                    return (double) Instant.parse(iso).toEpochMilli() / 1000.0;
                } catch (DateTimeParseException ignored) {
                    // 交给下一个键
                }
            }
        }
        return null;
    }

    public static boolean isContinuation(Map<String, Object> rec) {
        String text = recText(rec);
        if (text.trim().isEmpty()) {
            return false;
        }
        // 先看文本形态：采集端会给栈帧补兜底 level（INFO），不能因为“有 level”就当成独立事件，
        // 否则 Java 堆栈会被拆成一堆 INFO 业务日志，真正异常的 ERROR 反而看不见。
        if (Character.isWhitespace(text.charAt(0)) || CONT.matcher(text).find()) {
            return true;
        }
        return false;
    }

    /** 把同一批内的续行合并进上一条记录（同来源 + 时间相邻）。 */
    public static List<Map<String, Object>> mergeContinuations(List<Map<String, Object>> records) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (records == null) {
            return out;
        }
        for (Map<String, Object> rec : records) {
            if (rec == null) {
                continue;
            }
            Map<String, Object> prev = out.isEmpty() ? null : out.get(out.size() - 1);
            if (prev != null && isContinuation(rec) && streamKey(prev).equals(streamKey(rec))) {
                Double tsPrev = recTs(prev);
                Double tsCur = recTs(rec);
                boolean near = true;
                if (tsPrev != null && tsCur != null) {
                    near = Math.abs(tsCur - tsPrev) <= CONTINUATION_WINDOW_SEC;
                }
                if (near) {
                    String key = textKey(prev);
                    String merged = str(prev.get(key)).stripTrailing() + "\n" + recText(rec).stripTrailing();
                    prev.put(key, merged.length() > CONTINUATION_MAX_CHARS
                            ? merged.substring(0, CONTINUATION_MAX_CHARS) : merged);
                    for (String k : List.of("service", "app", "source", "host", "container")) {
                        if (isBlank(prev.get(k)) && !isBlank(rec.get(k))) {
                            prev.put(k, rec.get(k));
                        }
                    }
                    prev.put("continuation_merged", toInt(prev.get("continuation_merged"), 0) + 1);
                    // 带堆栈说明上一条是异常事件：采集端兜底成 INFO 的，这里按 ERROR 归位
                    String lvl = str(prev.get("level"));
                    boolean weak = lvl.isEmpty() || "INFO".equalsIgnoreCase(lvl) || "DEBUG".equalsIgnoreCase(lvl);
                    String frame = recText(rec);
                    if (weak && (CONT.matcher(frame).find() || frame.contains("Caused by:"))) {
                        prev.put("level", "ERROR");
                    }
                    continue;
                }
            }
            out.add(new LinkedHashMap<>(rec));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 脱敏 / 整合
    // ------------------------------------------------------------------
    public static String sanitizeText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = text;
        out = SECRET_PATTERNS.get(0).matcher(out).replaceAll("$1=***");
        out = SECRET_PATTERNS.get(1).matcher(out).replaceAll("$1***");
        out = SECRET_PATTERNS.get(2).matcher(out).replaceAll("$1: $2 ***");
        out = SECRET_PATTERNS.get(3).matcher(out).replaceAll("$1=***");
        out = SECRET_PATTERNS.get(4).matcher(out).replaceAll("$1:***@");
        return out;
    }

    /** 把类型特有字段收进 attrs，并从主文档中移除（避免污染通用 schema）。 */
    public static Map<String, String> extractAttrs(Map<String, Object> doc) {
        Map<String, String> attrs = new LinkedHashMap<>();
        for (String k : ATTR_KEYS) {
            if (doc.containsKey(k) && doc.get(k) != null && !"".equals(doc.get(k))) {
                String val = str(doc.get(k)).trim();
                if ("dbuser".equals(k) && val.replace("@", "").replace(" ", "").isEmpty()) {
                    continue;
                }
                if (!val.isEmpty()) {
                    attrs.put(k, val);
                }
            }
        }
        for (String k : List.of("severity_name", "level_char", "syslog_tag", "syslog_host")) {
            doc.remove(k);
        }
        for (String k : ATTR_KEYS) {
            doc.remove(k);
        }
        return attrs;
    }

    public static String buildMessage(Map<String, Object> doc) {
        String msg = str(doc.get("message")).trim();
        if (!msg.isEmpty()) {
            return msg;
        }
        Object request = doc.get("request");
        if (request != null && !"".equals(request)) {
            return str(request);
        }
        for (String key : List.of("raw", "log")) {
            String val = str(doc.get(key)).trim();
            if (!val.isEmpty()) {
                return val;
            }
        }
        return "";
    }

    private static String describeCaller(Map<String, String> attrs) {
        String ua = str(attrs.get("user_agent"));
        if (ua.isEmpty()) {
            return "";
        }
        String low = ua.toLowerCase(Locale.ROOT);
        String tag;
        if (low.contains("python-httpx") || low.contains("python-requests") || low.contains("go-http-client")) {
            tag = "内部调用";
        } else if (low.contains("curl")) {
            tag = "curl";
        } else if (low.contains("mozilla")) {
            tag = "浏览器";
            for (String[] pair : new String[][] {{"edg", "Edge"}, {"chrome", "Chrome"},
                    {"safari", "Safari"}, {"firefox", "Firefox"}}) {
                if (low.contains(pair[0])) {
                    tag = pair[1];
                    break;
                }
            }
        } else {
            String first = ua.split(" ")[0];
            tag = first.length() > 24 ? first.substring(0, 24) : first;
        }
        String ref = str(attrs.get("referer"));
        if (!ref.isEmpty()) {
            try {
                String afterScheme = ref.split("//", 2)[1];
                String path = afterScheme.split("/", 2)[1].split("\\?", 2)[0];
                if (!path.isEmpty()) {
                    tag += " · 来源页 /" + path;
                }
            } catch (RuntimeException ignored) {
                // 不是标准 URL，忽略
            }
        }
        return tag;
    }

    public static String classifySignal(Map<String, Object> doc, Map<String, String> attrs, String level) {
        if (List.of("ERROR", "FATAL", "WARN").contains(level)) {
            return "important";
        }
        String event = str(doc.get("event"));
        if (!event.isEmpty() && !"http.request".equals(event)) {
            return "important";
        }
        Integer status = toInt(doc.get("status"));
        if (status != null && status >= 400) {
            return "important";
        }
        double dur = 0.0;
        String durText = attrs.get("duration_ms");
        if (durText == null) {
            durText = str(doc.get("duration_ms"));
        }
        try {
            if (!durText.isEmpty()) {
                dur = Double.parseDouble(durText);
            }
        } catch (NumberFormatException ignored) {
            dur = 0.0;
        }
        if (dur >= 300) {
            return "important";
        }
        if (!str(doc.get("path")).isEmpty() || attrs.get("request") != null) {
            return "noise";
        }
        return "normal";
    }

    public static String buildSummary(Map<String, Object> doc, Map<String, String> attrs) {
        String method = str(doc.get("method")).toUpperCase(Locale.ROOT);
        String path = str(doc.get("path"));
        if (path.isEmpty()) {
            String req = str(attrs.get("request"));
            String[] parts = req.trim().split("\\s+");
            if (parts.length >= 2) {
                method = parts[0].toUpperCase(Locale.ROOT);
                path = parts[1];
            }
        }
        Object status = doc.get("status");
        if (!path.isEmpty()) {
            String line = (method + " " + path.split("\\?", 2)[0]).trim();
            if (status != null && !"".equals(status)) {
                line += " → " + status;
            }
            Object dur = doc.get("duration_ms") != null ? doc.get("duration_ms") : attrs.get("duration_ms");
            if (dur != null && !"".equals(dur)) {
                line += " · " + dur + "ms";
            }
            String caller = describeCaller(attrs);
            if (!caller.isEmpty()) {
                line += " · " + caller;
            }
            return truncate(line, 300);
        }

        String ev = str(doc.get("event")).trim();
        String msg = str(doc.get("message")).trim();
        if (!msg.isEmpty() && !msg.equals(ev)) {
            return truncate(msg, 200);
        }
        if (!ev.isEmpty()) {
            StringBuilder bits = new StringBuilder();
            for (String k : List.of("target", "queue", "topic", "index", "rule_id", "count")) {
                Object v = doc.get(k);
                if (v != null && !"".equals(v)) {
                    bits.append(' ').append(k).append('=').append(v);
                }
            }
            String out = ev + bits;
            String reason = str(doc.get("reason"));
            if (!reason.isEmpty()) {
                out += " · " + reason;
            }
            return truncate(out, 300);
        }
        return truncate(str(doc.get("message")), 300);
    }

    /** 分类/级别/字段归一（不处理时间与租户，那是网关的职责）。 */
    public static Map<String, Object> normalize(Map<String, Object> doc) {
        Map<String, Object> out = new LinkedHashMap<>(doc);

        String logClass = inferLogClass(out);
        String sourceType = inferSourceType(out, logClass);
        LevelSource level = levelWithSource(out);
        Integer sev = severityNumber(out);

        Map<String, String> attrs = extractAttrs(out);

        out.put("log_class", logClass);
        out.put("source_type", sourceType);
        if (str(out.get("source")).trim().isEmpty()) {
            out.put("source", str(out.get("app") != null ? out.get("app") : out.get("service")).trim());
        }
        out.put("level", level.level());
        if ("fallback".equals(level.source())) {
            out.put("level_fallback", true);
        }
        out.put("message", sanitizeText(buildMessage(out)));
        out.put("summary", buildSummary(out, attrs));
        out.put("signal", classifySignal(out, attrs, level.level()));
        if (attrs.get("duration_ms") != null) {
            try {
                out.put("duration_ms", Double.parseDouble(attrs.get("duration_ms")));
            } catch (NumberFormatException ignored) {
                // 非法耗时直接丢弃，保留 attrs 中的原值
            }
        }
        if (out.get("raw") != null) {
            out.put("raw", sanitizeText(str(out.get("raw"))));
        }
        if (sev != null) {
            out.put("severity", sev);
        }
        if (!attrs.isEmpty()) {
            out.put("attrs", attrs);
        }
        if (out.containsKey("pid")) {
            Integer pid = toInt(out.get("pid"));
            if (pid == null) {
                out.remove("pid");
            } else {
                out.put("pid", pid);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------
    public static String str(Object value) {
        if (value == null) {
            return "";
        }
        return String.valueOf(value);
    }

    /**
     * 整条记录没有任何可读内容（message / log / raw 全空）——典型来源是容器空行、
     * CRI 的半截行。这类记录入库只会制造空 message、空 source 的垃圾数据源，直接丢。
     */
    public static boolean isContentless(Map<String, Object> record) {
        if (record == null) {
            return true;
        }
        boolean bodyBlank = isBlank(record.get("message")) && isBlank(record.get("log"))
                && isBlank(record.get("raw"));
        if (!bodyBlank) {
            return false;
        }
        // 正文与来源都为空：容器重启的空行残片，既检索不到也归不了数据源，
        // 留着只会在数据源列表里造出一个 sourceKey="" 的伪条目。
        return isBlank(record.get("source")) && isBlank(record.get("service"));

    }

    public static boolean isBlank(Object value) {
        return value == null || String.valueOf(value).isBlank();
    }

    /**
     * 稳定的 event_id：租户 + 来源 + 主机 + 时间 + 内容做 SHA-1。
     *
     * <p>采集接入与内置 MQ 消费端共用同一口径，客户端重发/整批重试得到同一个 id，
     * 写 ES 时复用为 _id，重复文档天然覆盖。
     */
    public static String eventId(Map<String, Object> doc, String tenant) {
        String basis = str(tenant) + "|" + str(doc.get("source")) + "|" + str(doc.get("host"))
                + "|" + str(doc.get("@timestamp")) + "|" + str(doc.get("message"))
                + "|" + str(doc.get("raw"));
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(basis.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(44);
            sb.append("evt-");
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException ex) {
            return "evt-" + UUID.randomUUID();
        }
    }

    public static String firstNonEmpty(Object... values) {
        for (Object v : values) {
            if (v != null && !String.valueOf(v).isEmpty()) {
                return String.valueOf(v);
            }
        }
        return "";
    }

    public static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() > max ? text.substring(0, max) : text;
    }

    public static Integer toInt(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            String s = String.valueOf(value).trim();
            if (s.isEmpty()) {
                return null;
            }
            return (int) Double.parseDouble(s);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public static int toInt(Object value, int fallback) {
        Integer v = toInt(value);
        return v == null ? fallback : v;
    }

    /** 把 JSONB 列（JDBC 取出来可能是 PGobject）转成 Map。 */
    public static Map<String, Object> jsonbMap(Object value) {
        if (value == null) {
            return new LinkedHashMap<>();
        }
        if (value instanceof Map<?, ?>) {
            return com.nari.ruilog.ingest.util.Json.mapOf(value);
        }
        return com.nari.ruilog.ingest.util.Json.mapOf(String.valueOf(value));
    }

    public static List<Object> jsonbList(Object value) {
        if (value == null) {
            return new ArrayList<>();
        }
        if (value instanceof List<?>) {
            return new ArrayList<>(com.nari.ruilog.ingest.util.Json.listOf(value));
        }
        return new ArrayList<>(com.nari.ruilog.ingest.util.Json.listOf(String.valueOf(value)));
    }

    public static Set<String> uniqueStrings(List<Object> values) {
        Set<String> out = new LinkedHashSet<>();
        for (Object v : values) {
            if (v != null) {
                out.add(String.valueOf(v));
            }
        }
        return out;
    }

    static {
        // 触发一次格式校验：非法正则不该在第一条日志到达时才暴露
        CONT.matcher("");
    }

    /** 仅用于单测：判断一条原始行是否会并到上一行。 */
    public static boolean matchesContinuation(String text) {
        Matcher m = CONT.matcher(text);
        return m.find();
    }
}
