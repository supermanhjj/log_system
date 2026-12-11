package com.nari.ruilog.search.ppl;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PPL → Elasticsearch DSL 转译（Python ppl_es.py 的移植，ES 7/8 唯一检索路径）。
 *
 * <p>支持 source / where / fields / stats / sort / head；eval、span(独立命令)、case、dedup、
 * top、rename、parse、rex 明确报错，不静默降级。语义与 Elasticsearch PPL 结果形态对齐。
 */
public final class PplEs {

    private PplEs() {
    }

    /** 语句超出转译支持范围：上层转 400 并提示改用关键词检索。 */
    public static class PplUnsupported extends RuntimeException {
        public PplUnsupported(String message) {
            super(message);
        }
    }

    /** 语句语法错误。 */
    public static class PplSyntaxError extends RuntimeException {
        public PplSyntaxError(String message) {
            super(message);
        }
    }

    /** 全文字段：等值/模糊匹配走 match_phrase，避免 text 字段 term 恒不命中。 */
    private static final Set<String> TEXT_FIELDS = Set.of("message", "content", "raw", "stack", "reason");

    private static final int MAX_HEAD = 10000;
    private static final int DEFAULT_HEAD = 1000;

    private static final DateTimeFormatter UTC_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    // ------------------------------------------------------------------
    // 1. 语句切分
    // ------------------------------------------------------------------
    /** 按顶层 `|` 切命令，忽略字符串与括号内的竖线。 */
    public static List<String> splitCommands(String stmt) {
        List<String> out = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        Character quote = null;
        int depth = 0;
        for (int i = 0; i < stmt.length(); i++) {
            char ch = stmt.charAt(i);
            if (quote != null) {
                buf.append(ch);
                if (ch == quote && !(i > 0 && stmt.charAt(i - 1) == '\\')) {
                    quote = null;
                }
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
                buf.append(ch);
            } else if (ch == '(') {
                depth++;
                buf.append(ch);
            } else if (ch == ')') {
                depth--;
                buf.append(ch);
            } else if (ch == '|' && depth == 0) {
                out.add(buf.toString().trim());
                buf.setLength(0);
            } else {
                buf.append(ch);
            }
        }
        out.add(buf.toString().trim());
        List<String> cleaned = new ArrayList<>();
        for (String c : out) {
            if (!c.isEmpty()) {
                cleaned.add(c);
            }
        }
        return cleaned;
    }

    // ------------------------------------------------------------------
    // 2. where 表达式解析
    // ------------------------------------------------------------------
    private record Tok(String kind, String text) {
    }

    private static final Pattern TOKEN_RE = Pattern.compile(
            "'((?:[^'\\\\]|\\\\.)*)'"
                    + "|\"((?:[^\"\\\\]|\\\\.)*)\""
                    + "|([@A-Za-z0-9_.\\u4e00-\\u9fa5]+)"
                    + "|(>=|<=|!=|<>)"
                    + "|([()<>!=,])");

    private static final Set<String> KEYWORDS =
            Set.of("and", "or", "not", "in", "like", "is", "null", "true", "false");

    static List<Tok> tokenize(String expr) {
        List<Tok> toks = new ArrayList<>();
        int pos = 0;
        int len = expr.length();
        while (pos < len) {
            char ch = expr.charAt(pos);
            if (Character.isWhitespace(ch)) {
                pos++;
                continue;
            }
            Matcher m = TOKEN_RE.matcher(expr);
            m.region(pos, len);
            if (!m.lookingAt()) {
                throw new PplSyntaxError("无法识别的字符 '" + ch + "'（位置 " + pos + "）");
            }
            pos = m.end();
            if (m.group(1) != null || m.group(2) != null) {
                toks.add(new Tok("str", m.group(1) != null ? m.group(1) : m.group(2)));
            } else if (m.group(5) != null) {
                toks.add(",".equals(m.group(5)) ? new Tok("comma", ",") : new Tok("op", m.group(5)));
            } else if (m.group(3) != null) {
                String word = m.group(3);
                if (KEYWORDS.contains(word.toLowerCase())) {
                    toks.add(new Tok("kw", word.toLowerCase()));
                } else {
                    toks.add(new Tok("id", word));
                }
            } else if (m.group(4) != null) {
                toks.add(new Tok("op", m.group(4)));
            } else {
                throw new PplSyntaxError("无法解析的片段：" + expr.substring(pos, Math.min(len, pos + 10)));
            }
        }
        return toks;
    }

