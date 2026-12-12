package com.nari.ruilog.common.db;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.SqlTypeValue;
import org.springframework.jdbc.core.StatementCreatorUtils;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

/**
 * 双方言 JdbcTemplate：PG 走原 SQL；MySQL 先经 {@link DbDialect} 改写。
 *
 * <p>只拦业务真正用到的 9 个入口（execute / update / query / queryForList /
 * queryForObject / queryForMap），调用方不需要改一行。{@code RETURNING} 在 MySQL 下
 * 拆成「先执行写，再按主键或 WHERE 条件回查」，对上层仍是同一条语句的返回结果。
 */
public class RuiLogJdbcTemplate extends JdbcTemplate {

    private static final Logger log = LoggerFactory.getLogger(RuiLogJdbcTemplate.class);
    private static final Pattern INSERT_COLUMNS = Pattern.compile(
            "INSERT(?:\\s+IGNORE)?\\s+INTO\\s+`?\\w+`?\\s*\\(([^)]+)\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DDL = Pattern.compile(
            "^\\s*(?:CREATE|ALTER|DROP|TRUNCATE|DO|COMMENT)\\b", Pattern.CASE_INSENSITIVE);

    /** 回查执行器：把「SELECT cols FROM table WHERE ...」交给具体的返回形态。 */
    @FunctionalInterface
    private interface Select<R> {
        R run(String sql, Object[] args);
    }

    public RuiLogJdbcTemplate(DataSource dataSource) {
        super(dataSource);
    }

    private void before(String sql) {
        DataSource ds = getDataSource();
        if (ds != null) {
            DbSchema.ensure(ds);
        }
    }

    // ------------------------------------------------------------------
    // execute
    // ------------------------------------------------------------------
    @Override
    public void execute(String sql) {
        if (DbDialect.isMysql()) {
            before(sql);
            if (DDL.matcher(sql).find()) {
                // MySQL 的建表统一由 DbSchema 的全量 schema 负责，这里不能执行 PG DDL
                log.debug("MySQL 模式跳过 PG DDL：{}", firstLine(sql));
                return;
            }
            DbDialect.Returning r = DbDialect.splitReturning(sql);
            if (r != null) {
                doReturning(r, new Object[0], (s, a) -> {
                    super.queryForList(s, a);
                    return null;
                });
                return;
            }
            super.execute(DbDialect.adapt(sql));
            return;
        }
        super.execute(sql);
    }

    // ------------------------------------------------------------------
    // update
    // ------------------------------------------------------------------
    @Override
    public int update(String sql) {
        return update(sql, new Object[0]);
    }

    @Override
    public int update(String sql, Object... args) {
        if (DbDialect.isMysql()) {
            before(sql);
            Object[] safe = args == null ? new Object[0] : args;
            DbDialect.Returning r = DbDialect.splitReturning(sql);
            if (r != null) {
                doReturning(r, safe, (s, a) -> {
                    super.queryForList(s, a);
                    return null;
                });
                return 1;
            }
        }
        return super.update(DbDialect.adapt(sql), args);
    }

