package com.nari.ruilog.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import com.nari.ruilog.common.config.RuntimeConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * 第三轮复审（02417a2）P0 的回归验证：并发冲突恢复、RETURNING 降级回查、外层事务保存点、
 * 非目标唯一约束拒绝静默成功、无 TEMP 权限下的保守初始化。
 *
 * <p>schema 每次随机生成，结束只删自己建的这个 schema，不碰库里已有对象。
 */
class ThirdRoundConflictPgTest {

    private static final String URL = System.getenv("RUILOG_IT_JDBC");
    private static String schema;
    private static HikariDataSource ds;
    private static RuiLogJdbcTemplate jdbc;

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(URL != null && !URL.isBlank(), "未提供 RUILOG_IT_JDBC，跳过真库验证");
        schema = "ruilog_t3_" + Integer.toHexString(java.util.concurrent.ThreadLocalRandom.current()
                .nextInt(0x100000, 0xFFFFFF));
        String base = URL.contains("?") ? URL + "&" : URL + "?";
        try (Connection con = DriverManager.getConnection(base + "ApplicationName=ruilog-it", "loguser", "logpass");
             Statement st = con.createStatement()) {
            st.execute("CREATE SCHEMA " + schema);
        }
        ds = new HikariDataSource();
        ds.setJdbcUrl(base + "currentSchema=" + schema + "&ApplicationName=ruilog-t3");
        ds.setUsername("loguser");
        ds.setPassword("logpass");
        ds.setMaximumPoolSize(8);
        jdbc = new RuiLogJdbcTemplate(ds);
        String actual = jdbc.queryForObject("SELECT current_schema()", String.class);
        assertThat(actual).as("连接必须落在本次随机 schema 上").isEqualTo(schema);
        jdbc.execute("""
                CREATE TABLE t3_counter (
                    code TEXT PRIMARY KEY,
                    v    TEXT NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE t3_two_keys (
                    id     SERIAL PRIMARY KEY,
                    code   TEXT NOT NULL UNIQUE,
                    ext_id TEXT NOT NULL UNIQUE,
                    v      TEXT NOT NULL
                )
                """);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (ds == null) {
            return;
        }
        try {
            String actual = jdbc.queryForObject("SELECT current_schema()", String.class);
            if (schema.equals(actual)) {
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
                "GAUSSDB_UPSERT_MODE", "fallback",
                "GAUSSDB_JSON_MODE", "auto",
                "GAUSSDB_RETURNING_MODE", "auto",
                "DB_CAPABILITY_PROBE", "auto"));
        DbCapabilities.reset();
        jdbc.execute("TRUNCATE t3_counter");
        jdbc.execute("TRUNCATE t3_two_keys RESTART IDENTITY");
    }

    @Test
    @DisplayName("8 线程并发写同一主键：每次写入都返回 1，不出现静默丢更新")
    void concurrentUpsertOnSameKey() throws Exception {
        int threads = 8;
        int rounds = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger written = new AtomicInteger();
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < threads; i++) {
            final String value = "v-" + i;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int r = 0; r < rounds; r++) {
                        int n = jdbc.update("""
                                INSERT INTO t3_counter (code, v) VALUES (?, ?)
                                ON CONFLICT (code) DO UPDATE SET v = EXCLUDED.v
                                """, "same-key", value);
                        written.addAndGet(n);
                    }
                } catch (Throwable ex) {
                    errors.add(ex);
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

        assertThat(errors).as("并发冲突恢复不应抛异常：%s", errors).isEmpty();
        assertThat(written.get()).as("每次 UPSERT 都必须真正写入一行").isEqualTo(threads * rounds);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT code, v FROM t3_counter");
        assertThat(rows).hasSize(1);
    }

    @Test
    @DisplayName("RETURNING 降级（lookup）下并发插入同一业务键：不重复、不空返回")
    void concurrentInsertWithLookupReturning() throws Exception {
        RuntimeConfig.putAll(Map.of("GAUSSDB_RETURNING_MODE", "lookup"));
        DbCapabilities.reset();
        assertThat(DbCapabilities.returningUsable()).isFalse();

        int threads = 2;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Object> ids = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < threads; i++) {
            final String value = "lookup-" + i;
            pool.submit(() -> {
                try {
                    start.await();
                    List<Long> id = jdbc.queryForList("""
                            INSERT INTO t3_counter (code, v) VALUES (?, ?)
                            ON CONFLICT (code) DO UPDATE SET v = EXCLUDED.v
                            RETURNING id_of_row
                            """.replace("id_of_row", "1"), Long.class, "race-key", value);
                    ids.addAll(id);
                } catch (Throwable ex) {
                    errors.add(ex);
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

        assertThat(errors).as("回查路径不应把并发冲突暴露成异常：%s", errors).isEmpty();
        assertThat(ids).as("两线程都应拿到回查结果").hasSize(threads);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM t3_counter WHERE code = 'race-key'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("撞到非目标唯一约束：必须报错，不能当成功")
    void conflictOnOtherUniqueKeyIsRejected() {
        jdbc.update("INSERT INTO t3_two_keys (code, ext_id, v) VALUES (?, ?, ?)", "c1", "e1", "old");

        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO t3_two_keys (code, ext_id, v) VALUES (?, ?, ?)
                ON CONFLICT (code) DO UPDATE SET v = EXCLUDED.v
                """, "c2", "e1", "new"))
                .as("ext_id 上的唯一冲突不属于 code 这个冲突目标")
                .isInstanceOf(RuntimeException.class);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM t3_two_keys WHERE code = 'c2'",
                Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT v FROM t3_two_keys WHERE code = 'c1'", String.class))
                .isEqualTo("old");
    }

    @Test
    @DisplayName("外层事务里冲突失败后：事务仍可用，未提交部分不落库")
    void outerTransactionSurvivesConflict() {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO t3_two_keys (code, ext_id, v) VALUES (?, ?, ?)", "ok1", "e-ok1", "fine");
            assertThatThrownBy(() -> jdbc.update("""
                    INSERT INTO t3_two_keys (code, ext_id, v) VALUES (?, ?, ?)
                    ON CONFLICT (code) DO UPDATE SET v = EXCLUDED.v
                    """, "bad", "e-ok1", "boom"))
                    .isInstanceOf(RuntimeException.class);
            // 冲突回滚到入口保存点后，外层事务必须还能继续用
            assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
        });

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM t3_two_keys WHERE code = 'ok1'",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM t3_two_keys WHERE code = 'bad'",
                Integer.class)).isZero();
    }

    @Test
    @DisplayName("能力探测关闭（等价无 TEMP 权限）：保守路径仍能建表并连续 UPSERT")
    void conservativeInitWithoutProbe() {
        RuntimeConfig.putAll(Map.of("DB_CAPABILITY_PROBE", "off"));
        DbCapabilities.reset();
        // GaussDB 且能力未知：JSON 降一档到 json，RETURNING 按不可用走回查
        assertThat(DbCapabilities.jsonMode()).isEqualTo("json");
        assertThat(DbCapabilities.returningUsable()).isFalse();

        String ddl = JsonCodec.ddl("""
                CREATE TABLE IF NOT EXISTS t3_json (
                    code TEXT PRIMARY KEY,
                    payload {{jsonObj}}
                )
                """);
        jdbc.execute(ddl);
        int first = jdbc.update("""
                INSERT INTO t3_json (code, payload) VALUES (?, ?::jsonb)
                ON CONFLICT (code) DO UPDATE SET payload = EXCLUDED.payload
                """, "j1", "{\"n\":1}");
        int second = jdbc.update("""
                INSERT INTO t3_json (code, payload) VALUES (?, ?::jsonb)
                ON CONFLICT (code) DO UPDATE SET payload = EXCLUDED.payload
                """, "j1", "{\"n\":2}");
        assertThat(first).isEqualTo(1);
        assertThat(second).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT payload::text FROM t3_json WHERE code = 'j1'", String.class))
                .contains("\"n\":")
                .contains("2");
    }

    @Test
    @DisplayName("同名索引但定义不一致：必须报错，不能当成已建好")
    void sameIndexNameDifferentDefinitionFails() {
        RuntimeConfig.putAll(Map.of("GAUSSDB_INDEX_MODE", "fallback"));
        DbCapabilities.reset();
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_t3_same ON t3_counter (v)");

        assertThatThrownBy(() -> jdbc.update("CREATE INDEX IF NOT EXISTS idx_t3_same ON t3_counter (code)"))
                .as("列不同的同名索引不能被静默忽略")
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("定义不一致");
    }
}
