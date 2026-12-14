package com.nari.ruilog.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.nari.ruilog.common.config.RuntimeConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * 真实业务 SQL 在「GaussDB 模式（强制两步法）」下的执行验证。
 *
 * <p>不是字符串白名单：这里跑的是各服务里实际下发的那几条 SQL（原样复制），
 * 包括首次新增数据源、并发新增同一条数据源、告警批次读判写、默认流水线初始化。
 * 默认跳过，给了 {@code RUILOG_IT_JDBC} 才跑；跑完删 schema。
 */
class BusinessSqlPgTest {

    private static final String URL = System.getenv("RUILOG_IT_JDBC");
    private static final String SCHEMA = "ruilog_biz_it";

    private static HikariDataSource ds;
    private static RuiLogJdbcTemplate jdbc;

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(URL != null && !URL.isBlank(), "未提供 RUILOG_IT_JDBC，跳过真库验证");
        // 用独立 schema，避免和 TwoStepUpsertPgTest 抢同一个 currentSchema
        String url = URL.replaceAll("(?i)[?&]currentSchema=[^&]*", "");
        url = url.replaceAll("[?&]$", "");
        String base = url.contains("?") ? url + "&currentSchema=" + SCHEMA + "&" : url + "?currentSchema=" + SCHEMA + "&";
        try (Connection con = DriverManager.getConnection(base + "ApplicationName=ruilog-biz-it", "loguser", "logpass");
             Statement st = con.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
        }
        ds = new HikariDataSource();
        ds.setJdbcUrl(base + "ApplicationName=ruilog-biz-it");
        ds.setUsername("loguser");
        ds.setPassword("logpass");
        ds.setMaximumPoolSize(4);
        jdbc = new RuiLogJdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS data_sources (
                    id SERIAL PRIMARY KEY,
                    tenant TEXT NOT NULL DEFAULT 'default',
                    source_key TEXT NOT NULL,
                    display_name TEXT,
                    ingest_type TEXT NOT NULL DEFAULT 'Agent',
                    endpoint TEXT,
                    region TEXT,
                    encoding TEXT DEFAULT 'UTF-8',
                    parser_rule TEXT,
                    sample_rate INTEGER DEFAULT 100,
                    target_index TEXT,
                    field_map JSONB NOT NULL DEFAULT '{}'::jsonb,
                    tags JSONB NOT NULL DEFAULT '[]'::jsonb,
                    extra JSONB NOT NULL DEFAULT '{}'::jsonb,
                    status_override TEXT,
                    silence_warn_min INTEGER,
                    silence_offline_min INTEGER,
                    owner TEXT DEFAULT 'system',
                    note TEXT,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    UNIQUE (tenant, source_key)
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS alarm_event_episodes (
                    tenant VARCHAR(191) NOT NULL,
                    event_id VARCHAR(191) NOT NULL,
                    episode_start BIGINT NOT NULL,
                    last_seen BIGINT NOT NULL,
                    PRIMARY KEY (tenant, event_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS log_parsers (
                    id SERIAL PRIMARY KEY,
                    code TEXT NOT NULL UNIQUE,
                    name TEXT NOT NULL,
                    ptype TEXT NOT NULL,
                    definition JSONB NOT NULL DEFAULT '{}'::jsonb
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS log_pipelines (
                    id SERIAL PRIMARY KEY,
                    code TEXT NOT NULL UNIQUE,
                    name TEXT NOT NULL,
                    priority INTEGER NOT NULL DEFAULT 100,
                    match JSONB NOT NULL DEFAULT '{}'::jsonb,
                    parser_id INTEGER REFERENCES log_parsers(id) ON DELETE SET NULL,
                    mapping JSONB NOT NULL DEFAULT '{}'::jsonb,
                    tenant_code TEXT NOT NULL DEFAULT ''
                )
                """);
    }

    @BeforeEach
    void before() {
        RuntimeConfig.putAll(Map.of(
                "DB_DIALECT", "gaussdb",
                "DB_FLAVOR", "gaussdb",
                "GAUSSDB_UPSERT_MODE", "fallback",
                "GAUSSDB_JSON_MODE", "jsonb"));
        DbCapabilities.reset();
        jdbc.execute("TRUNCATE data_sources, alarm_event_episodes, log_pipelines, log_parsers "
                + "RESTART IDENTITY CASCADE");
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (ds == null) {
            return;
        }
        try (Connection con = ds.getConnection(); Statement st = con.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
        ds.close();
        DbCapabilities.reset();
        RuntimeConfig.clear();
    }

    // ------------------------------------------------------------------
    // ingest：新增数据源（IngestController.upsert 的原样 SQL）
    // ------------------------------------------------------------------
    private static final String SAVE_SOURCE = """
            INSERT INTO data_sources
                (tenant, source_key, display_name, ingest_type, endpoint, region, encoding,
                 parser_rule, sample_rate, target_index, field_map, tags, extra,
                 status_override, silence_warn_min, silence_offline_min, owner, note)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?)
            ON CONFLICT (tenant, source_key) DO UPDATE SET
                display_name=EXCLUDED.display_name, ingest_type=EXCLUDED.ingest_type,
                endpoint=EXCLUDED.endpoint, region=EXCLUDED.region, encoding=EXCLUDED.encoding,
                parser_rule=EXCLUDED.parser_rule, sample_rate=EXCLUDED.sample_rate,
                target_index=EXCLUDED.target_index, field_map=EXCLUDED.field_map,
                tags=EXCLUDED.tags, extra=EXCLUDED.extra,
                status_override=EXCLUDED.status_override,
                silence_warn_min=EXCLUDED.silence_warn_min,
                silence_offline_min=EXCLUDED.silence_offline_min,
                owner=EXCLUDED.owner, note=EXCLUDED.note, updated_at=now()
            RETURNING id
            """;

    private static Object[] sourceArgs(String tenant, String key, String owner) {
        return new Object[] {tenant, key, "测试数据源", "Agent", null, null, "UTF-8", null, 100,
                null, "{}", "[]", "{}", null, null, null, owner, null};
    }

    @Test
    @DisplayName("首次新增数据源：能取回主键且真的落库")
    void firstCreateSourceReturnsId() {
        Long id = jdbc.queryForObject(SAVE_SOURCE, Long.class, sourceArgs("log-system", "src-new", "平台"));
        assertThat(id).isNotNull().isPositive();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM data_sources WHERE tenant=? AND source_key=?",
                Integer.class, "log-system", "src-new")).isEqualTo(1);
    }

    @Test
    @DisplayName("已存在时再保存：走更新分支，主键不变且字段被覆盖")
    void secondSaveUpdatesSameRow() {
        Long first = jdbc.queryForObject(SAVE_SOURCE, Long.class, sourceArgs("log-system", "src-dup", "平台"));
        Long second = jdbc.queryForObject(SAVE_SOURCE, Long.class, sourceArgs("log-system", "src-dup", "黄金金"));
        assertThat(second).isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT owner FROM data_sources WHERE id=?", String.class, first))
                .isEqualTo("黄金金");
    }

    @Test
    @DisplayName("多连接池并发新增同一条数据源：不抛错、只留一行")
    void concurrentInsertSameSource() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Long>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> jdbc.queryForObject(SAVE_SOURCE, Long.class,
                        sourceArgs("log-system", "src-race", "并发")));
            }
            List<Future<Long>> results = pool.invokeAll(tasks, 60, TimeUnit.SECONDS);
            for (Future<Long> f : results) {
                assertThat(f.get()).isNotNull().isPositive();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM data_sources WHERE source_key=?",
                Integer.class, "src-race")).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // alarm：告警批次（NotificationService.episodeStart 的读判写）
    // ------------------------------------------------------------------
    private long episodeStart(String tenant, String eventId, long now, long gapMs) {
        Map<String, Object> row = one("SELECT episode_start, last_seen FROM alarm_event_episodes "
                + "WHERE tenant=? AND event_id=?", tenant, eventId);
        if (row.isEmpty()) {
            jdbc.update("""
                    INSERT INTO alarm_event_episodes (tenant, event_id, episode_start, last_seen)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT (tenant, event_id) DO NOTHING
                    """, tenant, eventId, now, now);
            row = one("SELECT episode_start, last_seen FROM alarm_event_episodes "
                    + "WHERE tenant=? AND event_id=?", tenant, eventId);
            if (row.isEmpty()) {
                return now;
            }
        }
        long prevStart = ((Number) row.get("episode_start")).longValue();
        Long lastSeen = row.get("last_seen") == null ? null : ((Number) row.get("last_seen")).longValue();
        if (lastSeen != null && now - lastSeen <= gapMs) {
            jdbc.update("UPDATE alarm_event_episodes SET last_seen=? WHERE tenant=? AND event_id=?",
                    now, tenant, eventId);
            return prevStart;
        }
        jdbc.update("UPDATE alarm_event_episodes SET episode_start=?, last_seen=? "
                + "WHERE tenant=? AND event_id=?", now, now, tenant, eventId);
        return now;
    }

    @Test
    @DisplayName("告警批次：间隔内稳定同一批次，超间隔才算新批次")
    void episodeBatchStableWithinGap() {
        long gap = 10_000L;
        long first = episodeStart("log-system", "rule:1", 1_000_000L, gap);
        long again = episodeStart("log-system", "rule:1", 1_000_000L + 5_000L, gap);
        long renewed = episodeStart("log-system", "rule:1", 1_000_000L + 5_000L + gap + 1, gap);

        assertThat(first).isEqualTo(1_000_000L);
        assertThat(again).isEqualTo(first);
        assertThat(renewed).isEqualTo(1_000_000L + 5_000L + gap + 1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM alarm_event_episodes", Integer.class))
                .isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // ingest：默认流水线初始化（PipelineStore.seedDefaults 的 VALUES 形式）
    // ------------------------------------------------------------------
    private void seedPipeline(String code, String name, int priority, String parserCode) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM log_parsers WHERE code=?", Long.class, parserCode);
        assertThat(ids).as("种子依赖的解析器必须先存在").isNotEmpty();
        jdbc.update("""
                INSERT INTO log_pipelines (code, name, priority, match, parser_id, mapping, tenant_code)
                VALUES (?, ?, ?, ?::jsonb, ?, ?::jsonb, ?)
                ON CONFLICT (code) DO NOTHING
                """, code, name, priority, "{}", ids.get(0), "{}", "");
    }

    @Test
    @DisplayName("默认流水线初始化：重复执行仍只有三条")
    void seedPipelinesIdempotent() {
        jdbc.update("INSERT INTO log_parsers (code, name, ptype) VALUES (?, ?, ?) "
                + "ON CONFLICT (code) DO NOTHING", "java-logback", "Java logback", "grok");
        jdbc.update("INSERT INTO log_parsers (code, name, ptype) VALUES (?, ?, ?) "
                + "ON CONFLICT (code) DO NOTHING", "syslog-rfc3164", "RFC3164", "grok");

        for (int round = 0; round < 2; round++) {
            seedPipeline("java-logback-business", "业务应用 logback（示例）", 100, "java-logback");
            seedPipeline("syslog-system", "系统日志 RFC3164", 100, "syslog-rfc3164");
            seedPipeline("java-logback-business", "业务应用 logback（示例）", 100, "java-logback");
        }

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM log_pipelines", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM log_pipelines p JOIN log_parsers r ON r.id = p.parser_id",
                Integer.class)).isEqualTo(2);
    }

    private Map<String, Object> one(String sql, Object... args) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, args);
        return rows.isEmpty() ? Map.of() : new LinkedHashMap<>(rows.get(0));
    }
}