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
        String tbl = normalize(table);
        String cacheKey = (schema + "." + tbl).toLowerCase(Locale.ROOT);
        Map<String, List<String>> indexes = CACHE.get(cacheKey);
        if (indexes == null) {
            LoadResult loaded = load(con, schema, tbl);
            indexes = loaded.indexes();
            // 只有元数据查询成功才写缓存；瞬时故障不能把空 Map 永久留在进程里。
            if (loaded.ok()) {
                CACHE.putIfAbsent(cacheKey, indexes);
            }
        }
        String key = name.toLowerCase(Locale.ROOT);
        List<String> cols = indexes.get(key);
        if (cols == null) {
            // 按表查不到这个索引名有两种可能：up.table() 带了引号/schema 前缀让元数据查询落空，
            // 或者确实是别的表上的约束。按索引名反查一次归属表再定，查不到一律按"无法确认"。
            IndexOwner owner = loadIndexOwner(con, schema, name);
            if (owner == null) {
                return null;
            }
            if (!owner.table().equalsIgnoreCase(tbl)) {
                return Boolean.FALSE;
            }
            cols = owner.columns();
        }
        if (cols == null) {
            return null;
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

    /** 表名可能带引号或 schema 前缀，pg_class 里只认裸表名。 */
    private static String normalize(String table) {
        String t = table == null ? "" : table.trim().replace("\"", "");
        int dot = t.lastIndexOf('.');
        return dot >= 0 ? t.substring(dot + 1) : t;
    }

    private record IndexOwner(String table, List<String> columns) {
    }

    private record LoadResult(boolean ok, Map<String, List<String>> indexes) {
    }

    /**
     * 按索引名反查归属表与列。用于"按表名查不到这个索引"的兜底：
     * 现场报文里的约束名是权威的，表名可能被调用方加了引号或 schema 前缀。
     */
    private static IndexOwner loadIndexOwner(Connection con, String schema, String indexName) {
        String sql = "SELECT t.relname AS tbl, a.attname AS col"
                + " FROM pg_class i"
                + " JOIN pg_index ix ON ix.indexrelid = i.oid"
                + " JOIN pg_class t ON t.oid = ix.indrelid"
                + " JOIN pg_namespace n ON n.oid = t.relnamespace"
                + " JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = ANY(ix.indkey)"
                + " WHERE n.nspname = ? AND i.relname = ?"
                + " ORDER BY a.attnum";
        try (PreparedStatement ps = con.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, indexName);
            try (ResultSet rs = ps.executeQuery()) {
                String tbl = null;
                List<String> cols = new ArrayList<>();
                while (rs.next()) {
                    tbl = rs.getString("tbl");
                    cols.add(rs.getString("col").toLowerCase(Locale.ROOT));
                }
                return tbl == null ? null : new IndexOwner(tbl, cols);
            }
        } catch (SQLException ex) {
            log.debug("按索引名读取归属表失败，按未知处理：{}.{} {}", schema, indexName, ex.getMessage());
            return null;
        }
    }

    private static LoadResult load(Connection con, String schema, String table) {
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
            return new LoadResult(true, out);
        } catch (SQLException ex) {
            log.debug("读取唯一约束失败，按未知处理且不缓存：{}.{} {}", schema, table, ex.getMessage());
            return new LoadResult(false, Map.of());
        }
    }

    /** 测试用：清缓存。 */
    public static void clear() {
        CACHE.clear();
    }
}