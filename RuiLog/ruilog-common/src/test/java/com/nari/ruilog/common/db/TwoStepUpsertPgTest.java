package com.nari.ruilog.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.nari.ruilog.common.config.RuntimeConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * 两步法 UPSERT 的真库验证。
 *
 * <p>默认跳过，只有给了 {@code RUILOG_IT_JDBC} 才跑；用完自己删 schema，不在库里留东西。
 * 本地跑法：
 * <pre>
 * docker run --rm -e RUILOG_IT_JDBC="jdbc:postgresql://host.docker.internal:5432/logdb?currentSchema=ruilog_it" \
 *   -v "$PWD":/src -v "$HOME/.m2":/root/.m2 -w /src maven:3.9-eclipse-temurin-17 \
 *   mvn -B -o -pl ruilog-common -am -Dtest=TwoStepUpsertPgTest -Dsurefire.failIfNoSpecifiedTests=false test
 * </pre>
 */
class TwoStepUpsertPgTest {

    private static final String URL = System.getenv("RUILOG_IT_JDBC");
    private static HikariDataSource ds;
    private static RuiLogJdbcTemplate jdbc;

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(URL != null && !URL.isBlank(), "未提供 RUILOG_IT_JDBC，跳过真库验证");
        RuntimeConfig.putAll(Map.of(
                "DB_DIALECT", "gaussdb",
                "DB_FLAVOR", "gaussdb",
                "GAUSSDB_UPSERT_MODE", "fallback"));
        DbCapabilities.reset();
        String base = URL.contains("?") ? URL + "&" : URL + "?";
        try (Connection con = DriverManager.getConnection(base + "ApplicationName=ruilog-it", "loguser", "logpass");
             Statement st = con.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS ruilog_it");
        }
        ds = new HikariDataSource();
        ds.setJdbcUrl(base + "ApplicationName=ruilog-it");
        ds.setUsername("loguser");
        ds.setPassword("logpass");
        ds.setMaximumPoolSize(4);
        jdbc = new RuiLogJdbcTemplate(ds);
        jdbc.execute("DROP TABLE IF EXISTS it_demo");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS it_demo (
                    id         SERIAL PRIMARY KEY,
                    code       TEXT NOT NULL UNIQUE,
                    payload    JSONB NOT NULL DEFAULT '{}'::jsonb,
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                )
                """);
    }

    @BeforeEach
    void cleanRows() {
        RuntimeConfig.putAll(Map.of(
                "DB_DIALECT", "gaussdb",
                "DB_FLAVOR", "gaussdb",
                "GAUSSDB_UPSERT_MODE", "fallback",
                "GAUSSDB_JSON_MODE", "auto"));
        DbCapabilities.reset();
        jdbc.execute("TRUNCATE it_demo RESTART IDENTITY");
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (ds == null) {
            return;
        }
        jdbc.execute("DROP TABLE IF EXISTS it_demo");
        try (Connection con = ds.getConnection(); Statement st = con.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS ruilog_it CASCADE");
        }
        ds.close();
        DbCapabilities.reset();
        RuntimeConfig.clear();
    }

    @Test
    @DisplayName("库上确实走两步法，不是原生 ON CONFLICT")
    void usesTwoStepPath() {
        assertThat(DbCapabilities.upsertPath()).isEqualTo(DbCapabilities.UpsertPath.TWO_STEP);
    }

    @Test
    @DisplayName("DO NOTHING 重复执行只留一行")
    void doNothingIdempotent() {
        String sql = "INSERT INTO it_demo (code, payload) VALUES (?, ?::jsonb) "
                + "ON CONFLICT (code) DO NOTHING";
        assertThat(jdbc.update(sql, "a", "{}")).isEqualTo(1);
        assertThat(jdbc.update(sql, "a", "{\"x\":1}")).isEqualTo(0);
        assertThat(count()).isEqualTo(1);
        assertThat(payloadOf("a")).isEqualTo("{}");
    }

    @Test
    @DisplayName("DO UPDATE 覆盖字段")
    void doUpdateOverwrites() {
        String sql = "INSERT INTO it_demo (code, payload) VALUES (?, ?::jsonb) "
                + "ON CONFLICT (code) DO UPDATE SET payload=EXCLUDED.payload, updated_at=now()";
        jdbc.update(sql, "b", "{\"v\":1}");
        jdbc.update(sql, "b", "{\"v\":2}");
        assertThat(payloadOf("b")).contains("\"v\": 2");
    }

    @Test
    @DisplayName("带 RETURNING 的 UPSERT 新增与更新都回一行")
    void returningBothBranches() {
        String sql = "INSERT INTO it_demo (code, payload) VALUES (?, ?::jsonb) "
                + "ON CONFLICT (code) DO UPDATE SET payload=EXCLUDED.payload RETURNING *";
        List<Map<String, Object>> created = jdbc.queryForList(sql, "c", "{\"n\":1}");
        assertThat(created).hasSize(1);
        assertThat(String.valueOf(created.get(0).get("payload"))).contains("\"n\": 1");

        List<Map<String, Object>> updated = jdbc.queryForList(sql, "c", "{\"n\":2}");
        assertThat(updated).hasSize(1);
        assertThat(String.valueOf(updated.get(0).get("payload"))).contains("\"n\": 2");
        assertThat(count()).isEqualTo(1);
    }

    @Test
    @DisplayName("JSON 列降级到 JSON 后，?::jsonb 被自动剥掉仍能写入")
    void jsonModeDowngrade() {
        RuntimeConfig.putAll(Map.of("GAUSSDB_JSON_MODE", "json"));
        DbCapabilities.reset();
        assertThat(JsonCodec.objectColumn()).isEqualTo("JSON NOT NULL DEFAULT '{}'::json");

        jdbc.execute("DROP TABLE IF EXISTS it_json_demo");
        jdbc.execute("CREATE TABLE IF NOT EXISTS it_json_demo (id SERIAL PRIMARY KEY, code TEXT UNIQUE, "
                + "payload " + JsonCodec.objectColumn() + ")");
        String sql = "INSERT INTO it_json_demo (code, payload) VALUES (?, ?::jsonb) "
                + "ON CONFLICT (code) DO UPDATE SET payload=EXCLUDED.payload";
        jdbc.update(sql, "j1", "{\"k\":1}");
        jdbc.update(sql, "j1", "{\"k\":2}");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM it_json_demo", Integer.class)).isEqualTo(1);
        // json 类型不做空白归一化（jsonb 才会），两种写法都算对
        assertThat(jdbc.queryForObject("SELECT payload::text FROM it_json_demo WHERE code = ?",
                String.class, "j1")).containsPattern("\"k\":\\s*2");
        jdbc.execute("DROP TABLE IF EXISTS it_json_demo");
    }

    @Test
    @DisplayName("建索引重复执行不报错")
    void indexIdempotent() {
        jdbc.execute("CREATE INDEX IF NOT EXISTS it_demo_code_idx ON it_demo (code)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS it_demo_code_idx ON it_demo (code)");
    }

    private static int count() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM it_demo", Integer.class);
        return n == null ? -1 : n;
    }

    private static String payloadOf(String code) {
        return jdbc.queryForObject("SELECT payload::text FROM it_demo WHERE code = ?", String.class, code);
    }
}