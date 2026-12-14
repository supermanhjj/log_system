package com.nari.ruilog.common.db;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.nari.ruilog.common.config.RuntimeConfig;

/**
 * schema 配置必须真的进 URL：配了不带 currentSchema，启动时 verifySchema 会读到库默认 schema 然后失败，
 * 现场看到的是"配了不生效"。这条不分 gaussdb / polardb，两种 PG 口径都要覆盖。
 */
class JdbcUrlSchemaTest {

    @AfterEach
    void tearDown() {
        RuntimeConfig.clear();
    }

    private static void cfg(Map<String, String> values) {
        RuntimeConfig.putAll(new HashMap<>(values));
    }

    @Test
    void gaussdbSchemaGoesIntoUrl() {
        cfg(Map.of(
                "DB_FLAVOR", "gaussdb",
                "DB_DIALECT", "gaussdb",
                "GAUSSDB_HOST", "10.74.122.16",
                "GAUSSDB_PORT", "18000",
                "GAUSSDB_DB", "ruilog",
                "GAUSSDB_SSLMODE", "require",
                "GAUSSDB_SCHEMA", "biz_log"));
        String url = RuiLogDataSourceConfig.buildJdbcUrl("auth-service");
        assertTrue(url.contains("currentSchema=biz_log"), url);
        assertTrue(url.startsWith("jdbc:postgresql://10.74.122.16:18000/ruilog?"), url);
    }

    @Test
    void polardbSchemaAlsoGoesIntoUrl() {
        cfg(Map.of(
                "DB_FLAVOR", "polardb",
                "DB_DIALECT", "postgres",
                "POLARDB_HOST", "10.0.0.9",
                "POLARDB_PORT", "5432",
                "POLARDB_DB", "logdb",
                "POLARDB_SSLMODE", "disable",
                "DB_SCHEMA", "biz_log"));
        String url = RuiLogDataSourceConfig.buildJdbcUrl("ingest-service");
        assertTrue(url.contains("currentSchema=biz_log"), url);
    }

    /** 不配 schema 时不能硬塞 currentSchema：原生 PG 就该用库默认 schema。 */
    @Test
    void noSchemaConfiguredKeepsDefault() {
        cfg(Map.of(
                "DB_FLAVOR", "polardb",
                "DB_DIALECT", "postgres",
                "POLARDB_HOST", "10.0.0.9",
                "POLARDB_PORT", "5432",
                "POLARDB_DB", "logdb",
                "POLARDB_SSLMODE", "disable"));
        String url = RuiLogDataSourceConfig.buildJdbcUrl("auth-service");
        assertFalse(url.contains("currentSchema"), url);
    }

    /** 优先级：<FLAVOR>_SCHEMA 高于 DB_SCHEMA，高于 GAUSSDB_SCHEMA。 */
    @Test
    void schemaPrecedence() {
        cfg(Map.of(
                "DB_FLAVOR", "polardb",
                "DB_DIALECT", "postgres",
                "POLARDB_HOST", "10.0.0.9",
                "POLARDB_DB", "logdb",
                "POLARDB_SCHEMA", "prefer_this",
                "DB_SCHEMA", "then_this",
                "GAUSSDB_SCHEMA", "last_resort"));
        assertTrue(RuiLogDataSourceConfig.buildJdbcUrl("auth-service").contains("currentSchema=prefer_this"));
    }
}