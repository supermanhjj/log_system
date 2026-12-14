package com.nari.ruilog.ingest.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.nari.ruilog.common.config.RuntimeConfig;
import com.nari.ruilog.common.db.DbCapabilities;
import com.nari.ruilog.common.db.RuiLogJdbcTemplate;
import com.nari.ruilog.ingest.db.IngestDb;
import com.zaxxer.hikari.HikariDataSource;

/**
 * 生产方法直调：{@link PipelineStore#seedDefaults()} 必须幂等，重复初始化不重复插流水线。
 *
 * <p>随机 schema，结束只删自己建的 schema。
 */
class PipelineSeedPgTest {

    private static final String URL = System.getenv("RUILOG_IT_JDBC");
    private static String schema;
    private static HikariDataSource ds;
    private static RuiLogJdbcTemplate jdbc;
    private static PipelineStore store;

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(URL != null && !URL.isBlank(), "未提供 RUILOG_IT_JDBC，跳过真库验证");
        schema = "ruilog_pipe_" + Integer.toHexString(java.util.concurrent.ThreadLocalRandom.current()
                .nextInt(0x100000, 0xFFFFFF));
        String base = URL.contains("?") ? URL + "&" : URL + "?";
        try (Connection con = DriverManager.getConnection(base + "ApplicationName=ruilog-it", "loguser", "logpass");
             Statement st = con.createStatement()) {
            st.execute("CREATE SCHEMA " + schema);
        }
        RuntimeConfig.putAll(Map.of(
                "DB_DIALECT", "gaussdb",
                "DB_FLAVOR", "gaussdb",
                "GAUSSDB_UPSERT_MODE", "fallback",
                "GAUSSDB_JSON_MODE", "auto",
                "GAUSSDB_RETURNING_MODE", "auto"));
        DbCapabilities.reset();
        ds = new HikariDataSource();
        ds.setJdbcUrl(base + "currentSchema=" + schema + "&ApplicationName=ruilog-pipe-it");
        ds.setUsername("loguser");
        ds.setPassword("logpass");
        ds.setMaximumPoolSize(4);
        jdbc = new RuiLogJdbcTemplate(ds);
        assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo(schema);
        store = new PipelineStore(new IngestDb(jdbc));
        store.initTables();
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

    @Test
    @DisplayName("默认解析规则与流水线：重复初始化幂等")
    void seedDefaultsIsIdempotent() {
        store.seedDefaults();
        int parsers = jdbc.queryForObject("SELECT COUNT(*) FROM log_parsers", Integer.class);
        int pipelines = jdbc.queryForObject("SELECT COUNT(*) FROM log_pipelines", Integer.class);
        assertThat(parsers).isPositive();
        assertThat(pipelines).isPositive();

        store.seedDefaults();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM log_parsers", Integer.class)).isEqualTo(parsers);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM log_pipelines", Integer.class)).isEqualTo(pipelines);

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT code, parser_id FROM log_pipelines ORDER BY id");
        assertThat(rows).allSatisfy(row -> assertThat(row.get("parser_id")).isNotNull());
    }
}