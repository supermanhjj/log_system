package com.nari.ruilog.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.nari.ruilog.common.config.RuntimeConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * 0.2.3 现场两处启动故障的回归验证：
 *
 * <ol>
 *   <li>GaussDB 方言下能力自检不再实测 ON CONFLICT / ON DUPLICATE KEY——现场那条
 *       {@code syntax error at or near "CONFLICT"} 就出在这里，而且报错发生在能力自检打印之前；</li>
 *   <li>{@code data_sources_tenant_source_key} 这类"唯一索引（非主键）"冲突，在
 *       {@code ON CONFLICT (tenant, source_key) DO NOTHING} 下必须静默跳过，不能再把服务顶死。</li>
 * </ol>
 *
 * <p>同时锁住不能放宽的部分：{@code DO UPDATE} 撞到"非目标唯一约束"仍然要报错。
 * schema 每次随机生成，结束只删自己建的这个 schema。
 */
class ZeroTwoThreeDbFixPgTest {

    private static final String URL = System.getenv("RUILOG_IT_JDBC");
    private static String schema;
    private static HikariDataSource ds;
    private static RuiLogJdbcTemplate jdbc;

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(URL != null && !URL.isBlank(), "未提供 RUILOG_IT_JDBC，跳过真库验证");
        schema = "ruilog_023_" + Integer.toHexString(java.util.concurrent.ThreadLocalRandom.current()
                .nextInt(0x100000, 0xFFFFFF));
        String base = URL.contains("?") ? URL + "&" : URL + "?";
        try (Connection con = DriverManager.getConnection(base + "ApplicationName=ruilog-it", "loguser", "logpass");
             Statement st = con.createStatement()) {
            st.execute("CREATE SCHEMA " + schema);
        }
        ds = new HikariDataSource();
        ds.setJdbcUrl(base + "currentSchema=" + schema + "&ApplicationName=ruilog-023");
        ds.setUsername("loguser");
        ds.setPassword("logpass");
        ds.setMaximumPoolSize(4);
        jdbc = new RuiLogJdbcTemplate(ds);
        assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo(schema);

        // 复刻现场：唯一约束是独立索引，不是主键
        jdbc.execute("""
                CREATE TABLE data_sources (
                    id         SERIAL PRIMARY KEY,
                    tenant     TEXT NOT NULL,
                    source_key TEXT NOT NULL,
                    v          TEXT
                )
                """);
        jdbc.execute("CREATE UNIQUE INDEX data_sources_tenant_source_key "
                + "ON data_sources (tenant, source_key)");

        // 目标键 + 另一个唯一键，用于验证"非目标约束不能被吞"
        jdbc.execute("""
                CREATE TABLE ds_guarded (
                    id         SERIAL PRIMARY KEY,
                    tenant     TEXT NOT NULL,
                    source_key TEXT NOT NULL,
                    ext        TEXT NOT NULL UNIQUE,
                    v          TEXT
                )
                """);
        jdbc.execute("CREATE UNIQUE INDEX ds_guarded_tenant_source_key "
                + "ON ds_guarded (tenant, source_key)");
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (ds == null) {
            return;
        }
        try {
            if (schema.equals(jdbc.queryForObject("SELECT current_schema()", String.class))) {
                jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        } finally {
            ds.close();
        }
    }

    @BeforeEach
    void resetConfig() {
        RuntimeConfig.putAll(Map.of(
                "DB_DIALECT", "gaussdb",
                "DB_FLAVOR", "gaussdb",
                "GAUSSDB_UPSERT_MODE", "auto",
                "GAUSSDB_JSON_MODE", "auto",
                "GAUSSDB_RETURNING_MODE", "auto",
                "DB_CAPABILITY_PROBE", "auto"));
        DbCapabilities.reset();
        jdbc.execute("TRUNCATE data_sources RESTART IDENTITY");
        jdbc.execute("TRUNCATE ds_guarded RESTART IDENTITY");
    }

    @Test
    @DisplayName("GaussDB 方言：能力自检直接判 ON CONFLICT 不支持，不再下发实测语句")
    void probeSkipsOnConflictOnGaussDb() {
        DbCapabilities.ensure(ds);

        assertThat(DbCapabilities.statusOf(DbCapabilities.Feature.ON_CONFLICT))
                .isEqualTo(CapabilityStatus.UNSUPPORTED);
        assertThat(DbCapabilities.statusOf(DbCapabilities.Feature.ON_DUPLICATE_KEY))
                .isEqualTo(CapabilityStatus.UNSUPPORTED);
        assertThat(DbCapabilities.upsertPath()).isEqualTo(DbCapabilities.UpsertPath.TWO_STEP);
    }

    @Test
    @DisplayName("唯一索引冲突 + DO NOTHING：第二次静默跳过，返回 0 不抛")
    void uniqueIndexConflictDoNothingIsSilent() {
        String sql = "INSERT INTO data_sources (tenant, source_key, v) VALUES (?, ?, ?) "
                + "ON CONFLICT (tenant, source_key) DO NOTHING";
        assertThat(jdbc.update(sql, "log-system", "system-service", "a")).isEqualTo(1);
        assertThat(jdbc.update(sql, "log-system", "system-service", "b")).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM data_sources", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT v FROM data_sources WHERE tenant='log-system'", String.class))
                .isEqualTo("a");
    }

    @Test
    @DisplayName("表名带引号：约束归属仍能认出，DO NOTHING 不误报")
    void quotedTableNameStillResolvesConstraint() {
        String sql = "INSERT INTO \"data_sources\" (tenant, source_key, v) VALUES (?, ?, ?) "
                + "ON CONFLICT (tenant, source_key) DO NOTHING";
        assertThat(jdbc.update(sql, "i6000", "agent", "x")).isEqualTo(1);
        assertThat(jdbc.update(sql, "i6000", "agent", "y")).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM data_sources", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("唯一索引冲突 + DO UPDATE：冲突后改成更新，值是最新的一次")
    void uniqueIndexConflictDoUpdateApplies() {
        String sql = "INSERT INTO data_sources (tenant, source_key, v) VALUES (?, ?, ?) "
                + "ON CONFLICT (tenant, source_key) DO UPDATE SET v=EXCLUDED.v";
        assertThat(jdbc.update(sql, "log-system", "ingest-service", "old")).isEqualTo(1);
        assertThat(jdbc.update(sql, "log-system", "ingest-service", "new")).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT v FROM data_sources WHERE tenant='log-system' AND source_key='ingest-service'",
                String.class)).isEqualTo("new");
    }

    @Test
    @DisplayName("DO UPDATE 撞到非目标唯一约束：必须报错，不能被 DO NOTHING 的放宽带偏")
    void conflictOnOtherUniqueKeyStillFails() {
        jdbc.update("INSERT INTO ds_guarded (tenant, source_key, ext, v) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (tenant, source_key) DO UPDATE SET v=EXCLUDED.v",
                "t", "a", "EXT-1", "v1");

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO ds_guarded (tenant, source_key, ext, v) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (tenant, source_key) DO UPDATE SET v=EXCLUDED.v",
                "t", "b", "EXT-1", "v2"))
                .as("撞的是 ext 的唯一约束，不是 (tenant, source_key)，不能静默成功")
                .hasMessageContaining("ds_guarded_ext_key");
    }
}