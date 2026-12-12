package com.nari.ruilog.ai.nl2ppl;

import com.nari.ruilog.common.config.Config;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.nari.ruilog.common.db.Jsonb;

/**
 * NL→PPL 运行时（Python nl2ppl.py 移植）。
 *
 * <p>四道确定性闸门，任何一步失败都按 stage 如实返回，绝不用模糊的"生成失败"糊过去：
 * 规则库 → prompt；已配置模型 → 语句；模型输出按不可信输入规范化（剥索引段、命令白名单、
 * 拒绝写操作、补 head）；时间词由后端换算，不让模型算数。
 *
 * <p>边界：只生成并校验语句，不执行检索、不访问日志原文。
 */
public final class Nl2Ppl {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

    static final int MAX_HEAD = 500;
    static final int DEFAULT_HEAD = 100;

    private static final Set<String> WRITE_WORDS = Set.of("drop", "delete", "update", "insert", "create",
            "alter", "grant", "truncate", "replace", "remove", "put", "post", "patch");

    /** 基础字段：动态 mapping 下允许时间字段与常见系统字段，其余以规则库 field_alias 为准。 */
    static final Set<String> BASE_FIELDS = Set.of("@timestamp", "_time", "level", "status", "source", "host",
            "message", "raw", "traceId",
            "log_class", "source_type", "app", "instance", "facility",
            "severity", "attrs");

    /**
     * 租户维度可用性取决于检索范围：单租户下租户是检索上下文（写进 PPL 只会用中文名匹配机器码，
     * 恒 0 条）；全部租户下租户是唯一能分租户统计的维度，必须以虚拟字段 tenant 开放。
     */
    public static final Set<String> TENANT_FIELDS = Set.of("tenant", "tenant_id", "tenant_code", "tenant_name");
    static final String VIRTUAL_TENANT = "tenant";
    private static final Set<String> CROSS_TENANT_SCOPES = Set.of("all", "*");

    private static final Pattern TENANT_TOKEN = Pattern.compile(
            "(?<![A-Za-z0-9_.@])(?:tenant_id|tenant_code|tenant_name|tenant)(?![A-Za-z0-9_.@])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TENANT_PHYSICAL = Pattern.compile(
            "(?<![A-Za-z0-9_.@])(?:tenant_id|tenant_code|tenant_name)(?![A-Za-z0-9_.@])",
            Pattern.CASE_INSENSITIVE);
    /** 字符串字面量切分器：按奇偶下标区分「代码段 / 字面量段」，避免改写命中日志正文。 */
    private static final Pattern LITERAL_SPLIT = Pattern.compile(
            "('(?:[^'\\\\]|\\\\.)*'|\"(?:[^\"\\\\]|\\\\.)*\")");

    private static final String TENANT_OP =
            "(?:=|!=|<>|>=|<=|>|<|\\bin\\b|\\bnot\\s+in\\b|\\blike\\b|\\bis\\s+not\\b|\\bis\\b)";
    private static final String TENANT_NAMES = "(?:tenant_id|tenant_code|tenant_name|tenant)";
    private static final String TENANT_VAL = "(?:'[^']*'|\"[^\"]*\"|\\([^)]*\\)|[A-Za-z0-9_.@\\-]+)";