    private static final class WhereParser {
        private final List<Tok> toks;
        private int i;

        WhereParser(List<Tok> toks) {
            this.toks = toks;
        }

        Tok peek() {
            return i < toks.size() ? toks.get(i) : null;
        }

        Tok take() {
            if (i >= toks.size()) {
                throw new PplSyntaxError("where 表达式意外结束");
            }
            return toks.get(i++);
        }

        Map<String, Object> parse() {
            Map<String, Object> node = parseOr();
            if (peek() != null) {
                throw new PplSyntaxError("多余的内容：" + peek().text());
            }
            return node;
        }

        Map<String, Object> parseOr() {
            Map<String, Object> node = parseAnd();
            while (isKw(peek(), "or")) {
                take();
                node = Map.of("bool", Map.of("should", List.of(node, parseAnd()),
                        "minimum_should_match", 1));
            }
            return node;
        }

        Map<String, Object> parseAnd() {
            Map<String, Object> node = parseNot();
            while (isKw(peek(), "and")) {
                take();
                node = Map.of("bool", Map.of("filter", List.of(node, parseNot())));
            }
            return node;
        }

        Map<String, Object> parseNot() {
            if (isKw(peek(), "not")) {
                take();
                return Map.of("bool", Map.of("must_not", List.of(parseNot())));
            }
            return parsePrimary();
        }

        Map<String, Object> parsePrimary() {
            Tok nxt = peek();
            if (isOp(nxt, "(")) {
                take();
                Map<String, Object> node = parseOr();
                if (!isOp(peek(), ")")) {
                    throw new PplSyntaxError("缺少右括号");
                }
                take();
                return node;
            }
            // 函数式 like(field, '%kw%')：告警「查看关联日志」用这种写法，必须与中缀等价
            boolean likeId = nxt != null && "id".equals(nxt.kind()) && "like".equalsIgnoreCase(nxt.text());
            if ((likeId || isKw(nxt, "like")) && i + 1 < toks.size() && isOp(toks.get(i + 1), "(")) {
                take();
                take();
                Tok fieldTok = take();
                if (!"id".equals(fieldTok.kind())) {
                    throw new PplSyntaxError("like() 的第一个参数必须是字段名");
                }
                if (isComma(peek())) {
                    take();
                }
                Tok pat = take();
                if (!"str".equals(pat.kind())) {
                    throw new PplSyntaxError("like() 的第二个参数必须是字符串");
                }
                if (!isOp(peek(), ")")) {
                    throw new PplSyntaxError("like() 缺少右括号");
                }
                take();
                return likeQuery(fieldTok.text(), pat.text());
            }
            return parseCmp();
        }

        Map<String, Object> parseCmp() {
            Tok fieldTok = take();
            if (!"id".equals(fieldTok.kind())) {
                throw new PplSyntaxError("期望字段名，实际是 '" + fieldTok.text() + "'");
            }
            String field = fieldTok.text();
            Tok nxt = peek();

            if (isKw(nxt, "is")) {
                take();
                boolean negate = false;
                if (isKw(peek(), "not")) {
                    take();
                    negate = true;
                }
                if (!isKw(peek(), "null")) {
                    throw new PplSyntaxError("is 之后只支持 null / not null");
                }
                take();
                Map<String, Object> exists = Map.of("exists", Map.of("field", field));
                return negate ? Map.of("bool", Map.of("must_not", List.of(exists))) : exists;
            }

            if (isKw(nxt, "like")) {
                take();
                Tok val = take();
                if (!"str".equals(val.kind())) {
                    throw new PplSyntaxError("like 之后必须是字符串");
                }
                return likeQuery(field, val.text());
            }

            if (isKw(nxt, "not")) {
                take();
                if (!isKw(peek(), "in")) {
                    throw new PplSyntaxError("not 之后只支持 in");
                }
                take();
                List<Object> values = valueList();
                return Map.of("bool", Map.of("must_not",
                        List.of(Map.of("terms", Map.of(field, values)))));
            }

            if (isKw(nxt, "in")) {
                take();
                return Map.of("terms", Map.of(field, valueList()));
            }

            Tok opTok = take();
            if (!"op".equals(opTok.kind())
                    || !Set.of("=", "!=", "<>", ">", ">=", "<", "<=").contains(opTok.text())) {
                throw new PplSyntaxError("不支持的比较符 '" + opTok.text() + "'");
            }
            Tok valTok = take();
            if (!"str".equals(valTok.kind()) && !"id".equals(valTok.kind())) {
                throw new PplSyntaxError("比较右侧不支持 '" + valTok.text() + "'");
            }
            if ("id".equals(valTok.kind()) && isOp(peek(), "(")) {
                // 时间字面量：timestamp('2026-11-26T17:33:06+08:00') / date('...')
                if (!Set.of("timestamp", "date", "datetime").contains(valTok.text().toLowerCase())) {
                    throw new PplSyntaxError("不支持的函数 '" + valTok.text() + "'");
                }
                take();
                Tok arg = take();
                if (!"str".equals(arg.kind())) {
                    throw new PplSyntaxError(valTok.text() + "() 的参数必须是字符串");
                }
                if (isComma(peek())) {
                    take();
                    Tok tz = take();
                    if (!"str".equals(tz.kind())) {
                        throw new PplSyntaxError(valTok.text() + "() 的时区参数必须是字符串");
                    }
                }
                if (!isOp(peek(), ")")) {
                    throw new PplSyntaxError(valTok.text() + "() 缺少右括号");
                }
                take();
                return compare(field, opTok.text(), arg.text());
            }
            return compare(field, opTok.text(), coerce(valTok.text()));
        }