    // ------------------------------------------------------------------
    // query
    // ------------------------------------------------------------------
    @Override
    public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
        Object[] safe = args == null ? new Object[0] : args;
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.query(s, rowMapper, a));
        }
        return super.query(DbDialect.adapt(sql), rowMapper, args);
    }

    @Override
    public <T> T query(String sql, ResultSetExtractor<T> rse, Object... args) {
        Object[] safe = args == null ? new Object[0] : args;
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.query(s, rse, a));
        }
        return super.query(DbDialect.adapt(sql), rse, args);
    }

    @Override
    public List<Map<String, Object>> queryForList(String sql) {
        return queryForList(sql, new Object[0]);
    }

    @Override
    public List<Map<String, Object>> queryForList(String sql, Object... args) {
        Object[] safe = args == null ? new Object[0] : args;
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.queryForList(s, a));
        }
        return super.queryForList(DbDialect.adapt(sql), args);
    }

    @Override
    public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
        Object[] safe = args == null ? new Object[0] : args;
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.queryForList(s, elementType, a));
        }
        return super.queryForList(DbDialect.adapt(sql), elementType, args);
    }

    @Override
    public <T> List<T> queryForList(String sql, Class<T> elementType) {
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, new Object[0], (s, a) -> super.queryForList(s, elementType));
        }
        return super.queryForList(DbDialect.adapt(sql), elementType);
    }

    @Override
    public <T> T queryForObject(String sql, Class<T> requiredType) {
        return queryForObject(sql, requiredType, new Object[0]);
    }

    @Override
    public <T> T queryForObject(String sql, RowMapper<T> rowMapper) {
        return queryForObject(sql, rowMapper, new Object[0]);
    }

    @Override
    public Map<String, Object> queryForMap(String sql) {
        return queryForMap(sql, new Object[0]);
    }

    @Override
    public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
        Object[] safe = args == null ? new Object[0] : args;
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.queryForObject(s, requiredType, a));
        }
        return super.queryForObject(DbDialect.adapt(sql), requiredType, args);
    }

    @Override
    public <T> T queryForObject(String sql, RowMapper<T> rowMapper, Object... args) {
        Object[] safe = args == null ? new Object[0] : args;
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.queryForObject(s, rowMapper, a));
        }
        return super.queryForObject(DbDialect.adapt(sql), rowMapper, args);
    }

    @Override
    public Map<String, Object> queryForMap(String sql, Object... args) {
        Object[] safe = args == null ? new Object[0] : args;
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.queryForMap(s, a));
        }
        return super.queryForMap(DbDialect.adapt(sql), args);
    }

    // ------------------------------------------------------------------
    // RETURNING：先写，再查
    // ------------------------------------------------------------------
    private DbDialect.Returning returning(String sql) {
        if (!DbDialect.isMysql()) {
            return null;
        }
        before(sql);
        return DbDialect.splitReturning(sql);
    }

    private <R> R doReturning(DbDialect.Returning r, Object[] args, Select<R> select) {
        String base = r.base();
        String head = DbDialect.head(base);
        String table = DbDialect.tableOf(base);
        if (table.isEmpty()) {
            throw new IllegalStateException("无法解析 RETURNING 目标表：" + firstLine(base));
        }
        String cols = r.cols();
        String selectCols = "*".equals(cols) ? "*" : cols;

        if ("INSERT".equals(head)) {
            Object key = insertAndKey(base, args);
            String where;
            Object[] selectArgs;
            if (key != null) {
                where = "id = ?";
                selectArgs = new Object[] {key};
            } else {
                Matcher m = INSERT_COLUMNS.matcher(base);
                if (!m.find() || args.length == 0) {
                    return select.run(selectSql(selectCols, table, "1=0"), new Object[0]);
                }
                List<String> insertCols = java.util.Arrays.stream(m.group(1).split(","))
                        .map(c -> c.trim().replace("`", "")).toList();
                // upsert 冲突回查：优先按 ON CONFLICT 的业务键，其次按首个插入列
                Matcher conflict = Pattern.compile("ON\\s+CONFLICT\\s*\\(([^)]*)\\)", Pattern.CASE_INSENSITIVE)
                        .matcher(base);
                List<String> keys = new java.util.ArrayList<>();
                if (conflict.find()) {
                    for (String c : conflict.group(1).split(",")) {
                        keys.add(c.trim().replace("`", ""));
                    }
                }
                if (keys.isEmpty() || !insertCols.containsAll(keys)) {
                    keys = List.of(insertCols.get(0));
                }
                StringBuilder cond = new StringBuilder();
                List<Object> keyArgs = new java.util.ArrayList<>();
                for (String k : keys) {
                    if (cond.length() > 0) {
                        cond.append(" AND ");
                    }
                    cond.append("`").append(k).append("` = ?");
                    keyArgs.add(args[insertCols.indexOf(k)]);
                }
                return select.run(selectSql(selectCols, table, cond.toString()),
                        keyArgs.toArray());
            }
            // MySQL 下 * 回查：id 列名各表统一，按 id 取一条
            return select.run(selectSql(selectCols, table, where), selectArgs);
        }

        if ("UPDATE".equals(head)) {
            String where = DbDialect.whereOf(base);
            if (where.isEmpty()) {
                throw new IllegalStateException("RETURNING 语句缺少 WHERE，拒绝全表改写：" + firstLine(base));
            }
            int n = DbDialect.placeholders(where);
            Object[] whereArgs = DbDialect.lastN(args, n);
            // 先写后查：PG 的 RETURNING 返回的是更新后的值
            super.update(DbDialect.adapt(base), args);
            return select.run(selectSql(selectCols, table, where), whereArgs);
        }

        if ("DELETE".equals(head)) {
            String where = DbDialect.whereOf(base);
            if (where.isEmpty()) {
                throw new IllegalStateException("RETURNING 语句缺少 WHERE，拒绝全表改写：" + firstLine(base));
            }
            int n = DbDialect.placeholders(where);
            Object[] whereArgs = DbDialect.lastN(args, n);
            // 删除前先取行，删完就查不到了
            R rows = select.run("SELECT " + selectCols + " FROM " + table + " WHERE " + where, whereArgs);
            super.update(DbDialect.adapt(base), args);
            return rows;
        }

        throw new IllegalStateException("不支持的 RETURNING 语句类型：" + head);
    }

    /** 回查语句同样要过方言改写：RETURNING 列表里可能出现 match 这类保留字列名。 */
    private static String selectSql(String cols, String table, String where) {
        return DbDialect.adapt("SELECT " + cols + " FROM " + table + " WHERE " + where);
    }

    /** 执行 INSERT 并返回自增主键；兼容 MySQL 的 GENERATED_KEY 与 PG 的 id 列名。 */
    private Object insertAndKey(String base, Object[] args) {
        KeyHolder holder = new GeneratedKeyHolder();
        try {
            super.update((PreparedStatementCreator) con -> {
                PreparedStatement ps = con.prepareStatement(DbDialect.adapt(base),
                        Statement.RETURN_GENERATED_KEYS);
                bind(ps, args);
                return ps;
            }, holder);
        } catch (DataAccessException ex) {
            throw ex;
        }
        try {
            if (holder.getKeyList().size() == 1) {
                for (Object v : holder.getKeyList().get(0).values()) {
                    if (v != null) {
                        return v;
                    }
                }
            } else if (!holder.getKeyList().isEmpty()) {
                return holder.getKeyList().get(0).values().stream().findFirst().orElse(null);
            }
        } catch (RuntimeException ex) {
            log.debug("读取自增主键失败，改用首个插入列回查：{}", ex.getMessage());
        }
        return null;
    }

    private static void bind(PreparedStatement ps, Object[] args) throws SQLException {
        if (args == null) {
            return;
        }
        for (int i = 0; i < args.length; i++) {
            StatementCreatorUtils.setParameterValue(ps, i + 1, SqlTypeValue.TYPE_UNKNOWN, null, args[i]);
        }
    }

    private static String firstLine(String sql) {
        if (sql == null) {
            return "";
        }
        int idx = sql.indexOf('\n');
        String one = idx < 0 ? sql : sql.substring(0, idx);
        return one.length() > 120 ? one.substring(0, 120) + "..." : one;
    }

    /** 供健康检查判断当前方言。 */
    public boolean mysql() {
        return DbDialect.isMysql();
    }
}
