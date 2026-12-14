package com.nari.ruilog.alarm.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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

import com.nari.ruilog.common.config.RuntimeConfig;
import com.nari.ruilog.common.db.DbCapabilities;
import com.nari.ruilog.common.db.RuiLogJdbcTemplate;
import com.zaxxer.hikari.HikariDataSource;

/**
 * 生产方法直调：{@link NotificationService#ingest} 在并发与重复评估下只能落一条通知。
 *
 * <p>用随机 schema，结束只删自己建的 schema。
 */
class NotificationIngestPgTest {

    private static final String URL = System.getenv("RUILOG_IT_JDBC");
    private static String schema;
    private static HikariDataSource ds;
    private static RuiLogJdbcTemplate jdbc;

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(URL != null && !URL.isBlank(), "未提供 RUILOG_IT_JDBC，跳过真库验证");
        schema = "ruilog_alarm_" + Integer.toHexString(java.util.concurrent.ThreadLocalRandom.current()
                .nextInt(0x100000, 0xFFFFFF));
        String base = URL.contains("?") ? URL + "&" : URL + "?";
        try (Connection con = DriverManager.getConnection(base + "ApplicationName=ruilog-it", "loguser", "logpass");
             Statement st = con.createStatement()) {
            st.execute("CREATE SCHEMA " + schema);
        }
        ds = new HikariDataSource();
        ds.setJdbcUrl(base + "currentSchema=" + schema + "&ApplicationName=ruilog-alarm-it");
        ds.setUsername("loguser");
        ds.setPassword("logpass");
        ds.setMaximumPoolSize(8);
        jdbc = new RuiLogJdbcTemplate(ds);
        assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo(schema);

        jdbc.execute("CREATE TABLE tenants (id BIGSERIAL PRIMARY KEY, code TEXT NOT NULL UNIQUE)");
        jdbc.execute("""
                CREATE TABLE users (
                    id BIGSERIAL PRIMARY KEY,
                    tenant_id BIGINT NOT NULL,
                    account TEXT NOT NULL,
                    enabled BOOLEAN NOT NULL DEFAULT TRUE
                )
                """);
        jdbc.update("INSERT INTO tenants (code) VALUES ('i6000')");
        jdbc.update("INSERT INTO users (tenant_id, account) VALUES (1, 'admin')");
        // 建表放在 setUp：@BeforeEach 的清理要先有表
        new NotificationService(jdbc).ensureSchema();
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
    void reset() {
        RuntimeConfig.putAll(Map.of(
                "DB_DIALECT", "gaussdb",
                "DB_FLAVOR", "gaussdb",
                "GAUSSDB_UPSERT_MODE", "fallback",
                "GAUSSDB_JSON_MODE", "auto",
                "GAUSSDB_RETURNING_MODE", "auto"));
        DbCapabilities.reset();
        jdbc.execute("TRUNCATE notifications, alarm_event_episodes RESTART IDENTITY");
    }

    private static Map<String, Object> event(String id) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("eventType", "log_rule");
        ev.put("status", "告警中");
        ev.put("id", id);
        ev.put("name", "CPU 使用率过高");
        ev.put("level", "严重");
        return ev;
    }

    @Test
    @DisplayName("同一事件重复评估：只落一条通知，批次起点稳定")
    void repeatedEvaluationDoesNotDuplicate() {
        NotificationService service = new NotificationService(jdbc);
        service.ensureSchema();

        int first = service.ingest("i6000", List.of(event("evt-1")));
        int second = service.ingest("i6000", List.of(event("evt-1")));

        assertThat(first).isEqualTo(1);
        assertThat(second).as("同一批次内重复评估不应再产生通知").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications", Integer.class)).isEqualTo(1);
        Long start = jdbc.queryForObject(
                "SELECT episode_start FROM alarm_event_episodes WHERE event_id = 'evt-1'", Long.class);
        assertThat(start).isNotNull();
    }

    @Test
    @DisplayName("6 个副本并发评估同一事件：通知仍然只有一条")
    void concurrentReplicasProduceSingleNotification() throws Exception {
        int replicas = 6;
        ExecutorService pool = Executors.newFixedThreadPool(replicas);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger added = new AtomicInteger();
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < replicas; i++) {
            pool.submit(() -> {
                try {
                    NotificationService service = new NotificationService(jdbc);
                    service.ensureSchema();
                    start.await();
                    added.addAndGet(service.ingest("i6000", List.of(event("evt-race"))));
                } catch (Throwable ex) {
                    errors.add(ex);
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

        assertThat(errors).as("并发落通知不应抛异常：%s", errors).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications", Integer.class))
                .as("唯一键 + 稳定批次号保证同一批次只发一次")
                .isEqualTo(1);
        assertThat(added.get()).isEqualTo(1);
    }
}