        List<Object> valueList() {
            if (!isOp(peek(), "(")) {
                Tok single = take();
                return new ArrayList<>(List.of(coerce(single.text())));
            }
            take();
            List<Object> values = new ArrayList<>();
            while (true) {
                Tok tok = take();
                if (isOp(tok, ")")) {
                    break;
                }
                if (isComma(tok)) {
                    continue;
                }
                values.add(coerce(tok.text()));
                if (isOp(peek(), ")")) {
                    take();
                    break;
                }
                if (peek() != null && !isComma(peek())) {
                    throw new PplSyntaxError("in 列表必须以逗号分隔");
                }
            }
            return values;
        }

        private static boolean isKw(Tok t, String kw) {
            return t != null && "kw".equals(t.kind()) && kw.equals(t.text());
        }

        private static boolean isOp(Tok t, String op) {
            return t != null && "op".equals(t.kind()) && op.equals(t.text());
        }

        private static boolean isComma(Tok t) {
            return t != null && ("comma".equals(t.kind()) || ("op".equals(t.kind()) && ",".equals(t.text())));
        }
    }

    static Object coerce(String raw) {
        String low = raw.toLowerCase();
        switch (low) {
            case "true":
                return true;
            case "false":
                return false;
            case "null":
                return null;
            default:
                break;
        }
        if (raw.matches("-?\\d+")) {
            try {
                return Integer.parseInt(raw);
            } catch (NumberFormatException ex) {
                return Long.parseLong(raw);
            }
        }
        if (raw.matches("-?\\d+\\.\\d+")) {
            return Double.parseDouble(raw);
        }
        return raw;
    }

    /** LIKE 语义近似：`%kw%` 视为包含；text 用 match_phrase，keyword 用 wildcard。 */
    static Map<String, Object> likeQuery(String field, String pattern) {
        if (TEXT_FIELDS.contains(field)) {
            return Map.of("match_phrase", Map.of(field, pattern.replaceAll("^%+|%+$", "")));
        }
        String wildcard = pattern.replace("%", "*").replace("_", "?");
        return Map.of("wildcard", Map.of(field,
                Map.of("value", wildcard, "case_insensitive", true)));
    }

    static Map<String, Object> compare(String field, String op, Object value) {
        if (value == null) {
            Map<String, Object> exists = Map.of("exists", Map.of("field", field));
            return "=".equals(op) ? exists : Map.of("bool", Map.of("must_not", List.of(exists)));
        }
        if (Set.of("=", "!=", "<>").contains(op)) {
            Map<String, Object> q;
            if (TEXT_FIELDS.contains(field) && value instanceof String) {
                q = Map.of("match_phrase", Map.of(field, value));
            } else {
                q = Map.of("term", Map.of(field, value));
            }
            return Set.of("!=", "<>").contains(op)
                    ? Map.of("bool", Map.of("must_not", List.of(q))) : q;
        }
        String rangeOp = Map.of(">", "gt", ">=", "gte", "<", "lt", "<=", "lte").get(op);
        return Map.of("range", Map.of(field, Map.of(rangeOp, dateAware(field, value))));
    }