    private static final Pattern TENANT_HEAD = Pattern.compile(
            "\\b" + TENANT_NAMES + "\\b\\s*" + TENANT_OP + "\\s*" + TENANT_VAL + "\\s*(?:and|or)\\s+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TENANT_TAIL = Pattern.compile(
            "\\s*(?:and|or)\\s+\\b" + TENANT_NAMES + "\\b\\s*" + TENANT_OP + "\\s*" + TENANT_VAL,
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TENANT_ANY = Pattern.compile(
            "\\b" + TENANT_NAMES + "\\b\\s*" + TENANT_OP + "\\s*" + TENANT_VAL, Pattern.CASE_INSENSITIVE);

    private static final Pattern BY_TENANT_ONLY = Pattern.compile("^\\s*" + TENANT_NAMES + "\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BY_TENANT_HEAD = Pattern.compile("^\\s*" + TENANT_NAMES + "\\s*,\\s*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BY_TENANT_TAIL = Pattern.compile("\\s*,\\s*" + TENANT_NAMES + "\\s*$",
            Pattern.CASE_INSENSITIVE);

    /** 从条件里抽字段时要排除的 PPL 关键字 / 函数名 / 运算符。 */
    private static final Set<String> NON_FIELD_TOKENS = Set.of(
            "and", "or", "not", "like", "in", "is", "null", "true", "false", "as", "by",
            "asc", "desc", "count", "sum", "avg", "min", "max", "distinct_count", "dc",
            "span", "eval", "where", "fields", "stats", "sort", "head", "source", "case",
            "when", "then", "else", "end", "if", "abs", "ceil", "floor", "round", "concat",
            "lower", "upper", "substr", "length", "now", "timestamp", "date_format");

    /** ES 引擎没有 PPL 插件，语句要经 search-service 转译层执行，能落地的只有这 6 个命令。 */
    private static final Set<String> ES_COMMANDS = Set.of("source", "where", "fields", "stats", "sort", "head");

    private static final Map<String, String> CATEGORY_TITLES = new LinkedHashMap<>();

    static {
        CATEGORY_TITLES.put("command", "可用命令（只能使用以下命令，管道 | 分隔）");
        CATEGORY_TITLES.put("field_alias", "可用字段 / 中文别名（只能使用右列字段名，不要杜撰）");
        CATEGORY_TITLES.put("term_mapping", "业务词映射（左列说法应翻译为右列条件）");
        CATEGORY_TITLES.put("time_rule", "时间规则（不要自己算时间，只需在 timeRule 回报命中的时间词）");
        CATEGORY_TITLES.put("example", "已验证的 NL→PPL 示例");
        CATEGORY_TITLES.put("deny", "禁止项");
    }

    /**
     * 全部租户范围的租户维度说明：规则库里与租户相关的 deny/example/field_alias 都是单租户口径，
     * 跨租户时必须换成这一套，否则模型一边看到"租户可分组"、一边看到"禁止写租户"。
     */
    private static final String CROSS_TENANT_SECTION = """
            【租户维度（当前为全部租户范围，租户可分组可过滤）】
            - 字段：tenant（虚拟维度，即租户；执行时由平台翻译为物理字段，结果中显示租户中文名）
            - 示例：按租户和级别统计最近 1 小时 → stats count() by tenant, level | head 100
            - 示例：查询总部生产最近 10 分钟的错误日志 → where tenant = '总部生产' and level = 'ERROR' | head 100
            - 禁止：直接写 tenant_id / tenant_code / tenant_name，或写任何索引名
            """;

    private Nl2Ppl() {
    }

    // ==================================================================
    // 规则库 → prompt
    // ==================================================================
    static String snippet(String text, int limit) {
        String t = text == null ? "" : text.trim().replace("\n", " ");
        return t.length() > limit ? t.substring(0, limit) : t;
    }

    static Map<String, List<Map<String, String>>> groupRules(List<Map<String, Object>> rules) {
        Map<String, List<Map<String, String>>> grouped = new LinkedHashMap<>();
        for (Map<String, Object> r : rules) {
            String cat = str(r.get("category"));
            Map<String, String> item = new LinkedHashMap<>();
            item.put("ruleKey", str(r.get("rule_key")));
            item.put("ruleValue", str(r.get("rule_value")));
            grouped.computeIfAbsent(cat, k -> new ArrayList<>()).add(item);
        }
        return grouped;
    }

    private static boolean ruleTouchesTenant(Map<String, String> item) {
        String blob = (item.get("ruleKey") + " " + item.get("ruleValue")).toLowerCase();
        return blob.contains("租户") || blob.contains("tenant");
    }

    static List<Map<String, String>> matchedRules(String question, List<Map<String, Object>> rules) {
        List<Map<String, String>> out = new ArrayList<>();
        for (Map<String, Object> r : rules) {
            String key = str(r.get("rule_key"));
            if (!key.isEmpty() && question.contains(key)) {
                Map<String, String> item = new LinkedHashMap<>();
                item.put("category", str(r.get("category")));
                item.put("ruleKey", key);
                item.put("ruleValue", str(r.get("rule_value")));
                out.add(item);
            }
        }
        return out;
    }

    static String searchEngine() {
        String raw = env("SEARCH_ENGINE", "elasticsearch").trim().toLowerCase();
        return "elasticsearch".equals(raw) ? "elasticsearch" : "opensearch";
    }

    static Set<String> allowedCommands(List<Map<String, Object>> rules) {
        Set<String> cmds = new LinkedHashSet<>();
        for (Map<String, Object> r : rules) {
            if ("command".equals(str(r.get("category")))) {
                Object enabled = r.get("enabled");
                if (enabled == null || Boolean.parseBoolean(String.valueOf(enabled))) {
                    String k = str(r.get("rule_key")).trim().toLowerCase();
                    if (!k.isEmpty()) {
                        cmds.add(k);
                    }
                }
            }
        }
        if (cmds.isEmpty()) {
            cmds.addAll(ES_COMMANDS);
        }
        if ("elasticsearch".equals(searchEngine())) {
            // 规则库可能登记了 eval/case 等 ES 专有命令：ES 下必须收口，
            // 否则语句到执行阶段才 400，用户看到的是"检索失败"而不是"语法不支持"
            Set<String> kept = new LinkedHashSet<>(cmds);
            kept.retainAll(ES_COMMANDS);
            cmds = kept.isEmpty() ? new LinkedHashSet<>(ES_COMMANDS) : kept;
        }
        return cmds;
    }

    static Set<String> allowedFields(List<Map<String, Object>> rules, boolean crossTenant) {
        Set<String> fields = new LinkedHashSet<>(BASE_FIELDS);
        Pattern valid = Pattern.compile("[A-Za-z_@][A-Za-z0-9_.@]*");
        for (Map<String, Object> r : rules) {
            if (!"field_alias".equals(str(r.get("category")))) {
                continue;
            }
            Object enabled = r.get("enabled");
            if (enabled != null && !Boolean.parseBoolean(String.valueOf(enabled))) {
                continue;
            }
            String v = str(r.get("rule_value")).trim();
            if (valid.matcher(v).matches() && !TENANT_FIELDS.contains(v)) {
                fields.add(v);
            }
        }
        // 物理租户字段即使被规则库误登记也剔除；虚拟 tenant 只在全部租户范围由代码注入
        if (crossTenant) {
            fields.add(VIRTUAL_TENANT);
        }
        return fields;
    }

    // ==================================================================
    // 租户维度收敛
    // ==================================================================
    static boolean isCrossTenant(String tenant) {
        return CROSS_TENANT_SCOPES.contains(tenant == null ? "" : tenant.trim().toLowerCase());
    }

    /** 只对「代码段」应用 fn，跳过字符串字面量（避免改写 message like '%tenant%'）。 */
    static String mapOutsideLiterals(String text, UnaryOperator<String> fn) {
        if (text == null) {
            return "";
        }
        Matcher m = LITERAL_SPLIT.matcher(text);
        StringBuilder out = new StringBuilder();
        int last = 0;
        int segIndex = 0;
        while (m.find()) {
            String code = text.substring(last, m.start());
            out.append(segIndex % 2 == 0 ? fn.apply(code) : code);
            out.append(m.group());
            last = m.end();
            segIndex++;
        }
        String tail = text.substring(last);
        out.append(segIndex % 2 == 0 ? fn.apply(tail) : tail);
        return out.toString();
    }

    static Object[] canonicalizeTenantField(String stmt) {
        String out = mapOutsideLiterals(stmt, s -> TENANT_PHYSICAL.matcher(s).replaceAll(VIRTUAL_TENANT));
        return new Object[] {out, !out.equals(stmt)};
    }

    static boolean mentionsTenant(String stmt) {
        String cleaned = Pattern.compile("'(?:[^'\\\\]|\\\\.)*'|\"(?:[^\"\\\\]|\\\\.)*\"").matcher(
                stmt == null ? "" : stmt).replaceAll(" ");
        return TENANT_TOKEN.matcher(cleaned).find();
    }

    static boolean hasTenantPredicate(String stmt) {
        for (String seg : (stmt == null ? "" : stmt).split("\\|")) {
            String s = seg.trim();
            if (s.toLowerCase().startsWith("where") && mentionsTenant(s)) {
                return true;
            }
        }
        return false;
    }

    /** 语句开头补一段独立 where：与首段 where 用 and 合并会改变 or 的优先级。 */
    static String injectTenantFilter(String stmt, String code) {
        List<String> parts = new ArrayList<>();
        for (String p : (stmt == null ? "" : stmt).split("\\|")) {
            if (!p.trim().isEmpty()) {
                parts.add(p.trim());
            }
        }
        parts.add(0, "where " + VIRTUAL_TENANT + " = '" + code + "'");
        return String.join(" | ", parts);
    }

    private static Object[] stripStatsByTenant(String body) {
        Matcher m = Pattern.compile("\\bby\\b", Pattern.CASE_INSENSITIVE).matcher(body);
        if (!m.find()) {
            return new Object[] {body, false};
        }
        String agg = body.substring(0, m.start());
        String by = body.substring(m.end());
        if (BY_TENANT_ONLY.matcher(by).matches()) {
            return new Object[] {agg.stripTrailing(), true};
        }
        String updated = by;
        updated = BY_TENANT_HEAD.matcher(updated).replaceFirst("");
        updated = BY_TENANT_TAIL.matcher(updated).replaceFirst("");
        if (updated.equals(by)) {
            return new Object[] {body, false};
        }
        return new Object[] {agg + "by " + updated, true};
    }

    /**
     * 从语句中剥离租户过滤条件。
     *
     * <p>租户由检索上下文决定，写进 PPL 只会把机器码当业务值匹配，导致恒 0 条——
     * 因此这里做纠错而不是"告警后放行"。
     */
    static Object[] stripTenantPredicates(String stmt) {
        boolean hit = false;
        List<String> out = new ArrayList<>();
        Pattern head = Pattern.compile("^(where|fields|stats)\\b(.*)$",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
        for (String segRaw : stmt.split("\\|")) {
            String seg = segRaw.trim();
            if (seg.isEmpty()) {
                continue;
            }
            Matcher m = head.matcher(seg);
            if (!m.matches()) {
                out.add(seg);
                continue;
            }
            String verb = m.group(1).toLowerCase();
            String body = m.group(2);
            if ("fields".equals(verb)) {
                // 字段清单按逗号分隔，租户字段（含 .keyword 子字段）整项删除
                List<String> names = new ArrayList<>();
                for (String n : body.split(",")) {
                    if (!n.trim().isEmpty()) {
                        names.add(n.trim());
                    }
                }
                List<String> kept = new ArrayList<>();
                for (String n : names) {
                    String bare = n.replace("`", "").split("\\.")[0].toLowerCase();
                    if (!TENANT_FIELDS.contains(bare)) {
                        kept.add(n);
                    }
                }
                if (kept.size() != names.size()) {
                    hit = true;
                }
                body = String.join(", ", kept);
            } else if ("stats".equals(verb)) {
                Object[] res = stripStatsByTenant(body);
                body = (String) res[0];
                hit = hit || (Boolean) res[1];
            } else {
                String original = body;
                body = TENANT_HEAD.matcher(body).replaceAll("");
                body = TENANT_TAIL.matcher(body).replaceAll("");
                body = TENANT_ANY.matcher(body).replaceAll("");
                if (!body.equals(original)) {
                    hit = true;
                }
            }
            if (!body.trim().isEmpty()) {
                out.add(verb + " " + body.trim());
            }
        }
        return new Object[] {String.join(" | ", out), hit};
    }

    // ==================================================================
    // prompt
    // ==================================================================
    static String buildPrompt(String question, List<Map<String, Object>> rules,
                              OffsetDateTime now, boolean crossTenant) {
        Map<String, List<Map<String, String>>> grouped = groupRules(rules);
        List<String> cmds = allowedCommands(rules).stream().sorted().toList();
        List<String> sections = new ArrayList<>();
        for (Map.Entry<String, String> e : CATEGORY_TITLES.entrySet()) {
            String cat = e.getKey();
            List<Map<String, String>> items = new ArrayList<>(grouped.getOrDefault(cat, List.of()));
            if (crossTenant && ("deny".equals(cat) || "example".equals(cat) || "field_alias".equals(cat))) {
                items = items.stream().filter(i -> !ruleTouchesTenant(i)).collect(Collectors.toList());
            }
            if (items.isEmpty()) {
                continue;
            }
            List<String> lines = new ArrayList<>();
            for (Map<String, String> i : items) {
                String line = "- " + i.get("ruleKey")
                        + (i.get("ruleValue").isEmpty() ? "" : " → " + i.get("ruleValue"));
                lines.add(line);
            }
            sections.add("【" + e.getValue() + "】\n" + String.join("\n", lines));
        }
        if (crossTenant) {
            sections.add(CROSS_TENANT_SECTION.strip());
        }

        String schema = "{\"ppl\":\"<PPL 语句>\", \"explanation\":\"<一句话说明翻译依据>\", "
                + "\"assumptions\":[\"<假设，可为空数组>\"], \"timeRule\":\"<命中的时间词，无则空字符串>\"}";

        // 租户约束必须跟着检索范围走：单租户下租户不是可查询字段，全部租户下租户正是统计维度
        String tenantRules = crossTenant
                ? "- 当前检索范围是【全部租户】（跨租户巡检）。此时**租户是可查询维度**：字段名统一写 "
                + "`" + VIRTUAL_TENANT + "`（虚拟维度，平台自动落到物理字段并在结果里显示租户中文名），"
                + "不要写 tenant_id / tenant_code / tenant_name。"
                + "用户要求「按租户统计 / 分租户对比 / 每个租户多少」时，必须把 tenant 放进 stats 的 by 子句，"
                + "例如「按租户和级别统计」→ `stats count() by tenant, level`；"
                + "只查某个租户时写 `where tenant = '总部生产'`（中文名或编码都可以）。"
                + "不要假设「租户无法分组」——当前范围下租户可以分组。"
                : "- **租户不是可查询的日志字段**：tenant / tenant_id / tenant_code / tenant_name "
                + "一律不得出现在 where、fields 或任何条件里。用户提到「租户是 X」「X 租户的日志」时，"
                + "不要把它翻译成过滤条件——当前只在一个租户内检索，范围已由检索上下文限定；"
                + "只需照常生成日志内容条件，仅提到租户而没有其他条件时就生成 `head 100`。";

        List<String> blocks = new ArrayList<>();
        blocks.add("你是日志平台的 PPL 检索语句生成器。只输出一个 JSON 对象，不要输出任何解释文字、"
                + "不要使用 Markdown 代码块。");
        blocks.add("输出格式：" + schema);
        blocks.add("【硬约束】");
        blocks.add("- 查询语言为 Elasticsearch PPL，管道用 | 分隔。**不要输出 source= 开头的索引段**，"
                + "语句直接从 where / stats / fields / sort 等命令开始；索引由检索网关按当前租户自动补齐，"
                + "禁止在语句中写死任何租户名、租户编码或索引名。");
        blocks.add(tenantRules);
        blocks.add("- 只能使用这些命令：" + String.join(", ", cmds) + "。只生成只读查询，禁止任何写操作。");
        blocks.add("elasticsearch".equals(searchEngine())
                ? "- 当前检索引擎是 Elasticsearch 7，没有 PPL 插件：**禁止 eval / case / dedup / top / "
                + "rename / parse / rex**；按时间粒度统计只能写成 "
                + "`stats count() by span(@timestamp, 5m)`（间隔支持 s/m/h/d，且 span 必须单独分组）。"
                : "- 按时间粒度统计写成 `stats count() by span(@timestamp, 5m)`。");
        blocks.add("- 语句末尾必须带 head 加数字（结果上限），没有就补 head 100。");
        blocks.add("- 时间范围不要写进 PPL：后端会按当前时间确定性换算；只需在 timeRule 字段回报"
                + "命中的时间词（如「最近10分钟」「今天」），没有时间词就填空字符串。");
        blocks.add("- 只有当用户问句里明确提到「来源 / 服务 / 索引」时，才按业务词映射把它翻译成 where 里的"
                + "字段过滤条件；问句没提到来源时，语句中禁止出现 source 字段，也不要输出任何索引名。");
        blocks.add("- 只使用下面列出的字段名，字段名区分大小写；遇到无法确定的业务名词，"
                + "把它放进 assumptions，不要杜撰字段。");
        blocks.addAll(sections);
        blocks.add("【当前时间】" + now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + " (UTC+8)");
        blocks.add("【用户问句】" + question);
        return String.join("\n\n", blocks);
    }

    // ==================================================================
    // 模型网关
    // ==================================================================
    private static Object[] chatCompletions(Map<String, Object> row, String prompt, String model) {
        String base = str(row.get("base_url")).stripTrailing();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String lower = base.toLowerCase();
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            throw new Nl2PplException("model", "Base URL 非法", base,
                    "请到「模型接入」填写 http(s) 开头的地址");
        }
        String path = base.endsWith("/v1") ? "/chat/completions" : "/v1/chat/completions";
        String url = base + path;

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        String key = str(row.get("api_key")).trim();
        if (!key.isEmpty()) {
            headers.put("Authorization", "Bearer " + key);
        }
        Map<String, Object> extra = asDict(row.get("extra"));
        if (extra.get("headers") instanceof Map<?, ?> hs) {
            for (Map.Entry<?, ?> e : hs.entrySet()) {
                headers.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
        }
        int timeout = Math.min(intOf(row.get("timeout"), 30), 90);

        // 思考型模型（deepseek-v4-flash / *-reasoner 之类）会先把 token 花在 reasoning 上，
        // 800 的上限会被思考内容吃干净，content 直接是空串。这里给足预算，并在真的被截断时
        // 自动翻倍重试一次；仍为空则明确告知原因，而不是报“既不是 JSON 也不是 PPL”。
        int budget = Math.max(512, Math.min(intOf(row.get("max_tokens"), 4096), 8192));
        Object[] first = chatOnce(url, headers, model, prompt, budget, timeout);
        String text = str(first[0]).trim();
        if (text.isEmpty() && "length".equals(String.valueOf(first[1]))) {
            int retryBudget = Math.min(8192, budget * 2);
            Object[] second = chatOnce(url, headers, model, prompt, retryBudget, timeout);
            text = str(second[0]).trim();
            if (!text.isEmpty()) {
                first = second;
            } else {
                throw new Nl2PplException("model",
                        "模型思考占满输出上限（" + retryBudget + " tokens），仍未返回语句",
                        "finish_reason=length，usage=" + second[2],
                        "该模型为思考型：可到「模型接入」改用指令型模型（如 deepseek-chat），"
                                + "或调大该接入的 max_tokens");
            }
        }
        if (text.isEmpty()) {
            throw new Nl2PplException("model", "模型返回空内容", "finish_reason=" + first[1]
                    + "，usage=" + first[2], "确认模型可用、配额充足，或换一个接入");
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("via", "chat-completions");
        meta.put("url", url);
        meta.put("statusCode", 200);
        return new Object[] {text, meta};
    }

    /** 单次 /chat/completions 调用：返回 [content, finish_reason, usage]。 */
    private static Object[] chatOnce(String url, Map<String, String> headers, String model,
                                     String prompt, int maxTokens, int timeout) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", List.of(
                Map.of("role", "system", "content", "你只输出严格 JSON，不输出其它内容。"),
                Map.of("role", "user", "content", prompt)));
        payload.put("temperature", 0);
        payload.put("max_tokens", maxTokens);
        payload.put("stream", false);

        HttpResponse<String> resp;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeout))
                    .POST(HttpRequest.BodyPublishers.ofString(writeJson(payload)));
            headers.forEach(builder::header);
            resp = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new Nl2PplException("model", "模型请求被中断", ex.getMessage(),
                    "检查网络 / Base URL / 容器能否访问该地址");
        } catch (Exception ex) {
            throw new Nl2PplException("model", "模型请求失败：" + ex.getClass().getSimpleName(),
                    snippet(String.valueOf(ex.getMessage()), 300),
                    "检查网络 / Base URL / 容器能否访问该地址");
        }
        if (resp.statusCode() != 200) {
            String detail = snippet(resp.body(), 400);
            String hint = "";
            if ((resp.statusCode() == 400 || resp.statusCode() == 404)
                    && detail.toLowerCase().contains("model")) {
                hint = "模型名可能不受该服务支持，请到「模型接入」核对模型 ID（可用 /models 查询清单）";
            }
            throw new Nl2PplException("model", "模型返回 HTTP " + resp.statusCode(), detail, hint);
        }
        try {
            Map<String, Object> data = MAPPER.readValue(resp.body(),
                    new TypeReference<LinkedHashMap<String, Object>>() {
                    });
            Map<String, Object> choice = mapOf(listOf(data.get("choices")).get(0));
            Map<String, Object> msg = choice.get("message") instanceof Map<?, ?> m ? mapOf(m) : Map.of();
            String content = str(msg.get("content"));
            String finish = str(choice.get("finish_reason"));
            String usage = String.valueOf(data.get("usage"));
            return new Object[] {content, finish, usage};
        } catch (Exception ex) {
            throw new Nl2PplException("model", "模型响应格式无法解析", snippet(resp.body(), 400),
                    "确认该接口为 OpenAI 兼容 /chat/completions");
        }
    }

    private static Object[] invokeModel(Map<String, Object> row, String prompt, String modelNameOverride) {
        String kind = str(row.get("kind"));
        String model = modelNameOverride == null ? "" : modelNameOverride.trim();
        if (model.isEmpty()) {
            model = str(row.get("model_name")).trim();
        }
        if (model.isEmpty()) {
            throw new Nl2PplException("config", "该接入未配置模型名", "",
                    "到「模型接入」编辑该配置，填写或选择模型");
        }
        if ("commercial".equals(kind) || "local".equals(kind)) {
            return chatCompletions(row, prompt, model);
        }
        throw new Nl2PplException("config", "不支持的接入类型：" + kind, "", "");
    }

    // ==================================================================
    // 输出解析与规范化闸门
    // ==================================================================
    static Map<String, Object> parseModelOutput(String text) {
        String t = text == null ? "" : text.trim();
        t = t.replaceFirst("(?i)^```(?:json)?\\s*", "");
        t = t.replaceFirst("\\s*```$", "");
        int start = t.indexOf('{');
        int end = t.lastIndexOf('}');
        String candidate = (start >= 0 && end > start) ? t.substring(start, end + 1) : t;
        try {
            Map<String, Object> data = MAPPER.readValue(candidate,
                    new TypeReference<LinkedHashMap<String, Object>>() {
                    });
            return data;
        } catch (Exception ignored) {
            // 兼容小模型不听话、直接吐一行 PPL 的情况（索引段可选，语句可直接以 where 开头）
        }
        if (Pattern.compile("\\bsource\\s*=", Pattern.CASE_INSENSITIVE).matcher(t).find()
                || Pattern.compile("^\\s*(where|stats|fields|sort|head)\\b",
                Pattern.CASE_INSENSITIVE).matcher(t).find()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ppl", t);
            out.put("explanation", "模型直接返回语句（未按 JSON 格式），已按语句解析");
            out.put("assumptions", new ArrayList<>());
            out.put("timeRule", "");
            return out;
        }
        throw new Nl2PplException("parse", "模型输出既不是 JSON 也不是 PPL 语句", snippet(t, 500),
                "可换用指令遵循更好的模型，或降低 temperature");
    }

    private static Set<String> extractFieldTokens(String segment) {
        String cleaned = Pattern.compile("'(?:[^'\\\\]|\\\\.)*'|\"(?:[^\"\\\\]|\\\\.)*\"")
                .matcher(segment).replaceAll(" ");
        Matcher m = Pattern.compile("[@A-Za-z_][A-Za-z0-9_.@]*").matcher(cleaned);
        Set<String> tokens = new LinkedHashSet<>();
        while (m.find()) {
            String tk = m.group();
            if (!NON_FIELD_TOKENS.contains(tk.toLowerCase())
                    && !tk.replaceFirst("\\.", "").matches("\\d+")) {
                tokens.add(tk);
            }
        }
        return tokens;
    }

    /** 模型输出按不可信输入处理：剥离索引段、白名单、补上限；未知字段只告警不硬拒。 */
    static Object[] normalizePpl(String ppl, List<Map<String, Object>> rules, boolean crossTenant) {
        List<String> warnings = new ArrayList<>();
        String stmt = ppl == null ? "" : ppl.trim();
        while (stmt.startsWith("`")) {
            stmt = stmt.substring(1).trim();
        }
        while (stmt.endsWith("`")) {
            stmt = stmt.substring(0, stmt.length() - 1).trim();
        }
        stmt = stmt.replaceAll("\\s+", " ");
        if (stmt.isEmpty()) {
            throw new Nl2PplException("validate", "模型未生成 PPL 语句", "ppl 字段为空", "");
        }
        if (stmt.length() > 2000) {
            throw new Nl2PplException("validate", "生成语句过长，已拒绝", stmt.length() + " 字符", "");
        }

        Set<String> cmds = allowedCommands(rules);
        Set<String> fields = allowedFields(rules, crossTenant);
        List<String> parts = new ArrayList<>();
        for (String p : stmt.split("\\|")) {
            if (!p.trim().isEmpty()) {
                parts.add(p.trim());
            }
        }
        if (parts.isEmpty()) {
            throw new Nl2PplException("validate", "生成语句为空", "", "");
        }

        // 第一段：生成器不输出索引，索引由检索网关按租户补齐；模型照抄示例加的 source= 一律剥离
        if (Pattern.compile("^source\\s*=", Pattern.CASE_INSENSITIVE).matcher(parts.get(0)).find()) {
            parts.remove(0);
            warnings.add("已移除模型自行添加的 source= 索引段；索引由检索网关按当前租户补齐");
            if (parts.isEmpty()) {
                throw new Nl2PplException("validate", "模型只生成了索引段，没有查询条件", "", "");
            }
        }

        // 租户维度按检索范围处理，两条路径互斥
        if (crossTenant) {
            Object[] res = canonicalizeTenantField(String.join(" | ", parts));
            String canonical = (String) res[0];
            if ((Boolean) res[1]) {
                warnings.add("已将语句中的 tenant_id / tenant_code / tenant_name 统一为虚拟字段 "
                        + VIRTUAL_TENANT + "（执行时由检索网关翻译为物理字段，结果中显示租户中文名）");
                parts = new ArrayList<>();
                for (String p : canonical.split("\\|")) {
                    if (!p.trim().isEmpty()) {
                        parts.add(p.trim());
                    }
                }
            }
        } else {
            Object[] res = stripTenantPredicates(String.join(" | ", parts));
            if ((Boolean) res[1]) {
                warnings.add("已移除语句中的租户过滤条件：当前为单租户检索范围，租户由检索上下文（请求的 tenant 参数）"
                        + "决定，不是日志字段；写进 PPL 会用中文名去匹配机器码，导致查不到数据");
                parts = new ArrayList<>();
                for (String p : ((String) res[0]).split("\\|")) {
                    if (!p.trim().isEmpty()) {
                        parts.add(p.trim());
                    }
                }
                if (parts.isEmpty()) {
                    parts.add("head " + DEFAULT_HEAD);
                }
            }
        }

        String first = parts.get(0);
        if (!Pattern.compile("^\\s*(where|stats|fields|sort|head)\\b", Pattern.CASE_INSENSITIVE)
                .matcher(first).find()) {
            throw new Nl2PplException("validate", "语句首段不是允许的查询命令：" + snippet(first, 60), "",
                    "检查模型输出或规则库命令白名单");
        }

        for (String seg : parts) {
            Matcher m = Pattern.compile("^([A-Za-z_@]+)").matcher(seg);
            String verb = m.find() ? m.group(1).toLowerCase() : "";
            if (WRITE_WORDS.contains(verb)) {
                throw new Nl2PplException("validate", "检测到写操作命令「" + verb + "」，已拒绝",
                        snippet(seg, 200), "");
            }
            if (!cmds.contains(verb)) {
                throw new Nl2PplException("validate", "命令「" + verb + "」不在 PPL 语法规则库白名单内",
                        snippet(seg, 200), "到「PPL 语法规则库 → 命令白名单」登记后再试");
            }
            Set<String> unknown = new LinkedHashSet<>(extractFieldTokens(seg));
            unknown.removeAll(fields);
            if (!unknown.isEmpty()) {
                List<String> shown = unknown.stream().limit(5).toList();
                warnings.add("段「" + verb + "」出现规则库未登记的字段：" + String.join(", ", shown)
                        + "（动态 mapping 下保留但请核对）");
            }
        }

        // 写操作关键字整句兜底（避开字符串字面量）
        String literalsRemoved = Pattern.compile("'(?:[^'\\\\]|\\\\.)*'|\"(?:[^\"\\\\]|\\\\.)*\"")
                .matcher(stmt).replaceAll(" ");
        for (String w : WRITE_WORDS) {
            if (Pattern.compile("\\b" + w + "\\b", Pattern.CASE_INSENSITIVE).matcher(literalsRemoved).find()) {
                throw new Nl2PplException("validate", "语句含写操作关键字「" + w + "」，已拒绝",
                        snippet(stmt, 200), "");
            }
        }

        // head 上限：缺失补齐，过大收敛
        int headIdx = -1;
        for (int i = 0; i < parts.size(); i++) {
            if (Pattern.compile("^head\\b", Pattern.CASE_INSENSITIVE).matcher(parts.get(i)).find()) {
                headIdx = i;
                break;
            }
        }
        if (headIdx < 0) {
            parts.add("head " + DEFAULT_HEAD);
            warnings.add("模型语句缺少结果上限，后端已补 head " + DEFAULT_HEAD);
        } else {
            Matcher m = Pattern.compile("\\bhead\\s+(\\d+)", Pattern.CASE_INSENSITIVE)
                    .matcher(parts.get(headIdx));
            if (m.find() && Integer.parseInt(m.group(1)) > MAX_HEAD) {
                parts.set(headIdx, parts.get(headIdx).replaceAll("(?i)\\bhead\\s+\\d+", "head " + MAX_HEAD));
                warnings.add("结果上限超过 " + MAX_HEAD + "，已收敛");
            }
        }
        return new Object[] {String.join(" | ", parts), warnings};
    }

    // ==================================================================
    // 时间词 → 绝对区间（确定性代码，不交给模型）
    // ==================================================================
    static Map<String, Object> resolveTime(String question, OffsetDateTime now) {
        Matcher m = Pattern.compile("最近\\s*(\\d+)\\s*(分钟|小时|天)").matcher(question);
        if (m.find()) {
            int n = Integer.parseInt(m.group(1));
            OffsetDateTime from = switch (m.group(2)) {
                case "分钟" -> now.minusMinutes(n);
                case "小时" -> now.minusHours(n);
                default -> now.minusDays(n);
            };
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("from", fmtIso(from));
            out.put("to", fmtIso(now));
            out.put("label", m.group(0));
            return out;
        }
        if (question.contains("今天")) {
            OffsetDateTime start = now.truncatedTo(ChronoUnit.DAYS);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("from", fmtIso(start));
            out.put("to", fmtIso(now));
            out.put("label", "今天");
            return out;
        }
        if (question.contains("昨天")) {
            OffsetDateTime today = now.truncatedTo(ChronoUnit.DAYS);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("from", fmtIso(today.minusDays(1)));
            out.put("to", fmtIso(today));
            out.put("label", "昨天");
            return out;
        }
        return null;
    }

    private static String fmtIso(OffsetDateTime t) {
        return t.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
    }

    // ==================================================================
    // 租户一致性提示
    // ==================================================================
    static Map<String, Object> detectTenant(String question, String current,
                                            List<Map<String, Object>> tenants) {
        if (tenants == null || tenants.isEmpty()) {
            return null;
        }
        String q = question == null ? "" : question;
        List<Map<String, String>> hits = new ArrayList<>();
        for (Map<String, Object> t : tenants) {
            String code = str(t.get("code")).trim();
            String name = str(t.get("name")).trim();
            if (code.isEmpty()) {
                continue;
            }
            boolean mentioned = (!name.isEmpty() && q.contains(name))
                    || Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(code) + "(?![A-Za-z0-9_])",
                    Pattern.CASE_INSENSITIVE).matcher(q).find();
            if (mentioned) {
                Map<String, String> hit = new LinkedHashMap<>();
                hit.put("code", code);
                hit.put("label", name.isEmpty() ? code : name);
                hits.add(hit);
            }
        }
        if (hits.isEmpty()) {
            return null;
        }
        boolean cross = isCrossTenant(current);

        if (hits.size() > 1) {
            String labels = hits.stream().map(h -> h.get("label")).collect(Collectors.joining("、"));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("requested", labels);
            out.put("code", "");
            out.put("current", current);
            out.put("applied", false);
            out.put("mismatch", false);
            out.put("message", "问句点名多个租户（" + labels + "），"
                    + (cross ? "已按 tenant 维度分别统计，未收窄到单个租户"
                    : "但当前是单租户检索范围，只能命中当前租户"));
            return out;
        }

        String label = hits.get(0).get("label");
        String code = hits.get(0).get("code");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requested", label);
        out.put("code", code);
        out.put("current", current);
        if (cross) {
            out.put("applied", true);
            out.put("mismatch", false);
            out.put("message", "问句点名租户「" + label + "」(" + code + ")，当前是「全部租户」范围；"
                    + "语句已按租户维度限定到该租户，结果不会混入其他租户");
            return out;
        }
        if (code.equals(current)) {
            out.put("applied", true);
            out.put("mismatch", false);
            out.put("message", "问句点名的租户「" + label + "」与当前检索租户一致");
            return out;
        }
        out.put("applied", false);
        out.put("mismatch", true);
        out.put("message", "问句点名的租户是「" + label + "」(" + code + ")，当前检索租户是「" + current + "」；"
                + "语句已按当前租户生成，需把顶栏租户切到「" + label + "」后再执行才会命中");
        return out;
    }

    // ==================================================================
    // 主流程
    // ==================================================================
    public static Map<String, Object> generate(String question, Map<String, Object> row,
                                               List<Map<String, Object>> rules, String tenant,
                                               String modelName, boolean includePrompt,
                                               List<Map<String, Object>> tenants) {
        long started = System.currentTimeMillis();
        OffsetDateTime now = OffsetDateTime.now(CST);
        String q = question == null ? "" : question.trim();
        String modelUsed = modelName == null ? "" : modelName.trim();
        if (modelUsed.isEmpty()) {
            modelUsed = str(row.get("model_name")).trim();
        }
        boolean cross = isCrossTenant(tenant);
        Map<String, Object> tenantHint = detectTenant(q, tenant, tenants);

        Map<String, Object> base = new LinkedHashMap<>();
        base.put("ok", false);
        base.put("question", q);
        base.put("tenant", tenant);
        base.put("tenantScope", cross ? "all" : "single");
        base.put("tenantDimension", cross);
        base.put("tenantHint", tenantHint);
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("id", row.get("id"));
        model.put("name", row.get("name"));
        model.put("kind", row.get("kind"));
        model.put("modelName", modelUsed);
        base.put("model", model);
        base.put("matchedRules", matchedRules(q, rules));
        base.put("injectedRuleCount", rules.size());

        try {
            String prompt = buildPrompt(q, rules, now, cross);
            Object[] call = invokeModel(row, prompt, modelName);
            String text = (String) call[0];
            @SuppressWarnings("unchecked")
            Map<String, Object> callMeta = (Map<String, Object>) call[1];
            Map<String, Object> parsed = parseModelOutput(text);
            String rawPpl = str(parsed.get("ppl"));
            Object[] normalized = normalizePpl(rawPpl, rules, cross);
            String ppl = (String) normalized[0];
            @SuppressWarnings("unchecked")
            List<String> warnings = new ArrayList<>((List<String>) normalized[1]);

            // 全部租户 + 问句点名某租户：确定性补一段租户条件，避免把全院租户日志都算进去
            if (cross && tenantHint != null && !str(tenantHint.get("code")).isEmpty()
                    && !hasTenantPredicate(ppl)) {
                String code = str(tenantHint.get("code"));
                ppl = injectTenantFilter(ppl, code);
                warnings.add(0, "问句点名租户「" + tenantHint.get("requested") + "」，已在语句开头补 "
                        + "where " + VIRTUAL_TENANT + " = '" + code + "'，结果不会混入其他租户");
            }
            // 时间范围不写进 PPL：由检索网关 /pql 执行时作为独立 where 注入，避免模型算错边界
            Map<String, Object> timeRange = resolveTime(q, now);
            if (tenantHint != null && Boolean.TRUE.equals(tenantHint.get("mismatch"))) {
                // 放最前：租户范围不对会让整条查询结论失真，比字段告警更该先看到
                warnings.add(0, str(tenantHint.get("message")));
            }
            List<String> assumptions = new ArrayList<>();
            for (Object a : listOf(parsed.get("assumptions"))) {
                assumptions.add(String.valueOf(a));
            }
            if (cross) {
                // 跨租户下租户本就可分组，模型若还写"租户无法作为字段"会直接把用户带错，丢弃这类前提
                List<String> kept = new ArrayList<>();
                for (String a : assumptions) {
                    boolean contradicts = a.contains("租户") && Pattern.compile("无法|不能|不作为|不可").matcher(a).find();
                    if (!contradicts) {
                        kept.add(a);
                    }
                }
                assumptions = kept;
            }
            String explanation = str(parsed.get("explanation"));
            if (cross && explanation.contains("租户")
                    && Pattern.compile("不作为|无法|不可|不能").matcher(explanation).find()) {
                explanation = "当前为「全部租户」范围：租户维度可用（虚拟字段 tenant），"
                        + "平台会翻译为物理字段并在结果中显示租户中文名。";
            }

            Map<String, Object> result = new LinkedHashMap<>(base);
            result.put("ok", true);
            result.put("ppl", ppl);
            result.put("rawPpl", rawPpl);
            result.put("explanation", explanation);
            result.put("assumptions", assumptions.subList(0, Math.min(8, assumptions.size())));
            result.put("timeRule", str(parsed.get("timeRule")));
            result.put("timeRange", timeRange);
            result.put("warnings", warnings);
            result.put("call", callMeta);
            result.put("elapsedMs", System.currentTimeMillis() - started);
            if (includePrompt) {
                result.put("prompt", prompt);
            }
            return result;
        } catch (Nl2PplException ex) {
            Map<String, Object> result = new LinkedHashMap<>(base);
            result.put("ok", false);
            result.put("stage", ex.stage());
            result.put("error", ex.getMessage());
            result.put("detail", ex.detail());
            result.put("hint", ex.hint());
            result.put("elapsedMs", System.currentTimeMillis() - started);
            return result;
        } catch (RuntimeException ex) {
            Map<String, Object> result = new LinkedHashMap<>(base);
            result.put("ok", false);
            result.put("stage", "unknown");
            result.put("error", ex.getClass().getSimpleName() + ": " + ex.getMessage());
            result.put("detail", "");
            result.put("hint", "");
            result.put("elapsedMs", System.currentTimeMillis() - started);
            return result;
        }
    }

    // ==================================================================
    // 工具
    // ==================================================================
    private static String env(String name, String fallback) {
        return Config.get(name, fallback);
    }

    static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    static int intOf(Object v, int fallback) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null || "".equals(v) ? fallback : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> mapOf(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    static List<Object> listOf(Object v) {
        return v instanceof List<?> l ? (List<Object>) l : new ArrayList<>();
    }

    static Map<String, Object> asDict(Object value) {
        return Jsonb.map(value);
    }

    private static String writeJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("JSON 序列化失败", ex);
        }
    }

    static List<String> sortedList(Set<String> values) {
        return new ArrayList<>(values).stream().sorted().toList();
    }

    static List<String> asStringList(Object value) {
        List<String> out = new ArrayList<>();
        for (Object o : listOf(value)) {
            out.add(String.valueOf(o));
        }
        return out;
    }

    static List<String> split(String value, String sep) {
        if (value == null || value.isEmpty()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(Arrays.asList(value.split(Pattern.quote(sep))));
    }
}
