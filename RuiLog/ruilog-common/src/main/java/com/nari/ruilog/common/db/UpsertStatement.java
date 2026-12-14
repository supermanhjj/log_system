package com.nari.ruilog.common.db;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把一条 {@code INSERT ... VALUES ... ON CONFLICT ... [RETURNING ...]} 拆成可分解执行的形式。
 *
 * <p>存在的意义：GaussDB 2.x 的解析器没有 PG 9.5 引入的 {@code ON CONFLICT}，但
 * {@code UPDATE} / {@code INSERT} / {@code RETURNING} 是 PG 9.2 就有的，
 * 所以把一条语句拆成"先 UPDATE，没有行再 INSERT"就能从 9.2 到 17 全程跑通。
 *
 * <p>只认平台自己写过的三种形态（单行 VALUES、DO NOTHING、DO UPDATE SET），
 * 认不出来直接抛 {@link Unsupported} 并带上原文：宁可第一次调用就炸，也不静默走错。
 * {@code INSERT ... SELECT ... ON CONFLICT} 不在本类范围内，由业务侧显式实现。
 */
public final class UpsertStatement {

    /** 认不出的写法：必须在业务侧显式实现，不能猜。 */
    public static final class Unsupported extends IllegalStateException {
        public Unsupported(String message, String sql) {
            super(message + "；原文：" + snippet(sql));
        }
    }

    /** 一条可独立执行的 SQL 及其参数。 */
    public record SqlArgs(String sql, Object[] args) {
    }