    /** @timestamp 统一成 UTC ISO：带 +08:00 的窗口必须先换算，否则整窗偏 8 小时。 */
    static Object dateAware(String field, Object value) {
        if (!"@timestamp".equals(field) || !(value instanceof String s)) {
            return value;
        }
        try {
            OffsetDateTime dt = OffsetDateTime.parse(s.replace("Z", "+00:00"));
            return UTC_MILLIS.format(dt.toInstant());
        } catch (DateTimeParseException ex) {
            try {
                Instant instant = Instant.parse(s);
                return UTC_MILLIS.format(instant);
            } catch (DateTimeParseException ex2) {
                return value;
            }
        }
    }

    public static Map<String, Object> parseWhere(String expr) {
        return new WhereParser(tokenize(expr)).parse();
    }

    // ------------------------------------------------------------------
    // 3. 命令解析与 DSL 组装
    // ------------------------------------------------------------------
    private static final Pattern STATS_METRIC = Pattern.compile(
            "(count|avg|sum|min|max|dc)\\s*\\(\\s*([^)]*?)\\s*\\)(?:\\s*(?:as)\\s*([@\\w\\u4e00-\\u9fa5]+))?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SORT_RE = Pattern.compile(
            "([@\\w.\\u4e00-\\u9fa5]+)(?:\\s+(asc|desc|a|d))?", Pattern.CASE_INSENSITIVE);

    private static final Pattern SPAN_RE = Pattern.compile(
            "span\\s*\\(\\s*([@\\w.]+)\\s*,\\s*([0-9]+\\s*[smhdw])\\s*\\)", Pattern.CASE_INSENSITIVE);

    private static final Pattern SOURCE_RE = Pattern.compile("source\\s*=\\s*([@\\w.\\-*]+)",
            Pattern.CASE_INSENSITIVE);

    public static Map<String, Object> buildEsQuery(String stmt) {
        return buildEsQuery(stmt, DEFAULT_HEAD);
    }

    public static Map<String, Object> buildEsQuery(String stmt, int defaultSize) {
        List<String> cmds = splitCommands(stmt);
        if (cmds.isEmpty()) {
            throw new PplSyntaxError("PPL 语句为空");
        }

        List<Object> filters = new ArrayList<>();
        List<String> sourceFields = null;
        List<Object> sortSpec = new ArrayList<>();
        Integer size = null;
        Map<String, Object> statsSpec = null;
        List<String> metaFields = new ArrayList<>();

        String first = cmds.get(0);
        Matcher mSource = SOURCE_RE.matcher(first);
        List<String> rest = new ArrayList<>(cmds.subList(1, cmds.size()));
        if (mSource.lookingAt()) {
            String tail = first.substring(mSource.end()).trim();
            while (tail.startsWith("|")) {
                tail = tail.substring(1).trim();
            }
            if (!tail.isEmpty()) {
                rest.add(0, tail);
            }
        } else if (first.matches("(?is)^source\\b.*")) {
            throw new PplSyntaxError("source 命令必须写成 source=<索引或模式>");
        }

        for (String cmd : rest) {
            int sp = cmd.indexOf(' ');
            String verb = (sp < 0 ? cmd : cmd.substring(0, sp)).trim().toLowerCase();
            String body = sp < 0 ? "" : cmd.substring(sp + 1).trim();

            if (Set.of("eval", "span", "case", "dedup", "top", "rename", "parse", "rex", "lookup")
                    .contains(verb)) {
                throw new PplUnsupported("ES 引擎暂不支持 `" + verb
                        + "` 命令，请改用 where / stats / fields / sort / head");
            }
            switch (verb) {
                case "where" -> {
                    if (body.isEmpty()) {
                        throw new PplSyntaxError("where 缺少条件");
                    }
                    filters.add(parseWhere(body));
                }
                case "search" -> filters.add(Map.of("match_phrase", Map.of("message", body)));
                case "fields" -> {
                    List<String> fields = new ArrayList<>();
                    for (String f : body.split(",")) {
                        if (!f.trim().isEmpty()) {
                            fields.add(f.trim());
                        }
                    }
                    sourceFields = fields;
                    metaFields = fields;
                }
                case "stats" -> {
                    if (statsSpec != null) {
                        throw new PplUnsupported("暂不支持多条 stats 串联");
                    }
                    statsSpec = parseStats(body);
                }
                case "sort" -> {
                    for (String part : body.split(",")) {
                        Matcher mm = SORT_RE.matcher(part.trim());
                        if (!mm.lookingAt()) {
                            throw new PplSyntaxError("无法解析 sort 子句：'" + part + "'");
                        }
                        String order = mm.group(2) == null ? "asc" : mm.group(2).toLowerCase();
                        order = order.startsWith("d") ? "desc" : "asc";
                        sortSpec.add(Map.of(mm.group(1), Map.of("order", order)));
                    }
                }
                case "head" -> {
                    Matcher mm = Pattern.compile("(\\d+)").matcher(body);
                    if (!mm.lookingAt()) {
                        throw new PplSyntaxError("head 后必须是数字");
                    }
                    size = Math.min(Integer.parseInt(mm.group(1)), MAX_HEAD);
                }
                case "" -> {
                    // 空命令（源后多余竖线）忽略
                }
                default -> throw new PplUnsupported("ES 引擎不支持命令 `" + verb + "`");
            }
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", filters.isEmpty() ? Map.of("match_all", Map.of())
                : Map.of("bool", Map.of("filter", filters)));
        body.put("track_total_hits", true);

        if (statsSpec != null) {
            body.put("size", 0);
            body.put("aggs", statsSpec.get("aggs"));
            body.put("meta", Map.of("stats", statsSpec));
            return body;
        }
        body.put("size", size != null ? size : defaultSize);
        if (!sortSpec.isEmpty()) {
            body.put("sort", sortSpec);
        }
        if (sourceFields != null) {
            body.put("_source", sourceFields);
        }
        if (!metaFields.isEmpty()) {
            body.put("meta", Map.of("fields", metaFields));
        }
        return body;
    }

