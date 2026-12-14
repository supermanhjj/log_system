package com.nari.ruilog.common.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 唯一约束名 → (schema, 表, 列集合) 的映射，用于判断一次 23505 是不是我们预期的那个冲突。
 *
 * <p>不这么做的后果：表上有多个唯一键时，`ON CONFLICT (code) DO NOTHING` 会把别的唯一键冲突
 * 也一起吞掉，接口返回成功、数据其实没落。
 *
 * <p>三个约定：
 * <ul>
 *   <li>按 schema + 表 缓存，同名表在不同 schema 下不会串；</li>
 *   <li>SQLState 23505(唯一冲突) 之外的一律不认；</li>
 *   <li>元数据读不到时返回 {@code null}，调用方必须按"无法确认"处理，不得静默当成功。</li>
 * </ul>
 */
public final class UniqueConstraintIndex {

    private static final Logger log = LoggerFactory.getLogger(UniqueConstraintIndex.class);
    private static final Pattern PG_NAME = Pattern.compile("constraint\\s+\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern MYSQL_NAME = Pattern.compile("for key\\s+'([^']+)'", Pattern.CASE_INSENSITIVE);
    private static final Map<String, Map<String, List<String>>> CACHE = new ConcurrentHashMap<>();

    private UniqueConstraintIndex() {
    }

    /** 从异常里取约束名；取不到返回 null。 */
    public static String constraintName(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            String msg = t.getMessage();
            if (msg == null) {
                continue;
            }
            Matcher m = PG_NAME.matcher(msg);
            if (m.find()) {
                return m.group(1);
            }
            m = MYSQL_NAME.matcher(msg);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    public static boolean isUniqueViolation(SQLException ex) {
        if (ex == null) {
            return false;
        }
        if ("23505".equals(ex.getSQLState())) {
            return true;
        }
        // MySQL / MariaDB
        return ex.getErrorCode() == 1062;
    }

    /**
     * 判断这次唯一冲突是否命中给定冲突列。
     *
     * @param con  与写入同一个连接（保证看到同一个 schema）
     * @return {@code TRUE} 命中；{@code FALSE} 明确是别的约束；{@code null} 元数据不可读/无法确认
     */
    public static Boolean matches(Connection con, String table, List<String> conflictColumns,
                                  Throwable ex) {
        if (conflictColumns == null || conflictColumns.isEmpty()) {
            // ON CONFLICT DO NOTHING 不带目标：保留原生语义，任何唯一冲突都忽略
            return Boolean.TRUE;
        }
        String name = constraintName(ex);
        if (name == null) {
            return null;
        }
        String schema = currentSchema(con);
        if (schema == null) {
            return null;
        }
        Map<String, List<String>> indexes = CACHE.computeIfAbsent(
                (schema + "." + table).toLowerCase(Locale.ROOT), k -> load(con, schema, table));
        List<String> cols = indexes.get(name.toLowerCase(Locale.ROOT));
        if (cols == null) {
            // 元数据读到了但没这个名字 → 是别的表/别的约束；元数据为空 → 读不到，按未知
            return indexes.isEmpty() ? null : Boolean.FALSE;
        }
        List<String> want = new ArrayList<>();
        for (String c : conflictColumns) {
            want.add(c.toLowerCase(Locale.ROOT));
        }
        return new HashSet<>(cols).equals(new HashSet<>(want));
    }

    static String currentSchema(Connection con) {
        try (PreparedStatement ps = con.prepareStatement("SELECT current_schema()");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException ex) {
            log.debug("读取 current_schema 失败：{}", ex.getMessage());
            return null;
        }
    }

    private static Map<String, List<String>> load(Connection con, String schema, String table) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        String sql = "SELECT i.relname AS idx, a.attname AS col"
                + " FROM pg_class t"
                + " JOIN pg_namespace n ON n.oid = t.relnamespace"
                + " JOIN pg_index ix ON t.oid = ix.indrelid"
                + " JOIN pg_class i ON i.oid = ix.indexrelid"
                + " JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = ANY(ix.indkey)"
                + " WHERE n.nspname = ? AND t.relname = ? AND ix.indisunique"
                + " ORDER BY i.relname, a.attnum";
        try (PreparedStatement ps = con.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.computeIfAbsent(rs.getString("idx").toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                            .add(rs.getString("col").toLowerCase(Locale.ROOT));
                }
            }
        } catch (SQLException ex) {
            log.debug("读取唯一约束失败，按未知处理：{}.{} {}", schema, table, ex.getMessage());
        }
        return out;
    }

    /** 测试用：清缓存。 */
    public static void clear() {
        CACHE.clear();
    }
}