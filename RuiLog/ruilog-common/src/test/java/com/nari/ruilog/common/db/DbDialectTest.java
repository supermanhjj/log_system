package com.nari.ruilog.common.db;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 方言改写单测：覆盖现场 SQL 里真实出现的 6 类 PG 专有写法。 */
class DbDialectTest {

    @Test
    @DisplayName("PG 分支不动原 SQL")
    void postgresKeepsSql() {
        String sql = "SELECT 1 FROM roles WHERE key=?";
        assertThat(DbDialect.adapt(sql, false)).isEqualTo(sql);
    }

    @Test
    @DisplayName("ON CONFLICT DO NOTHING → INSERT IGNORE")
    void upsertDoNothing() {
        String sql = "INSERT INTO tenants (code, name) VALUES (?, ?) ON CONFLICT (code) DO NOTHING";
        assertThat(DbDialect.adapt(sql, true))
                .isEqualTo("INSERT IGNORE INTO tenants (code, name) VALUES (?, ?)");
    }

    @Test
    @DisplayName("ON CONFLICT DO UPDATE → ON DUPLICATE KEY UPDATE，EXCLUDED 改写为 VALUES")
    void upsertDoUpdate() {
        String sql = "INSERT INTO system_params (pkey, pvalue) VALUES (?, ?) "
                + "ON CONFLICT (pkey) DO UPDATE SET pvalue=EXCLUDED.pvalue, updated_at=now()";
        assertThat(DbDialect.adapt(sql, true))
                .isEqualTo("INSERT INTO system_params (pkey, pvalue) VALUES (?, ?) "
                        + "ON DUPLICATE KEY UPDATE pvalue=VALUES(pvalue), updated_at=now()");
    }

    @Test
    @DisplayName("ILIKE → LIKE，jsonb 转换与 @> 包含查询改写")
    void ilikeAndJsonb() {
        assertThat(DbDialect.adapt("SELECT * FROM users WHERE name ILIKE ?", true))
                .isEqualTo("SELECT * FROM users WHERE name LIKE ?");
        assertThat(DbDialect.adapt("INSERT INTO dashboards (widgets) VALUES (?::jsonb)", true))
                .isEqualTo("INSERT INTO dashboards (widgets) VALUES (?)");
        assertThat(DbDialect.adapt("SELECT COUNT(*) FROM log_collectors WHERE tenant_allow @> ?::jsonb", true))
                .isEqualTo("SELECT COUNT(*) FROM log_collectors WHERE JSON_CONTAINS(tenant_allow, ?)");
    }

    @Test
    @DisplayName("interval 字面量与日期加法")
    void interval() {
        assertThat(DbDialect.adapt("SELECT now() - interval '7 day'", true))
                .isEqualTo("SELECT now() - INTERVAL 7 day");
        assertThat(DbDialect.adapt("WHERE created_at < (?::date + interval '1 day')", true))
                .isEqualTo("WHERE created_at < (DATE_ADD(?, INTERVAL 1 day))");
    }

    @Test
    @DisplayName("MySQL 保留字列名加反引号，字符串字面量不动")
    void reservedIdentifiers() {
        assertThat(DbDialect.adapt("SELECT key, match, value, action FROM t WHERE key=?", true))
                .isEqualTo("SELECT `key`, `match`, `value`, `action` FROM t WHERE `key`=?");
        assertThat(DbDialect.adapt("SELECT * FROM x WHERE action='key'", true))
                .isEqualTo("SELECT * FROM x WHERE `action`='key'");
        assertThat(DbDialect.adapt("INSERT INTO t (k) VALUES (1) ON DUPLICATE KEY UPDATE k=2", true))
                .isEqualTo("INSERT INTO t (k) VALUES (1) ON DUPLICATE KEY UPDATE k=2");
    }

    @Test
    @DisplayName("RETURNING 拆分")
    void returningSplit() {
        DbDialect.Returning r = DbDialect.splitReturning(
                "INSERT INTO dashboards (name) VALUES (?) RETURNING *");
        assertThat(r.base()).isEqualTo("INSERT INTO dashboards (name) VALUES (?)");
        assertThat(r.cols()).isEqualTo("*");
        assertThat(DbDialect.splitReturning("SELECT * FROM dashboards")).isNull();
    }
}