    /** `stats count() as total, avg(duration) by level, host` → 聚合规格。 */
    @SuppressWarnings("unchecked")
    static Map<String, Object> parseStats(String body) {
        String[] parts = body.split("(?i)\\bby\\b", 2);
        String metricPart = parts[0].trim();
        String dimPart = parts.length > 1 ? parts[1].trim() : "";

        List<Map<String, Object>> metrics = new ArrayList<>();
        for (String seg : splitTop(metricPart, ',')) {
            String s = seg.trim();
            if (s.isEmpty()) {
                continue;
            }
            Matcher mm = STATS_METRIC.matcher(s);
            if (!mm.matches()) {
                throw new PplUnsupported("暂不支持 stats 函数：" + s);
            }
            String fn = mm.group(1).toLowerCase();
            String arg = mm.group(2).trim();
            String alias = mm.group(3);
            if (alias == null || alias.isEmpty()) {
                alias = !arg.isEmpty() && !"*".equals(arg) ? fn + "_" + arg : fn;
            }
            Map<String, Object> metric = new LinkedHashMap<>();
            metric.put("fn", fn);
            metric.put("arg", arg);
            metric.put("alias", alias);
            metrics.add(metric);
        }

        List<String> dims = new ArrayList<>();
        for (String d : splitTop(dimPart, ',')) {
            if (!d.trim().isEmpty()) {
                dims.add(d.trim());
            }
        }
        if (metrics.isEmpty()) {
            throw new PplSyntaxError("stats 至少需要一个聚合函数");
        }

        // 时间粒度：span(@timestamp, 5m) → date_histogram；只支持 span 单独作为维度
        Map<String, Object> span = null;
        for (String d : dims) {
            Matcher mSpan = SPAN_RE.matcher(d);
            if (mSpan.matches()) {
                if (dims.size() != 1) {
                    throw new PplUnsupported("span 时间粒度目前只支持单独分组，例如 "
                            + "`stats count() by span(@timestamp, 5m)`；如需同时按字段分组，请拆成两条查询");
                }
                span = new LinkedHashMap<>();
                span.put("field", mSpan.group(1));
                span.put("interval", mSpan.group(2).replace(" ", ""));
            }
        }

        Map<String, Object> aggs;
        if (span != null) {
            aggs = Map.of("timebuckets", Map.of(
                    "date_histogram", Map.of("field", span.get("field"),
                            "fixed_interval", span.get("interval"), "min_doc_count", 0),
                    "aggs", metricAggs(metrics)));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("aggs", aggs);
            out.put("metrics", metrics);
            out.put("dims", List.of());
            out.put("span", span);
            return out;
        }
        if (!dims.isEmpty()) {
            List<Object> sources = new ArrayList<>();
            for (String d : dims) {
                sources.add(Map.of(d.replace("@", "at"),
                        Map.of("terms", Map.of("field", d, "missing_bucket", true))));
            }
            aggs = Map.of("groupby", Map.of(
                    "composite", Map.of("size", 1000, "sources", sources),
                    "aggs", metricAggs(metrics)));
        } else {
            aggs = Map.of("all", Map.of("global", Map.of(), "aggs", metricAggs(metrics)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("aggs", aggs);
        out.put("metrics", metrics);
        out.put("dims", dims);
        return out;
    }

    private static Map<String, Object> metricAggs(List<Map<String, Object>> metrics) {
        Map<String, Object> aggs = new LinkedHashMap<>();
        for (Map<String, Object> m : metrics) {
            String fn = (String) m.get("fn");
            String arg = (String) m.get("arg");
            String alias = (String) m.get("alias");
            switch (fn) {
                case "count" -> {
                    if (!arg.isEmpty() && !"*".equals(arg)) {
                        aggs.put(alias, Map.of("value_count", Map.of("field", arg)));
                    }
                    // count() / count(*) 直接用桶的 doc_count，不额外建聚合
                }
                case "avg", "sum", "min", "max" -> {
                    if (arg.isEmpty()) {
                        throw new PplSyntaxError(fn + " 需要字段参数");
                    }
                    aggs.put(alias, Map.of(fn, Map.of("field", arg)));
                }
                default -> aggs.put(alias,
                        Map.of("cardinality", Map.of("field", arg, "precision_threshold", 10000)));
            }
        }
        return aggs;
    }

    /** 只在括号/引号外切分（stats 的指标与维度列表都可能含逗号）。 */
    static List<String> splitTop(String text, char sep) {
        List<String> out = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        Character quote = null;
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quote != null) {
                buf.append(ch);
                if (ch == quote) {
                    quote = null;
                }
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
                buf.append(ch);
            } else if (ch == '(') {
                depth++;
                buf.append(ch);
            } else if (ch == ')') {
                depth--;
                buf.append(ch);
            } else if (ch == sep && depth == 0) {
                out.add(buf.toString());
                buf.setLength(0);
            } else {
                buf.append(ch);
            }
        }
        out.add(buf.toString());
        return out;
    }

    // ------------------------------------------------------------------
    // 4. 结果还原
    // ------------------------------------------------------------------
    private static final Map<String, String> FIELD_TYPE_MAP = Map.of(
            "@timestamp", "timestamp",
            "level", "string");

    /** ES _search 响应 → {schema, datarows, total}（与 Elasticsearch PPL 形态一致）。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> toPplShape(Map<String, Object> resp, Map<String, Object> esBody) {
        Map<String, Object> meta = asMap(esBody.get("meta"));
        if (meta.get("stats") != null) {
            return statsRows(resp, (Map<String, Object>) meta.get("stats"));
        }

        List<Object> hits = asList(asMap(resp.get("hits")).get("hits"));
        List<String> names = new ArrayList<>(asStringList(meta.get("fields")));
        List<Map<String, Object>> sources = new ArrayList<>();
        for (Object o : hits) {
            Map<String, Object> src = asMap(asMap(o).get("_source"));
            sources.add(src);
            for (String k : src.keySet()) {
                if (!names.contains(k)) {
                    names.add(k);
                }
            }
        }
        if (names.isEmpty()) {
            names.add("message");
        }
        List<List<Object>> rows = new ArrayList<>();
        for (Map<String, Object> src : sources) {
            List<Object> row = new ArrayList<>();
            for (String n : names) {
                row.add(normalizeValue(src.get(n)));
            }
            rows.add(row);
        }
        List<Map<String, Object>> schema = new ArrayList<>();
        for (String n : names) {
            Map<String, Object> col = new LinkedHashMap<>();
            col.put("name", n);
            col.put("type", FIELD_TYPE_MAP.getOrDefault(n, "string"));
            schema.add(col);
        }
        Map<String, Object> total = asMap(asMap(resp.get("hits")).get("total"));
        Object totalValue = total.get("value") != null ? total.get("value") : total;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema", schema);
        out.put("datarows", rows);
        out.put("total", totalValue == null ? 0 : totalValue);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> statsRows(Map<String, Object> resp, Map<String, Object> spec) {
        List<Map<String, Object>> metrics = (List<Map<String, Object>>) spec.get("metrics");
        List<String> dims = (List<String>) spec.get("dims");
        Map<String, Object> span = spec.get("span") == null ? null : asMap(spec.get("span"));

        if (span != null) {
            String spanField = String.valueOf(span.get("field"));
            List<Map<String, Object>> schema = new ArrayList<>();
            schema.add(schemaCol(spanField, "timestamp"));
            for (Map<String, Object> m : metrics) {
                schema.add(schemaCol(String.valueOf(m.get("alias")),
                        Set.of("count", "dc").contains(m.get("fn")) ? "long" : "double"));
            }
            List<List<Object>> rows = new ArrayList<>();
            List<Object> buckets = asList(asMap(asMap(resp.get("aggregations")).get("timebuckets")).get("buckets"));
            for (Object bo : buckets) {
                Map<String, Object> b = asMap(bo);
                List<Object> row = new ArrayList<>();
                row.add(b.get("key_as_string") != null ? b.get("key_as_string") : b.get("key"));
                for (Map<String, Object> m : metrics) {
                    if ("count".equals(m.get("fn")) && Set.of("", "*").contains(String.valueOf(m.get("arg")))) {
                        row.add(b.getOrDefault("doc_count", 0));
                    } else {
                        row.add(normalizeValue(asMap(b.get(String.valueOf(m.get("alias")))).get("value")));
                    }
                }
                rows.add(row);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("schema", schema);
            out.put("datarows", rows);
            out.put("total", rows.size());
            return out;
        }

        List<Map<String, Object>> schema = new ArrayList<>();
        for (String d : dims) {
            schema.add(schemaCol(d, FIELD_TYPE_MAP.getOrDefault(d, "string")));
        }
        for (Map<String, Object> m : metrics) {
            schema.add(schemaCol(String.valueOf(m.get("alias")),
                    Set.of("count", "dc").contains(m.get("fn")) ? "long" : "double"));
        }
        List<List<Object>> rows = new ArrayList<>();
        Map<String, Object> aggs = asMap(resp.get("aggregations"));
        if (!dims.isEmpty()) {
            for (Object bo : asList(asMap(aggs.get("groupby")).get("buckets"))) {
                Map<String, Object> b = asMap(bo);
                emitRow(rows, dims, metrics, b, asMap(b.get("key")));
            }
        } else {
            emitRow(rows, dims, metrics, asMap(aggs.get("all")), Map.of());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema", schema);
        out.put("datarows", rows);
        out.put("total", rows.size());
        return out;
    }

    private static Map<String, Object> schemaCol(String name, String type) {
        Map<String, Object> col = new LinkedHashMap<>();
        col.put("name", name);
        col.put("type", type);
        return col;
    }

    private static void emitRow(List<List<Object>> rows, List<String> dims,
                                List<Map<String, Object>> metrics,
                                Map<String, Object> bucket, Map<String, Object> key) {
        List<Object> row = new ArrayList<>();
        for (String d : dims) {
            row.add(normalizeValue(key.get(d.replace("@", "at"))));
        }
        for (Map<String, Object> m : metrics) {
            if ("count".equals(m.get("fn")) && Set.of("", "*").contains(String.valueOf(m.get("arg")))) {
                row.add(bucket.getOrDefault("doc_count", 0));
            } else {
                row.add(normalizeValue(asMap(bucket.get(String.valueOf(m.get("alias")))).get("value")));
            }
        }
        rows.add(row);
    }

    private static Object normalizeValue(Object v) {
        if (v instanceof List<?> list) {
            List<String> parts = new ArrayList<>();
            for (Object o : list) {
                parts.add(String.valueOf(o));
            }
            return String.join(",", parts);
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object v) {
        return v instanceof List<?> l ? (List<Object>) l : new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    private static List<String> asStringList(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> l) {
            for (Object o : l) {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }
}
