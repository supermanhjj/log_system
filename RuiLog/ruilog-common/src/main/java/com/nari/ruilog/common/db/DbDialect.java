package com.nari.ruilog.common.db;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.nari.ruilog.common.config.Config;

/**
 * 关系库双方言判定与 SQL 最小改写（与 Python 版 services/ruilog_db.py 同口径）。
 *
 * <p>业务 SQL 一直按 PostgreSQL 写（GaussDB / PolarDB PG 同一套），MySQL 侧只在执行前
 * 做文本改写，业务代码不再写第二份 SQL：
 * <ul>
 *   <li>{@code ::jsonb} 等 PG 类型转换 → 去掉，交给 JDBC 按列类型转换</li>
 *   <li>{@code ILIKE} → {@code LIKE}（utf8mb4 排序规则本身大小写不敏感）</li>
 *   <li>{@code col @> ?::jsonb} → {@code JSON_CONTAINS(col, ?)}</li>
 *   <li>{@code ON CONFLICT ... DO NOTHING/UPDATE} → {@code INSERT IGNORE} / {@code ON DUPLICATE KEY UPDATE}</li>
 *   <li>{@code interval '7 day'} → {@code INTERVAL 7 DAY}</li>
 *   <li>{@code key/match/value/action} 等保留字列名 → 反引号</li>
 * </ul>
 * {@code RETURNING} 不能只改文本，由 {@link RuiLogJdbcTemplate} 拆成「先写后查」。
 */
public final class DbDialect {