    private static final Pattern CONFLICT = Pattern.compile("\\s+ON\\s+CONFLICT\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern HEAD = Pattern.compile(
            "^\\s*INSERT\\s+INTO\\s+([\\w.\"]+)\\s*\\(([^)]*)\\)\\s*VALUES\\s*\\((.*)\\)\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern TARGET = Pattern.compile("^\\s*\\(([^)]*)\\)\\s*(.*)$", Pattern.DOTALL);
    private static final Pattern DO = Pattern.compile("^\\s*DO\\s+(NOTHING|UPDATE)\\b(.*)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern RETURNING_TAIL = Pattern.compile("\\s+RETURNING\\s+([^;]+)\\s*;?\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EXCLUDED_REF = Pattern.compile("(?i)\\bEXCLUDED\\.([\\w\"]+)");
    /** SET 表达式里的记号：EXCLUDED.x 或裸占位符（通知批次 SQL 的阈值就是裸占位符）。 */
    private static final Pattern SET_TOKEN = Pattern.compile("(?i)\\bEXCLUDED\\.([\\w\"]+)|\\?");
    private static final Pattern BARE_PLACEHOLDER = Pattern.compile(
            "(?i)\\bEXCLUDED\\.[\\w\"]+|\\?");
    private static final Pattern SELECT_WORD = Pattern.compile("\\bSELECT\\b", Pattern.CASE_INSENSITIVE);

    private final String table;
    private final List<String> columns;
    private final List<String> values;
    private final List<List<Integer>> valueArgs;
    private final List<String> conflictColumns;
    private final boolean doNothing;
    private final List<SetItem> setItems;
    private final String returning;
    private final int valuePlaceholders;

    private record SetItem(String column, String expr) {
    }

    private UpsertStatement(String table, List<String> columns, List<String> values,
                            List<List<Integer>> valueArgs, List<String> conflictColumns,
                            boolean doNothing, List<SetItem> setItems, String returning,
                            int valuePlaceholders) {
        this.table = table;
        this.columns = columns;
        this.values = values;
        this.valueArgs = valueArgs;
        this.conflictColumns = conflictColumns;
        this.doNothing = doNothing;
        this.setItems = setItems;
        this.returning = returning;
        this.valuePlaceholders = valuePlaceholders;
    }

    public static boolean isUpsert(String sql) {
        return sql != null && CONFLICT.matcher(sql).find();
    }

    public static UpsertStatement parse(String sql) {
        Matcher cm = CONFLICT.matcher(sql);
        if (!cm.find()) {
            throw new Unsupported("不是 ON CONFLICT 语句", sql);
        }
        String head = sql.substring(0, cm.start());
        String rest = sql.substring(cm.end());
        if (SELECT_WORD.matcher(head).find()) {
            throw new Unsupported("INSERT ... SELECT 形态需业务侧显式实现", sql);
        }
        Matcher hm = HEAD.matcher(head);
        if (!hm.matches()) {
            throw new Unsupported("无法解析 INSERT 头", sql);
        }
        String table = hm.group(1).replace("\"", "");
        List<String> columns = splitSimple(hm.group(2));
        if (columns.isEmpty()) {
            throw new Unsupported("INSERT 列清单为空", sql);
        }
        String valuesPart = hm.group(3);
        if (valueGroupCount(head) > 1) {
            throw new Unsupported("多行 VALUES 需业务侧逐行处理", sql);
        }

        String returning = null;
        Matcher rm = RETURNING_TAIL.matcher(rest);
        if (rm.find()) {
            returning = rm.group(1).trim();
            rest = rest.substring(0, rm.start());
        }

        List<String> conflictColumns = new ArrayList<>();
        Matcher tm = TARGET.matcher(rest);
        if (tm.matches()) {
            conflictColumns = splitSimple(tm.group(1));
            rest = tm.group(2);
        }

        Matcher dm = DO.matcher(rest);
        if (!dm.matches()) {
            throw new Unsupported("无法解析 ON CONFLICT 动作", sql);
        }
        boolean doNothing = "NOTHING".equalsIgnoreCase(dm.group(1));
        List<SetItem> setItems = new ArrayList<>();
        if (!doNothing) {
            String setPart = dm.group(2).trim();
            if (!setPart.toUpperCase(Locale.ROOT).startsWith("SET")) {
                throw new Unsupported("DO UPDATE 缺少 SET", sql);
            }
            for (String clause : splitTopLevel(setPart.substring(3))) {
                int eq = clause.indexOf('=');
                if (eq < 0) {
                    throw new Unsupported("SET 子句缺少等号：" + clause, sql);
                }
                setItems.add(new SetItem(clause.substring(0, eq).trim().replace("\"", ""),
                        clause.substring(eq + 1).trim()));
            }
        }
        if (!doNothing && conflictColumns.isEmpty()) {
            throw new Unsupported("DO UPDATE 缺少冲突目标列", sql);
        }

        List<String> values = splitTopLevel(valuesPart);
        if (values.size() != columns.size()) {
            throw new Unsupported("列数(" + columns.size() + ")与值数(" + values.size() + ")不一致", sql);
        }
        List<List<Integer>> valueArgs = new ArrayList<>();
        int cursor = 0;
        for (String v : values) {
            List<Integer> idx = new ArrayList<>();
            for (int i = 0; i < v.length(); i++) {
                if (v.charAt(i) == '?') {
                    idx.add(cursor++);
                }
            }
            valueArgs.add(idx);
        }
        return new UpsertStatement(table, columns, values, valueArgs, conflictColumns,
                doNothing, setItems, returning, cursor);
    }

    public String table() {
        return table;
    }

    public List<String> conflictColumns() {
        return conflictColumns;
    }

    public boolean doNothing() {
        return doNothing;
    }

    public String returning() {
        return returning;
    }

    /** 原样插入（去掉 ON CONFLICT 子句），用于两步法的 INSERT 与 DO NOTHING。 */
    public SqlArgs insertStatement(Object[] all) {
        return insertStatement(all, true);
    }

    /** 只取 SQL 文本（参数由调用方按原顺序给），供"写后再查"使用。 */
    public SqlArgs insertStatement() {
        return insertStatement(true);
    }

    public SqlArgs insertStatement(boolean withReturning) {
        return new SqlArgs(insertSqlText() + (withReturning ? returningSuffix() : ""), new Object[0]);
    }

    public SqlArgs insertStatement(Object[] all, boolean withReturning) {
        List<Object> args = new ArrayList<>();
        for (List<Integer> idx : valueArgs) {
            for (Integer i : idx) {
                args.add(all[i]);
            }
        }
        return new SqlArgs(insertSqlText() + (withReturning ? returningSuffix() : ""), args.toArray());
    }

    /** 两步法的 UPDATE：SET 里把 EXCLUDED.x 换成插入值本身，WHERE 用手上的冲突键。 */
    public SqlArgs updateStatement(Object[] all) {
        return updateStatement(all, true);
    }

    public SqlArgs updateStatement(Object[] all, boolean withReturning) {
        List<Object> args = new ArrayList<>();
        StringBuilder sb = new StringBuilder("UPDATE ").append(table).append(" SET ");
        for (int i = 0; i < setItems.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            SetItem item = setItems.get(i);
            sb.append(item.column()).append(" = ").append(inline(item.expr(), all, args));
        }
        sb.append(" WHERE ").append(whereInline(all, args));
        return new SqlArgs(sb.append(withReturning ? returningSuffix() : "").toString(), args.toArray());
    }

    /** SET 表达式里除 EXCLUDED 之外的常量占位符个数（通知批次 SQL 的阈值就属于这种）。 */
    public int setPlaceholderCount() {
        int n = 0;
        for (SetItem item : setItems) {
            Matcher m = BARE_PLACEHOLDER.matcher(item.expr());
            while (m.find()) {
                n++;
            }
        }
        return n;
    }

    /** 只有 WHERE 的等值条件与参数，供 RETURNING 回查、冲突后再更新。 */
    public SqlArgs whereStatement(Object[] all) {
        List<Object> args = new ArrayList<>();
        return new SqlArgs(whereInline(all, args), args.toArray());
    }

    public String whereClause() {
        StringBuilder sb = new StringBuilder();
        for (String k : conflictColumns) {
            int idx = indexOfColumn(k);
            if (idx < 0) {
                throw new Unsupported("冲突列 " + k + " 不在插入列清单里", insertSqlText());
            }
            if (sb.length() > 0) {
                sb.append(" AND ");
            }
            sb.append(k).append(" = ").append(values.get(idx));
        }
        return sb.toString();
    }

    private String whereInline(Object[] all, List<Object> args) {
        StringBuilder sb = new StringBuilder();
        for (String k : conflictColumns) {
            int idx = indexOfColumn(k);
            if (idx < 0) {
                throw new Unsupported("冲突列 " + k + " 不在插入列清单里", insertSqlText());
            }
            if (sb.length() > 0) {
                sb.append(" AND ");
            }
            sb.append(k).append(" = ").append(values.get(idx));
            for (Integer ai : valueArgs.get(idx)) {
                args.add(all[ai]);
            }
        }
        return sb.toString();
    }

    /**
     * 表达式里的 EXCLUDED.x → 插入值文本，裸占位符按"VALUES 之后的第 n 个参数"取。
     * 通知批次的 SET 里有一个独立阈值参数，漏了会变成 6 个占位符只绑 5 个值。
     */
    private String inline(String expr, Object[] all, List<Object> args) {
        Matcher m = SET_TOKEN.matcher(expr);
        StringBuilder out = new StringBuilder();
        int last = 0;
        int bare = 0;
        while (m.find()) {
            out.append(expr, last, m.start());
            if (m.group(1) != null) {
                String col = m.group(1).replace("\"", "");
                int ci = indexOfColumn(col);
                if (ci < 0) {
                    throw new Unsupported("SET 表达式引用了插入列之外的 EXCLUDED 字段：" + col, insertSqlText());
                }
                out.append(values.get(ci));
                for (Integer ai : valueArgs.get(ci)) {
                    args.add(all[ai]);
                }
            } else {
                int pos = valuePlaceholders + bare++;
                if (pos >= all.length) {
                    throw new Unsupported("SET 表达式的参数缺失（期望第 " + (pos + 1) + " 个）", insertSqlText());
                }
                out.append('?');
                args.add(all[pos]);
            }
            last = m.end();
        }
        out.append(expr.substring(last));
        String result = out.toString();
        if (EXCLUDED_REF.matcher(result).find()) {
            throw new Unsupported("SET 表达式仍有未解析的 EXCLUDED 引用：" + expr, insertSqlText());
        }
        // UPDATE 语句里表名限定可以去掉
        return result.replaceAll("(?i)\\b" + Pattern.quote(table) + "\\.", "");
    }

    private int indexOfColumn(String name) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    private String insertSqlText() {
        return "INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES ("
                + String.join(", ", values) + ")";
    }

    private String returningSuffix() {
        return returning == null ? "" : " RETURNING " + returning;
    }

    // ------------------------------------------------------------------
    // 文本工具
    // ------------------------------------------------------------------
    private static List<String> splitSimple(String text) {
        List<String> out = new ArrayList<>();
        for (String s : text.split(",")) {
            String t = s.trim().replace("\"", "");
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    /** 按顶层逗号切分，跳过括号与单引号内部。 */
    static List<String> splitTopLevel(String text) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        boolean quote = false;
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quote) {
                cur.append(ch);
                if (ch == '\'') {
                    quote = false;
                }
                continue;
            }
            if (ch == '\'') {
                quote = true;
                cur.append(ch);
                continue;
            }
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
            } else if (ch == ',' && depth == 0) {
                out.add(cur.toString().trim());
                cur.setLength(0);
                continue;
            }
            cur.append(ch);
        }
        if (!cur.toString().isBlank()) {
            out.add(cur.toString().trim());
        }
        return out;
    }

    /** VALUES 后面顶层括号组数量：>1 表示多行插入。 */
    static int topLevelGroupCount(String text) {
        int depth = 0;
        int groups = 0;
        boolean quote = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quote) {
                if (ch == '\'') {
                    quote = false;
                }
                continue;
            }
            if (ch == '\'') {
                quote = true;
            } else if (ch == '(') {
                depth++;
                if (depth == 1) {
                    groups++;
                }
            } else if (ch == ')') {
                depth--;
            }
        }
        return groups;
    }

    /** 从 VALUES 关键字往后数括号组：多行插入会数出 2 个以上。 */
    static int valueGroupCount(String head) {
        int start = head.toUpperCase(Locale.ROOT).indexOf("VALUES");
        if (start < 0) {
            return 0;
        }
        return topLevelGroupCount(head.substring(start + "VALUES".length()));
    }

    private static String snippet(String sql) {
        if (sql == null) {
            return "";
        }
        String one = sql.replaceAll("\\s+", " ").trim();
        return one.length() > 160 ? one.substring(0, 160) + "…" : one;
    }

    /** 供测试断言用：SET 子句的列名清单。 */
    public List<String> setColumns() {
        List<String> out = new ArrayList<>();
        for (SetItem item : setItems) {
            out.add(item.column());
        }
        return out;
    }

    /** 供测试断言用：插入列 → 参数位置。 */
    public Map<String, List<Integer>> argumentIndexes() {
        Map<String, List<Integer>> out = new LinkedHashMap<>();
        for (int i = 0; i < columns.size(); i++) {
            out.put(columns.get(i), valueArgs.get(i));
        }
        return out;
    }
}