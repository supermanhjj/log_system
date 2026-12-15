package com.nari.ruilog.common.db;

import java.sql.PreparedStatement;
import java.util.ArrayList;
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
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.dao.IncorrectResultSizeDataAccessException;
import org.springframework.jdbc.core.ColumnMapRowMapper;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
    private static final Pattern INDEX_NAME = Pattern.compile(
            "CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+(?:CONCURRENTLY\\s+)?IF\\s+NOT\\s+EXISTS\\s+([\\w.\"]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INDEX_DEF = Pattern.compile(
            "CREATE\\s+(UNIQUE\\s+)?INDEX\\s+(?:CONCURRENTLY\\s+)?(?:IF\\s+NOT\\s+EXISTS\\s+)?([\\w\".]+)"
                    + "\\s+ON\\s+([\\w\".]+)\\s*\\(([^)]*)\\)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ALTER_ADD_COLUMN = Pattern.compile(
            "ALTER\\s+TABLE\\s+(?:ONLY\\s+)?([\\w.\"]+)\\s+ADD\\s+COLUMN\\s+IF\\s+NOT\\s+EXISTS\\s+([\\w\"]+)",
            Pattern.CASE_INSENSITIVE);
    /** "RUIL" 的十进制哈希，全局固定一个键即可。 */
    private static final long DDL_LOCK_KEY = 0x5255494CL;

    /** MySQL RETURNING 拆分用：把「先写后查」的 SELECT 交给具体返回形态。 */
    @FunctionalInterface
    private interface Select<R> {
        R run(String sql, Object[] args);
    }

    /** 在同一个物理连接上读行：空结果是 []，不是异常。 */
    @FunctionalInterface
    private interface ConnRowsReader {
        List<?> read(java.sql.Connection con, String sql, Object[] args) throws SQLException;
    }

    /** 冲突恢复后的重试动作，允许抛 SQLException。 */
    @FunctionalInterface
    private interface Retry<T> {
        T get() throws SQLException;
    }

    /** 在同一个物理连接上执行事务体。 */
    @FunctionalInterface
    private interface ConnWork<T> {
        T run(java.sql.Connection con) throws SQLException;
    }

    public RuiLogJdbcTemplate(DataSource dataSource) {
        super(dataSource);
    }

    private void before(String sql) {
        DataSource ds = getDataSource();
        if (ds != null) {
            DbCapabilities.ensure(ds);
            DbSchema.ensure(ds);
        }
    }

    /** GaussDB 且原生不支持 ON CONFLICT 时，需要在本层拆解执行。 */
    private boolean needsUpsertRewrite(String sql) {
        return DbDialect.dialectType() == DbDialectType.GAUSSDB
                && UpsertStatement.isUpsert(sql)
                && DbCapabilities.upsertPath() != DbCapabilities.UpsertPath.NATIVE;
    }

    // ------------------------------------------------------------------
    // UPSERT：事务化两步法
    // ------------------------------------------------------------------

    /** 写路径（无 RETURNING）。DO NOTHING 直接 INSERT，DO UPDATE 先 UPDATE 再 INSERT。 */
    private int upsertUpdate(String sql, Object[] args) {
        if (DbCapabilities.upsertPath() == DbCapabilities.UpsertPath.DUPLICATE) {
            return super.update(DbDialect.toDuplicateKey(sql), args);
        }
        if (DbCapabilities.upsertPath() == DbCapabilities.UpsertPath.NATIVE) {
            // 原生 PG：保持单语句 ON CONFLICT，语义与以前完全一致
            return super.update(DbDialect.adapt(sql), args);
        }
        UpsertStatement up = UpsertStatement.parse(sql);
        Integer affected = withTransaction(con -> {
            if (!up.doNothing()) {
                int n = exec(con, adapt(up.updateStatement(args, false)));
                if (n > 0) {
                    return n;
                }
            }
            java.sql.Savepoint sp = con.setSavepoint();
            try {
                return exec(con, adapt(up.insertStatement(args, false)));
            } catch (SQLException dup) {
                return recoverFromConflict(con, sp, up, args, dup, () -> {
                    // 并发下别人先插进去了：必须真的重试 UPDATE 并核对行数，
                    // 否则「UPDATE 未命中 → INSERT 撞键」会把本次更新静默丢掉
                    int retried = exec(con, adapt(up.updateStatement(args, false)));
                    if (retried != 1) {
                        throw conflictRetryFailure(dup, retried);
                    }
                    return 1;
                });
            }
        });
        // DO NOTHING 撞冲突时语义是"成功但没写"，计数按 0；null 不能直接拆箱
        return affected == null ? 0 : affected;
    }

    /** 带 RETURNING 的路径：UPDATE…RETURNING → INSERT…RETURNING → 冲突后再 UPDATE。 */
    private List<?> upsertRows(String sql, Object[] args, ConnRowsReader reader) {
        if (DbCapabilities.upsertPath() == DbCapabilities.UpsertPath.DUPLICATE) {
            return withTransaction(con -> reader.read(con, DbDialect.toDuplicateKey(sql), args));
        }
        UpsertStatement up = UpsertStatement.parse(sql);
        if (up.doNothing()) {
            throw new IllegalStateException("DO NOTHING 的 UPSERT 不应带 RETURNING：" + up.table());
        }
        if (DbCapabilities.upsertPath() == DbCapabilities.UpsertPath.NATIVE) {
            String nativeSql = DbDialect.adapt(sql);
            return withTransaction(con -> reader.read(con, nativeSql, args));
        }
        return withTransaction(con -> {
            if (!DbCapabilities.returningUsable()) {
                return writeThenLookup(con, up, args, reader);
            }
            UpsertStatement.SqlArgs upd = adapt(up.updateStatement(args));
            List<?> rows = reader.read(con, upd.sql(), upd.args());
            if (!rows.isEmpty()) {
                return rows;
            }
            java.sql.Savepoint sp = con.setSavepoint();
            try {
                UpsertStatement.SqlArgs ins = adapt(up.insertStatement(args));
                return reader.read(con, ins.sql(), ins.args());
            } catch (SQLException dup) {
                return recoverFromConflict(con, sp, up, args, dup, () -> {
                    UpsertStatement.SqlArgs retry = adapt(up.updateStatement(args));
                    List<?> retried = reader.read(con, retry.sql(), retry.args());
                    if (retried.isEmpty()) {
                        throw conflictRetryFailure(dup, 0);
                    }
                    return retried;
                });
            }
        });
    }

    /**
     * 冲突恢复：回滚到保存点，确认撞的是目标约束，再按语义重试。
     *
     * <p>约束归属无法确认时一律抛出——宁可报错，也不能把别的唯一键冲突吞成"成功"。
     */
    private <T> T recoverFromConflict(java.sql.Connection con, java.sql.Savepoint sp,
                                      UpsertStatement up, Object[] args, SQLException dup,
                                      Retry<T> retry) throws SQLException {
        if (!UniqueConstraintIndex.isUniqueViolation(dup)) {
            throw dup;
        }
        con.rollback(sp);
        Boolean hit = UniqueConstraintIndex.matches(con, up.table(), up.conflictColumns(), dup);
        if (Boolean.FALSE.equals(hit)) {
            throw dup;
        }
        if (hit == null) {
            if (up.doNothing()) {
                // DO NOTHING 的语义就是"撞冲突就跳过"：约束归属确认不了时跳过写入是安全的，
                // 不丢更新，只是本次没插入。现场 data_sources 的种子插入正是这种情况。
                log.warn("UPSERT 冲突的约束归属无法确认，按 DO NOTHING 跳过：table={}，约束={}，原因：{}",
                        up.table(), UniqueConstraintIndex.constraintName(dup), dup.getMessage());
                return null;
            }
            if (!up.conflictColumns().isEmpty()) {
                throw new SQLException("唯一冲突的约束归属无法确认，拒绝静默成功：table=" + up.table()
                        + "，原因：" + dup.getMessage(), dup.getSQLState(), dup.getErrorCode(), dup);
            }
        }
        if (up.doNothing()) {
            log.debug("UPSERT 命中已存在记录，按 DO NOTHING 跳过：table={}", up.table());
            return null;
        }
        return retry.get();
    }

    private static SQLException conflictRetryFailure(SQLException dup, int rows) {
        return new SQLException("唯一冲突恢复后重试 UPDATE 影响 " + rows + " 行（期望 1 行），"
                + "拒绝静默丢失更新：table 冲突键在并发下被改动", dup.getSQLState(), dup.getErrorCode(), dup);
    }

    /**
     * RETURNING 不可用时：更新 → 保存点插入 → 冲突恢复（重试更新并核对行数）→ 同事务回查。
     * 没有回查就返回会让调用方拿到竞争方的数据当成本次结果。
     */
    private List<?> writeThenLookup(java.sql.Connection con, UpsertStatement up, Object[] args,
                                    ConnRowsReader reader) throws SQLException {
        int n = exec(con, adapt(up.updateStatement(args, false)));
        if (n == 0) {
            java.sql.Savepoint sp = con.setSavepoint();
            try {
                exec(con, adapt(up.insertStatement(args, false)));
            } catch (SQLException dup) {
                recoverFromConflict(con, sp, up, args, dup, () -> {
                    int retried = exec(con, adapt(up.updateStatement(args, false)));
                    if (retried != 1) {
                        throw conflictRetryFailure(dup, retried);
                    }
                    return retried;
                });
            }
        }
        UpsertStatement.SqlArgs where = up.whereStatement(args);
        return reader.read(con, "SELECT " + up.returning() + " FROM " + up.table()
                + " WHERE " + where.sql(), where.args());
    }

    /** 生成 SQL 也要过一遍方言改写：JSON 降级时 ::jsonb 要剥掉。 */
    private static UpsertStatement.SqlArgs adapt(UpsertStatement.SqlArgs sqlArgs) {
        return new UpsertStatement.SqlArgs(DbDialect.adapt(sqlArgs.sql()), sqlArgs.args());
    }

    /**
     * 同一物理连接 + 显式事务：无外层事务时自己开、自己提交；有外层事务时挂保存点。
     * 这样唯一冲突回滚后事务还能继续，不会把外层事务打成 aborted。
     */
    private <T> T withTransaction(ConnWork<T> work) {
        DataSource ds = getDataSource();
        boolean ambient = TransactionSynchronizationManager.isActualTransactionActive();
        boolean own = !ambient;
        java.sql.Connection con = null;
        java.sql.Savepoint entry = null;
        try {
            con = own ? ds.getConnection() : DataSourceUtils.getConnection(ds);
            if (own) {
                con.setAutoCommit(false);
            } else {
                // 外层事务：入口设保存点，失败只回滚本段，不把外层事务打成 aborted
                entry = con.setSavepoint();
            }
            T result = work.run(con);
            if (own) {
                con.commit();
            }
            return result;
        } catch (SQLException ex) {
            rollback(con, own, entry);
            throw translateException("upsert", null, ex);
        } catch (RuntimeException ex) {
            rollback(con, own, entry);
            throw ex;
        } finally {
            if (con != null) {
                if (own) {
                    try {
                        con.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        // 归还连接前尽力恢复
                    }
                    try {
                        con.close();
                    } catch (SQLException ignored) {
                        // 关闭失败不影响结果
                    }
                } else {
                    DataSourceUtils.releaseConnection(con, ds);
                }
            }
        }
    }

    private static void rollback(java.sql.Connection con, boolean own, java.sql.Savepoint entry) {
        if (con == null) {
            return;
        }
        try {
            if (own) {
                con.rollback();
            } else if (entry != null) {
                con.rollback(entry);
            }
        } catch (SQLException ignored) {
            // 连接已坏时回滚失败无需再抛
        }
    }

    private static int exec(java.sql.Connection con, String sql, Object[] args) throws SQLException {
        try (java.sql.PreparedStatement ps = con.prepareStatement(sql)) {
            bindArgs(ps, args);
            return ps.executeUpdate();
        }
    }

    private static int exec(java.sql.Connection con, UpsertStatement.SqlArgs sqlArgs) throws SQLException {
        return exec(con, sqlArgs.sql(), sqlArgs.args());
    }

    private static void bindArgs(java.sql.PreparedStatement ps, Object[] args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            StatementCreatorUtils.setParameterValue(ps, i + 1, SqlTypeValue.TYPE_UNKNOWN, args[i]);
        }
    }

    private static List<Map<String, Object>> queryMaps(java.sql.Connection con, String sql,
                                                       Object[] args) throws SQLException {
        try (java.sql.PreparedStatement ps = con.prepareStatement(sql)) {
            bindArgs(ps, args);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                ColumnMapRowMapper mapper = new ColumnMapRowMapper();
                List<Map<String, Object>> out = new ArrayList<>();
                int row = 0;
                while (rs.next()) {
                    out.add(mapper.mapRow(rs, row++));
                }
                return out;
            }
        }
    }

    private static <T> List<T> queryEach(java.sql.Connection con, String sql, Object[] args,
                                         RowMapper<T> mapper) throws SQLException {
        try (java.sql.PreparedStatement ps = con.prepareStatement(sql)) {
            bindArgs(ps, args);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                List<T> out = new ArrayList<>();
                int row = 0;
                while (rs.next()) {
                    out.add(mapper.mapRow(rs, row++));
                }
                return out;
            }
        }
    }

    private static <T> List<T> queryScalars(java.sql.Connection con, String sql, Object[] args,
                                            Class<T> type) throws SQLException {
        try (java.sql.PreparedStatement ps = con.prepareStatement(sql)) {
            bindArgs(ps, args);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                List<T> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(convert(rs.getObject(1), type));
                }
                return out;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T convert(Object value, Class<T> type) {
        if (value == null) {
            return null;
        }
        if (type.isInstance(value)) {
            return (T) value;
        }
        if (type == Long.class && value instanceof Number n) {
            return (T) Long.valueOf(n.longValue());
        }
        if (type == Integer.class && value instanceof Number n) {
            return (T) Integer.valueOf(n.intValue());
        }
        if (type == String.class) {
            return (T) String.valueOf(value);
        }
        if (type == Boolean.class && value instanceof Number n) {
            return (T) Boolean.valueOf(n.intValue() != 0);
        }
        return (T) value;
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object value) {
        return (T) value;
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
        if (needsUpsertRewrite(sql)) {
            before(sql);
            upsertUpdate(sql, new Object[0]);
            return;
        }
        if (INDEX_DEF.matcher(sql).find()) {
            executeIndexDdl(sql);
            return;
        }
        if (DDL.matcher(sql).find()) {
            executeDdl(sql);
            return;
        }
        super.execute(sql);
    }

    /**
     * 建索引：INDEX_MODE=auto 时按能力自检走。
     *
     * <p>不支持 {@code IF NOT EXISTS} 的内核换成「先比对 pg_get_indexdef，再建不带 IF NOT EXISTS 的语句」——
     * 只比名字不够：同名索引可能是别的列或非唯一，那等于没建对。
     */
    private void executeIndexDdl(String sql) {
        if (DbCapabilities.indexIfNotExistsUsable()) {
            executeDdl(sql);
            return;
        }
        String relaxed = sql.replaceFirst("(?i)IF\\s+NOT\\s+EXISTS\\s+", "");
        DataSource ds = getDataSource();
        if (ds == null) {
            try {
                super.execute(relaxed);
            } catch (org.springframework.dao.DataAccessException ex) {
                log.debug("索引可能已存在，忽略：{}", firstLine(relaxed));
            }
            return;
        }
        try (java.sql.Connection con = ds.getConnection()) {
            if (indexMatchesDefinition(con, sql)) {
                log.debug("索引定义已存在且一致，跳过：{}", firstLine(sql));
                return;
            }
            String existing = indexDefinitionOfSql(con, sql);
            if (existing != null) {
                // 同名但定义不同：数据库里已经有这个索引名，再建只会撞重复对象。
                // 既不报错也不重建的话，查询就会在缺索引的情况下跑，必须让问题显性化。
                throw new IllegalStateException("索引同名但定义不一致，拒绝当成已建好："
                        + firstLine(sql) + "，库里现有定义：" + existing);
            }
            try (Statement st = con.createStatement()) {
                st.execute(relaxed);
            } catch (SQLException ex) {
                if (isDuplicateObject(ex)) {
                    // 并发下别人刚建好：只有定义一致才算完成
                    if (indexMatchesDefinition(con, sql)) {
                        return;
                    }
                    throw new IllegalStateException("并发建索引后定义不一致：" + firstLine(sql)
                            + "，库里现有定义：" + indexDefinitionOfSql(con, sql), ex);
                }
                throw ex;
            }
        } catch (SQLException ex) {
            if (isSyntaxError(ex)) {
                // 极老的库连不带 IF NOT EXISTS 的也一样报语法错，只能记日志不阻断启动
                log.warn("建索引语句不被内核接受，已跳过（{}）：{}", firstLine(sql), ex.getMessage());
                return;
            }
            throw translateException("execute", sql, ex);
        }
    }

    /** 同名索引是否已有相同定义（目标表、列、唯一性都要对得上）。 */
    private static boolean indexMatchesDefinition(java.sql.Connection con, String sql) {
        Matcher m = INDEX_DEF.matcher(sql);
        if (!m.find()) {
            return false;
        }
        boolean wantUnique = m.group(1) != null;
        String name = m.group(2).replace("\"", "");
        String wantTable = m.group(3).replace("\"", "").replace("`", "");
        String wantCols = normalizeColumns(m.group(4));
        String def = indexDefinition(con, name);
        if (def == null) {
            return false;
        }
        String lower = def.toLowerCase(java.util.Locale.ROOT);
        boolean unique = lower.contains("unique index") || lower.contains("unique constraint");
        // 表名要一起比：不同表上起同名索引时，只看列名会误判成"已建好"
        String plainTable = wantTable.contains(".")
                ? wantTable.substring(wantTable.lastIndexOf('.') + 1) : wantTable;
        String token = plainTable.toLowerCase(java.util.Locale.ROOT);
        // pg_get_indexdef 输出带 schema（ON public.t USING btree ...），也可能只有表名
        boolean tableOk = lower.contains(" on " + token + " ")
                || lower.contains(" on " + token + " using ")
                || lower.matches(".*\\bon\\s+[\\w\"]*\\." + java.util.regex.Pattern.quote(token) + "\\s.*");
        return unique == wantUnique && tableOk && lower.contains("(" + wantCols + ")");
    }

    private static String indexDefinitionOfSql(java.sql.Connection con, String sql) {
        Matcher m = INDEX_DEF.matcher(sql);
        if (!m.find()) {
            return null;
        }
        return indexDefinition(con, m.group(2).replace("\"", "").replace("`", ""));
    }

    /** 读取当前 schema 下同名索引的定义；不存在或元数据不可读都返回 null。 */
    private static String indexDefinition(java.sql.Connection con, String name) {
        try (PreparedStatement ps = con.prepareStatement(
                "SELECT pg_get_indexdef(i.indexrelid) FROM pg_index i"
                        + " JOIN pg_class c ON c.oid = i.indexrelid"
                        + " JOIN pg_namespace n ON n.oid = c.relnamespace"
                        + " WHERE c.relname = ? AND n.nspname = current_schema()")) {
            ps.setString(1, name);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException ex) {
            log.debug("读取索引定义失败 {}：{}", name, ex.getMessage());
            return null;
        }
    }

    private static String normalizeColumns(String cols) {
        return cols.toLowerCase(java.util.Locale.ROOT)
                .replace("\"", "").replace("`", "")
                .replaceAll("\\s+", "")
                .replaceAll("\\basc\\b", "");
    }

    /**
     * 启动期 DDL 统一走这里，解决两件事：
     * <ol>
     *   <li>多副本同时启动：用 pg_advisory_lock 串行化，避免 pg_type 唯一键冲突</li>
     *   <li>老内核没有 {@code IF NOT EXISTS}：撞语法错误后退回"先查存在再建"</li>
     * </ol>
     */
    private void executeDdl(String sql) {
        DataSource ds = getDataSource();
        if (ds == null || DbDialect.dialectType() != DbDialectType.GAUSSDB) {
            // 原生 PG 保持原有执行路径，不多借连接
            super.execute(DbDialect.adapt(sql));
            return;
        }
        DbCapabilities.ensure(ds);
        try (java.sql.Connection con = ds.getConnection()) {
            boolean locked = advisoryLock(con);
            try {
                runDdl(con, sql);
            } finally {
                if (locked) {
                    advisoryUnlock(con);
                }
            }
        } catch (SQLException ex) {
            throw translateException("execute", sql, ex);
        }
    }

    private void runDdl(java.sql.Connection con, String sql) throws SQLException {
        try (Statement st = con.createStatement()) {
            st.execute(sql);
            return;
        } catch (SQLException ex) {
            if (isDuplicateObject(ex)) {
                return;
            }
            if (!isSyntaxError(ex)) {
                throw ex;
            }
            String relaxed = sql.replaceFirst("(?i)IF\\s+NOT\\s+EXISTS\\s+", "");
            if (relaxed.equals(sql)) {
                throw ex;
            }
            if (objectExists(con, sql)) {
                log.debug("DDL 目标已存在，跳过：{}", firstLine(sql));
                return;
            }
            try (Statement st = con.createStatement()) {
                st.execute(relaxed);
            } catch (SQLException ex2) {
                if (!isDuplicateObject(ex2)) {
                    throw ex2;
                }
            }
        }
    }

    /** 42P07 表/索引重复、42701 列重复、42710 对象重复。 */
    private static boolean isDuplicateObject(SQLException ex) {
        String state = ex.getSQLState();
        return "42P07".equals(state) || "42701".equals(state) || "42710".equals(state)
                || "42P06".equals(state);
    }

    private static boolean isSyntaxError(SQLException ex) {
        String state = ex.getSQLState();
        return "42601".equals(state) || "0A000".equals(state);
    }

    private static boolean objectExists(java.sql.Connection con, String sql) {
        String index = group(sql, INDEX_NAME);
        if (index != null) {
            return exists(con, "SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                    + " WHERE c.relname = ? AND n.nspname = current_schema()", index);
        }
        String[] column = columnRef(sql);
        if (column != null) {
            return exists(con, "SELECT 1 FROM information_schema.columns"
                    + " WHERE table_schema = current_schema() AND table_name = ? AND column_name = ?",
                    column[0], column[1]);
        }
        return false;
    }

    private static String[] columnRef(String sql) {
        Matcher m = ALTER_ADD_COLUMN.matcher(sql);
        if (!m.find()) {
            return null;
        }
        return new String[] { m.group(1).replace("\"", ""), m.group(2).replace("\"", "") };
    }

    private static boolean exists(java.sql.Connection con, String sql, String... args) {
        try (PreparedStatement ps = con.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setString(i + 1, args[i]);
            }
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException ex) {
            log.debug("存在性检查失败，按不存在处理：{}", ex.getMessage());
            return false;
        }
    }

    private static String group(String sql, Pattern p) {
        Matcher m = p.matcher(sql);
        return m.find() ? m.group(1).replace("\"", "") : null;
    }

    private boolean advisoryLock(java.sql.Connection con) {
        try (PreparedStatement ps = con.prepareStatement("SELECT pg_advisory_lock(?)")) {
            ps.setLong(1, DDL_LOCK_KEY);
            ps.execute();
            return true;
        } catch (SQLException ex) {
            log.debug("advisory lock 不可用，DDL 不加互斥：{}", ex.getMessage());
            return false;
        }
    }

    private void advisoryUnlock(java.sql.Connection con) {
        try (PreparedStatement ps = con.prepareStatement("SELECT pg_advisory_unlock(?)")) {
            ps.setLong(1, DDL_LOCK_KEY);
            ps.execute();
        } catch (SQLException ex) {
            log.debug("advisory unlock 失败：{}", ex.getMessage());
        }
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
        if (DbDialect.isMysql() && DDL.matcher(sql).find()) {
            // MySQL 的建表统一由 DbSchema 的全量 schema 负责，这里不能执行 PG DDL
            log.debug("MySQL 模式跳过 PG DDL：{}", firstLine(sql));
            return 0;
        }
        if (needsUpsertRewrite(sql)) {
            before(sql);
            return upsertUpdate(sql, args == null ? new Object[0] : args);
        }
        if (INDEX_DEF.matcher(sql).find()) {
            // 建索引不能走 executeDdl：同名异义要报错，不能当成"已存在"放过
            executeIndexDdl(sql);
            return 0;
        }
        if (DDL.matcher(sql).find()) {
            // 有些启动代码用 update/exec 执行建表，统一收口到 executeDdl
            executeDdl(sql);
            return 0;
        }
        return super.update(DbDialect.adapt(sql), args);
    }

    // ------------------------------------------------------------------
    // query
    // ------------------------------------------------------------------
    @Override
    public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
        Object[] safe = args == null ? new Object[0] : args;
        if (needsUpsertRewrite(sql)) {
            before(sql);
            return cast(upsertRows(sql, safe, (con, s, a) -> queryEach(con, s, a, rowMapper)));
        }
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.query(s, rowMapper, a));
        }
        return super.query(DbDialect.adapt(sql), rowMapper, args);
    }

    @Override
    public <T> T query(String sql, ResultSetExtractor<T> rse, Object... args) {
        Object[] safe = args == null ? new Object[0] : args;
        if (needsUpsertRewrite(sql)) {
            throw new IllegalStateException("两步法 UPSERT 不支持 ResultSetExtractor 取值，请改用 queryForList/queryForObject："
                    + firstLine(sql));
        }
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
        if (needsUpsertRewrite(sql)) {
            before(sql);
            return cast(upsertRows(sql, safe, RuiLogJdbcTemplate::queryMaps));
        }
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.queryForList(s, a));
        }
        return super.queryForList(DbDialect.adapt(sql), args);
    }

    @Override
    public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
        Object[] safe = args == null ? new Object[0] : args;
        if (needsUpsertRewrite(sql)) {
            before(sql);
            return cast(upsertRows(sql, safe, (con, s, a) -> queryScalars(con, s, a, elementType)));
        }
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.queryForList(s, elementType, a));
        }
        return super.queryForList(DbDialect.adapt(sql), elementType, args);
    }

    @Override
    public <T> List<T> queryForList(String sql, Class<T> elementType) {
        return queryForList(sql, elementType, new Object[0]);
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
        if (needsUpsertRewrite(sql)) {
            before(sql);
            List<?> rows = upsertRows(sql, safe, (con, s, a) -> queryScalars(con, s, a, requiredType));
            return single(rows, requiredType);
        }
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.queryForObject(s, requiredType, a));
        }
        return super.queryForObject(DbDialect.adapt(sql), requiredType, args);
    }

    @Override
    public <T> T queryForObject(String sql, RowMapper<T> rowMapper, Object... args) {
        Object[] safe = args == null ? new Object[0] : args;
        if (needsUpsertRewrite(sql)) {
            before(sql);
            List<?> rows = upsertRows(sql, safe, (con, s, a) -> queryEach(con, s, a, rowMapper));
            return single(rows, null);
        }
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.queryForObject(s, rowMapper, a));
        }
        return super.queryForObject(DbDialect.adapt(sql), rowMapper, args);
    }

    @Override
    public Map<String, Object> queryForMap(String sql, Object... args) {
        Object[] safe = args == null ? new Object[0] : args;
        if (needsUpsertRewrite(sql)) {
            before(sql);
            List<?> rows = upsertRows(sql, safe, RuiLogJdbcTemplate::queryMaps);
            return single(rows, Map.class);
        }
        DbDialect.Returning r = returning(sql);
        if (r != null) {
            return doReturning(r, safe, (s, a) -> super.queryForMap(s, a));
        }
        return super.queryForMap(DbDialect.adapt(sql), args);
    }

    /** 与 Spring 语义对齐：0 行抛空结果，多行抛结果超量。 */
    private static <T> T single(List<?> rows, Class<T> type) {
        if (rows.isEmpty()) {
            throw new EmptyResultDataAccessException(1);
        }
        if (rows.size() > 1) {
            throw new IncorrectResultSizeDataAccessException(1, rows.size());
        }
        return cast(rows.get(0));
    }

    // ------------------------------------------------------------------
    // RETURNING：先写，再查
    // ------------------------------------------------------------------
    private DbDialect.Returning returning(String sql) {
        if (!DbDialect.isMysql()) {
            // GaussDB 上 RETURNING 不支持或能力未知时，普通 INSERT/UPDATE/DELETE RETURNING
            // 同样不能直接下发，统一改成"先写后查"
            if (!DbCapabilities.returningUsable() && DbDialect.dialectType() == DbDialectType.GAUSSDB) {
                before(sql);
                return DbDialect.splitReturning(sql);
            }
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
                    cond.append(quote(k)).append(" = ?");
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

    /** 标识符引用按方言走：MySQL 用反引号，PG/GaussDB 用双引号。 */
    private static String quote(String ident) {
        return DbDialect.isMysql() ? "`" + ident + "`" : "\"" + ident + "\"";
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

    /**
     * 供业务侧把「读—改—删」拢成同一事务：内部用 DataSourceTransactionManager 绑定线程连接，
     * 期间所有模板调用都会复用这条连接。
     */
    public <T> T inTransaction(java.util.function.Supplier<T> work) {
        org.springframework.transaction.support.TransactionTemplate tx =
                new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(getDataSource()));
        T result = tx.execute(status -> work.get());
        return result;
    }

    /** 供健康检查判断当前方言。 */
    public boolean mysql() {
        return DbDialect.isMysql();
    }
}
