package com.nari.ruilog.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

/** 两步法拆解：解析、UPDATE/RETURNING 生成、不可解析形态必须显式报错。 */
class UpsertStatementTest {

    @Test
    @DisplayName("DO NOTHING 带冲突目标")
    void doNothing() {
        UpsertStatement up = UpsertStatement.parse(
                "INSERT INTO tenants (code, name) VALUES (?, ?) ON CONFLICT (code) DO NOTHING");
        assertThat(up.table()).isEqualTo("tenants");
        assertThat(up.conflictColumns()).containsExactly("code");
        assertThat(up.doNothing()).isTrue();
        assertThat(up.insertStatement().sql())
                .isEqualTo("INSERT INTO tenants (code, name) VALUES (?, ?)");
    }

    @Test
    @DisplayName("DO UPDATE + RETURNING：UPDATE 复用插入值，RETURNING 保留")
    void doUpdateWithReturning() {
        String sql = "INSERT INTO saved_views (tenant_id, owner, name, payload) VALUES (?, ?, ?, ?::jsonb) "
                + "ON CONFLICT (tenant_id, owner, name) DO UPDATE SET payload=EXCLUDED.payload, "
                + "updated_at=now() RETURNING *";
        UpsertStatement up = UpsertStatement.parse(sql);
        assertThat(up.conflictColumns()).containsExactly("tenant_id", "owner", "name");
        assertThat(up.returning()).isEqualTo("*");

        UpsertStatement.SqlArgs upd = up.updateStatement(new Object[] {"t1", "u1", "v1", "{}"});
        assertThat(upd.sql()).isEqualTo("UPDATE saved_views SET payload = ?::jsonb, updated_at = now() "
                + "WHERE tenant_id = ? AND owner = ? AND name = ? RETURNING *");
        assertThat(upd.args()).containsExactly("{}", "t1", "u1", "v1");

        assertThat(up.insertStatement().sql()).isEqualTo(
                "INSERT INTO saved_views (tenant_id, owner, name, payload) VALUES (?, ?, ?, ?::jsonb) "
                        + "RETURNING *");
    }

    @Test
    @DisplayName("SET 里的 CASE WHEN 与表名限定都能处理")
    void caseWhenAndQualifiedColumn() {
        String sql = "INSERT INTO log_collectors (code, key_hash) VALUES (?, ?) "
                + "ON CONFLICT (code) DO UPDATE SET "
                + "key_hash = CASE WHEN EXCLUDED.key_hash = '' THEN log_collectors.key_hash "
                + "ELSE EXCLUDED.key_hash END";
        UpsertStatement up = UpsertStatement.parse(sql);
        UpsertStatement.SqlArgs upd = up.updateStatement(new Object[] {"c1", ""});
        assertThat(upd.sql()).isEqualTo("UPDATE log_collectors SET "
                + "key_hash = CASE WHEN ? = '' THEN key_hash ELSE ? END WHERE code = ?");
        assertThat(upd.args()).containsExactly("", "", "c1");
    }

    @Test
    @DisplayName("多行 VALUES / INSERT…SELECT 必须显式报错，不能猜")
    void unsupportedForms() {
        assertThatThrownBy(() -> UpsertStatement.parse(
                "INSERT INTO t (a) VALUES (?), (?) ON CONFLICT (a) DO NOTHING"))
                .isInstanceOf(UpsertStatement.Unsupported.class)
                .hasMessageContaining("多行 VALUES");
        assertThatThrownBy(() -> UpsertStatement.parse(
                "INSERT INTO t (a) SELECT a FROM s ON CONFLICT (a) DO NOTHING"))
                .isInstanceOf(UpsertStatement.Unsupported.class)
                .hasMessageContaining("INSERT ... SELECT");
    }

    @Test
    @DisplayName("ON CONFLICT → ON DUPLICATE KEY UPDATE（GaussDB 第二档）")
    void duplicateKeyRewrite() {
        assertThat(DbDialect.toDuplicateKey(
                "INSERT INTO system_params (pkey, pvalue) VALUES (?, ?) "
                        + "ON CONFLICT (pkey) DO UPDATE SET pvalue=EXCLUDED.pvalue"))
                .isEqualTo("INSERT INTO system_params (pkey, pvalue) VALUES (?, ?) "
                        + "ON DUPLICATE KEY UPDATE pvalue=VALUES(pvalue)");
        assertThat(DbDialect.toDuplicateKey(
                "INSERT INTO tenants (code, name) VALUES (?, ?) ON CONFLICT (code) DO NOTHING"))
                .isEqualTo("INSERT INTO tenants (code, name) VALUES (?, ?) "
                        + "ON DUPLICATE KEY UPDATE code = code");
    }

    @Test
    @DisplayName("唯一约束名从 PG / MySQL 报错里取")
    void constraintName() {
        assertThat(UniqueConstraintIndex.constraintName(new DuplicateKeyException(
                "duplicate key value violates unique constraint \"log_collectors_code_key\"")))
                .isEqualTo("log_collectors_code_key");
        assertThat(UniqueConstraintIndex.constraintName(new DuplicateKeyException(
                "Duplicate entry 'x' for key 'log_collectors.uk_code'")))
                .isEqualTo("log_collectors.uk_code");
        assertThat(UniqueConstraintIndex.constraintName(
                new SQLException("connection reset"))).isNull();
    }

    @Test
    @DisplayName("能力三态与方言判定")
    void statusAndDialect() {
        assertThat(CapabilityStatus.parse("true")).isEqualTo(CapabilityStatus.SUPPORTED);
        assertThat(CapabilityStatus.parse("0")).isEqualTo(CapabilityStatus.UNSUPPORTED);
        assertThat(CapabilityStatus.parse("weird")).isEqualTo(CapabilityStatus.UNKNOWN);
        assertThat(CapabilityStatus.SUPPORTED.supported()).isTrue();

        assertThat(DbDialectType.of("mysql", "polardb")).isEqualTo(DbDialectType.MYSQL);
        assertThat(DbDialectType.of("gaussdb", "gaussdb")).isEqualTo(DbDialectType.GAUSSDB);
        assertThat(DbDialectType.of("postgres", "polardb")).isEqualTo(DbDialectType.POSTGRES);
    }
}