    private static final Pattern ANY_JSON = Pattern.compile("(\\w+)\\s+@>\\s+\\?(?:::jsonb)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CAST = Pattern.compile(
            "::(?:jsonb|json|int|integer|bigint|smallint|text|date|timestamp(?:\\s+with\\s+time\\s+zone)?"
                    + "|float|double\\s+precision|numeric|boolean|bool)(?:\\[\\])?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern JSON_CAST = Pattern.compile("::jsonb", Pattern.CASE_INSENSITIVE);
    private static final Pattern INTERVAL_LITERAL = Pattern.compile("interval\\s+'(\\d+)\\s+(\\w+)'",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PLUS_INTERVAL = Pattern.compile("\\?\\s*\\+\\s*INTERVAL\\s+(\\d+)\\s+(\\w+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CONFLICT_NOTHING = Pattern.compile(
            "\\s+ON\\s+CONFLICT(?:\\s*\\([^)]*\\))?\\s+DO\\s+NOTHING", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONFLICT_UPDATE = Pattern.compile(
            "\\s+ON\\s+CONFLICT\\s*\\([^)]*\\)\\s+DO\\s+UPDATE\\s+SET\\s+(.*)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern INSERT_HEAD = Pattern.compile("^\\s*INSERT\\s+INTO", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXCLUDED = Pattern.compile("EXCLUDED\\.(\\w+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern INSERT_TABLE = Pattern.compile("INSERT(?:\\s+IGNORE)?\\s+INTO\\s+(\\w+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RESERVED = Pattern.compile("\\b(key|match|value|action)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final Map<String, String> PROTECTED = new LinkedHashMap<>();

    static {
        PROTECTED.put("ON DUPLICATE KEY UPDATE", "\u0000P0\u0000");
        PROTECTED.put("PRIMARY KEY", "\u0000P1\u0000");
        PROTECTED.put("FOREIGN KEY", "\u0000P2\u0000");
        PROTECTED.put("NO ACTION", "\u0000P3\u0000");
        PROTECTED.put("INSERT IGNORE INTO", "\u0000P4\u0000");
    }

    private DbDialect() {
    }

    /** mysql | postgres。显式 DB_DIALECT 优先，其次 DB_FLAVOR，最后看 MYSQL_ 与 POLARDB_MYSQL_ 前缀是否配置。 */
    public static String dialect() {
        String raw = Config.get("DB_DIALECT").toLowerCase(Locale.ROOT);
        if (raw.equals("mysql") || raw.equals("mariadb") || raw.equals("polardb-mysql")
                || raw.equals("polardb_mysql") || raw.equals("polardb_mysql_5_7")) {
            return "mysql";
        }
        if (raw.equals("postgres") || raw.equals("postgresql") || raw.equals("pg") || raw.equals("gaussdb")
                || raw.equals("polardb-pg") || raw.equals("polardb_pg")) {
            return "postgres";
        }
        String flavor = Config.get("DB_FLAVOR").toLowerCase(Locale.ROOT);
        if (flavor.equals("mysql") || flavor.equals("mariadb") || flavor.equals("polardb-mysql")
                || flavor.equals("polardb_mysql")) {
            return "mysql";
        }
        for (String key : new String[] {"MYSQL_HOST", "MYSQL_DSN", "POLARDB_MYSQL_HOST", "POLARDB_MYSQL_DSN"}) {
            if (!Config.get(key).isEmpty()) {
                return "mysql";
            }
        }
        return "postgres";
    }

    public static boolean isMysql() {
        return "mysql".equals(dialect());
    }

    /** 三态方言：GaussDB 独立一门，不再并入 PostgreSQL。 */
    public static DbDialectType dialectType() {
        return DbDialectType.ofConfig();
    }

    /**
     * ON CONFLICT → ON DUPLICATE KEY UPDATE，供 GaussDB「第二档」使用。
     *
     * <p>只在现场确认过表约束与更新语义、并通过 {@code GAUSSDB_UPSERT_MODE=duplicate}
     * 显式开启时才走这条；默认不启用——冲突判定比 ON CONFLICT 宽，多唯一约束的表会出偏差。
     */
    public static String toDuplicateKey(String sql) {
        UpsertStatement up = UpsertStatement.parse(sql);
        String noop = up.conflictColumns().isEmpty()
                ? up.argumentIndexes().keySet().iterator().next()
                : up.conflictColumns().get(0);
        String s = sql.replaceAll("(?i)\\s+ON\\s+CONFLICT\\s*(?:\\([^)]*\\))?\\s+DO\\s+NOTHING",
                " ON DUPLICATE KEY UPDATE " + noop + " = " + noop);
        s = s.replaceAll("(?i)\\s+ON\\s+CONFLICT\\s*\\([^)]*\\)\\s+DO\\s+UPDATE\\s+SET",
                " ON DUPLICATE KEY UPDATE");
        s = EXCLUDED.matcher(s).replaceAll("VALUES($1)");
        return s;
    }

    /** MySQL 下把 PG 方言改写成等价的 MySQL 语句；PG 原样返回。 */
    public static String adapt(String sql) {
        return adapt(sql, isMysql());
    }

    /** 显式方言版本，供单测在不改环境变量的前提下覆盖两种分支。 */
    public static String adapt(String sql, boolean mysql) {
        if (sql == null) {
            return sql;
        }
        if (!mysql) {
            // JSON 列降级：JSONB 不存在时先把转型换成 ::json（pgjdbc 传 String 不加转型会被
            // 当成 varchar 拒掉）；TEXT 列则连转型一起去掉
            String mode = DbCapabilities.jsonMode();
            if ("json".equalsIgnoreCase(mode)) {
                return JSON_CAST.matcher(sql).replaceAll("::json");
            }
            if ("text".equalsIgnoreCase(mode)) {
                return JSON_CAST.matcher(sql).replaceAll("");
            }
            return sql;
        }
        String s = sql;
        s = s.replaceAll("(?i)\\bILIKE\\b", "LIKE");
        s = ANY_JSON.matcher(s).replaceAll("JSON_CONTAINS($1, ?)");
        s = CAST.matcher(s).replaceAll("");
        s = INTERVAL_LITERAL.matcher(s).replaceAll("INTERVAL $1 $2");
        s = PLUS_INTERVAL.matcher(s).replaceAll("DATE_ADD(?, INTERVAL $1 $2)");
        s = translateUpsert(s);
        s = quoteReserved(s);
        return s;
    }

    private static String translateUpsert(String sql) {
        String s = sql;
        Matcher nothing = CONFLICT_NOTHING.matcher(s);
        if (nothing.find()) {
            s = INSERT_HEAD.matcher(nothing.replaceFirst("")).replaceFirst("INSERT IGNORE INTO");
        }
        Matcher update = CONFLICT_UPDATE.matcher(s);
        if (!update.find()) {
            return s;
        }
        String body = EXCLUDED.matcher(update.group(1)).replaceAll("VALUES($1)");
        Matcher table = INSERT_TABLE.matcher(s);
        if (table.find()) {
            body = body.replaceAll("(?i)\\b" + Pattern.quote(table.group(1)) + "\\.(\\w+)", "$1");
        }
        return s.substring(0, update.start()) + " ON DUPLICATE KEY UPDATE " + body;
    }

    /** MySQL 保留字列名加反引号；字符串字面量与已有反引号区段原样跳过。 */
    private static String quoteReserved(String sql) {
        String text = sql;
        for (Map.Entry<String, String> e : PROTECTED.entrySet()) {
            text = Pattern.compile(Pattern.quote(e.getKey()), Pattern.CASE_INSENSITIVE)
                    .matcher(text).replaceAll(Matcher.quoteReplacement(e.getValue()));
        }
        StringBuilder out = new StringBuilder(text.length() + 16);
        int i = 0;
        int n = text.length();
        while (i < n) {
            char ch = text.charAt(i);
            if (ch == '\'') {
                int j = i + 1;
                while (j < n) {
                    if (text.charAt(j) == '\\') {
                        j += 2;
                        continue;
                    }
                    if (text.charAt(j) == '\'') {
                        if (j + 1 < n && text.charAt(j + 1) == '\'') {
                            j += 2;
                            continue;
                        }
                        j++;
                        break;
                    }
                    j++;
                }
                out.append(text, i, Math.min(j, n));
                i = j;
                continue;
            }
            if (ch == '`') {
                int j = text.indexOf('`', i + 1);
                j = j < 0 ? n : j + 1;
                out.append(text, i, j);
                i = j;
                continue;
            }
            Matcher m = RESERVED.matcher(text);
            m.region(i, n);
            if (m.lookingAt() && (i == 0 || !(Character.isLetterOrDigit(text.charAt(i - 1))
                    || text.charAt(i - 1) == '_'))) {
                out.append('`').append(m.group()).append('`');
                i = m.end();
                continue;
            }
            out.append(ch);
            i++;
        }
        String result = out.toString();
        for (Map.Entry<String, String> e : PROTECTED.entrySet()) {
            result = result.replace(e.getValue(), e.getKey());
        }
        return result;
    }

    /** RETURNING 拆分结果：base 为可执行语句，cols 为回查列清单。 */
    public record Returning(String base, String cols) {
    }

    public static Returning splitReturning(String sql) {
        if (sql == null) {
            return null;
        }
        Matcher m = Pattern.compile("(?is)\\s+RETURNING\\s+([^;]+?)\\s*$").matcher(sql);
        if (!m.find()) {
            return null;
        }
        return new Returning(sql.substring(0, m.start()).trim(), m.group(1).trim());
    }

    public static String head(String sql) {
        String t = sql == null ? "" : sql.trim();
        int idx = 0;
        while (idx < t.length() && Character.isLetter(t.charAt(idx))) {
            idx++;
        }
        return t.substring(0, idx).toUpperCase(Locale.ROOT);
    }

    public static String tableOf(String sql) {
        for (String regex : new String[] {"INSERT(?:\\s+IGNORE)?\\s+INTO\\s+`?(\\w+)`?",
                "UPDATE\\s+`?(\\w+)`?", "DELETE\\s+FROM\\s+`?(\\w+)`?"}) {
            Matcher m = Pattern.compile(regex, Pattern.CASE_INSENSITIVE).matcher(sql);
            if (m.find()) {
                return m.group(1);
            }
        }
        return "";
    }

    public static String whereOf(String sql) {
        Matcher m = Pattern.compile("\\bWHERE\\b(.+)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(sql);
        return m.find() ? m.group(1).trim() : "";
    }

    public static int placeholders(String text) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '?') {
                count++;
            }
        }
        return count;
    }

    public static Object[] lastN(Object[] args, int n) {
        if (args == null || n <= 0) {
            return new Object[0];
        }
        int from = Math.max(0, args.length - n);
        Object[] out = new Object[args.length - from];
        System.arraycopy(args, from, out, 0, out.length);
        return out;
    }
}
