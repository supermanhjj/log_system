package com.nari.ruilog.common.db;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MySQL 首次启动建表。
 *
 * <p>PG 侧各服务自带 {@code CREATE TABLE IF NOT EXISTS}，MySQL 侧不能照搬（SERIAL/JSONB/
 * TIMESTAMPTZ 不通用），改为执行一份全量 schema；建表前用 {@code GET_LOCK} 串行化，
 * 避免 9 个 Pod 同时起来重复 DDL。
 */
public final class DbSchema {

    private static final Logger log = LoggerFactory.getLogger(DbSchema.class);
    private static final String LOCK_NAME = "ruilog_schema_mysql";
    private static final String RESOURCE = "/db/ruilog_schema_mysql.sql";
    /** 存量库增量迁移：可反复执行，重复列/索引错误按已迁移处理。 */
    private static final String MIGRATION = "/db/ruilog_migration_mysql.sql";

    private static volatile boolean ready;

    private DbSchema() {
    }

    public static void ensure(DataSource dataSource) {
        if (ready || dataSource == null || !DbDialect.isMysql()) {
            return;
        }
        synchronized (DbSchema.class) {
            if (ready) {
                return;
            }
            long started = System.currentTimeMillis();
            try (Connection conn = dataSource.getConnection()) {
                boolean locked = false;
                try (Statement st = conn.createStatement()) {
                    try (ResultSet rs = st.executeQuery("SELECT GET_LOCK('" + LOCK_NAME + "', 60)")) {
                        locked = rs.next() && rs.getInt(1) == 1;
                    }
                    if (!locked) {
                        throw new SQLException("获取 MySQL schema 建表锁超时（" + LOCK_NAME + "）");
                    }
                    for (String stmt : statements(RESOURCE)) {
                        try (Statement ddl = conn.createStatement()) {
                            ddl.execute(stmt);
                        }
                    }
                    applyMigration(conn);
                } finally {
                    if (locked) {
                        try (Statement st = conn.createStatement()) {
                            st.executeQuery("SELECT RELEASE_LOCK('" + LOCK_NAME + "')").close();
                        } catch (SQLException ignored) {
                            // 连接关闭时锁自动释放，这里失败不影响启动
                        }
                    }
                }
                ready = true;
                log.info("MySQL schema 就绪：{} 条语句，耗时 {} ms", statements(RESOURCE).size(),
                        System.currentTimeMillis() - started);
            } catch (SQLException | IOException ex) {
                throw new IllegalStateException("MySQL schema 初始化失败：" + ex.getMessage(), ex);
            }
        }
    }

    /**
     * 存量库迁移。CREATE TABLE IF NOT EXISTS 不会改老表，必须显式 ALTER；
     * 迁移语句无 IF NOT EXISTS（MySQL 8 不支持），重复执行产生的
     * 1060 列已存在 / 1061 索引已存在 / 1091 索引不存在按成功处理。
     */
    private static void applyMigration(Connection conn) throws IOException {
        for (String stmt : statements(MIGRATION)) {
            try (Statement ddl = conn.createStatement()) {
                ddl.execute(stmt);
            } catch (SQLException ex) {
                int code = ex.getErrorCode();
                if (code == 1060 || code == 1061 || code == 1091) {
                    log.debug("MySQL 迁移语句已执行过（{}）：{}", code, ex.getMessage());
                } else {
                    throw new IllegalStateException("MySQL 迁移失败：" + ex.getMessage(), ex);
                }
            }
        }
    }

    private static List<String> statements(String resource) throws IOException {
        try (InputStream in = DbSchema.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("未找到 classpath:" + resource);
            }
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            List<String> out = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            for (String line : text.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                    continue;
                }
                cur.append(line).append('\n');
                if (trimmed.endsWith(";")) {
                    String stmt = cur.toString().trim();
                    out.add(stmt.substring(0, stmt.length() - 1));
                    cur.setLength(0);
                }
            }
            if (!cur.toString().isBlank()) {
                out.add(cur.toString().trim());
            }
            return out;
        }
    }
}
