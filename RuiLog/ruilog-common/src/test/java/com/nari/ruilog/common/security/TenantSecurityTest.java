package com.nari.ruilog.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import com.nari.ruilog.common.web.BizException;

class TenantSecurityTest {

    private static final long UID = 7L;

    private static JwtService jwt() {
        return new JwtService("unit-test-secret-0123456789", "HS256", 1440, true);
    }

    private static String token(JwtService jwt, long version) {
        return "Bearer " + jwt.createToken(Map.of(
                "id", UID,
                "account", "alice",
                "name", "Alice",
                "role_key", "platform_admin",
                "tenant_code", "t1",
                "token_version", version)).get("token");
    }

    private static JdbcTemplate jdbc(AtomicLong dbVersion, AtomicBoolean enabled, AtomicInteger queries) {
        ResultSet rs = mock(ResultSet.class);
        try {
            when(rs.getLong("id")).thenReturn(UID);
            when(rs.getString("account")).thenReturn("alice");
            when(rs.getString("name")).thenReturn("Alice");
            when(rs.getString("role_key")).thenReturn("platform_admin");
            when(rs.getString("role_name")).thenReturn("平台管理员");
            when(rs.getString("tenant_code")).thenReturn("t1");
            when(rs.getString("tenant_name")).thenReturn("租户一");
            when(rs.getBoolean("enabled")).thenAnswer(inv -> enabled.get());
            when(rs.getLong("token_version")).thenAnswer(inv -> dbVersion.get());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        return new JdbcTemplate() {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
                queries.incrementAndGet();
                try {
                    return List.of(rowMapper.mapRow(rs, 0));
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
            }
        };
    }

    @Test
    void cacheHitDoesNotQueryDatabaseAgain() {
        JwtService jwt = jwt();
        AtomicLong dbVersion = new AtomicLong(0);
        AtomicBoolean enabled = new AtomicBoolean(true);
        AtomicInteger queries = new AtomicInteger();
        TenantSecurity security = new TenantSecurity(jdbc(dbVersion, enabled, queries), jwt);
        String token = token(jwt, 0);

        assertThat(security.currentIdentity(token).account()).isEqualTo("alice");
        assertThat(security.currentIdentity(token).tenantCode()).isEqualTo("t1");
        assertThat(queries.get()).isEqualTo(1);
    }

    @Test
    void newerTokenRefreshesCacheAndOldTokenIsRejected() {
        JwtService jwt = jwt();
        AtomicLong dbVersion = new AtomicLong(0);
        AtomicBoolean enabled = new AtomicBoolean(true);
        AtomicInteger queries = new AtomicInteger();
        TenantSecurity security = new TenantSecurity(jdbc(dbVersion, enabled, queries), jwt);
        String oldToken = token(jwt, 0);
        assertThat(security.currentIdentity(oldToken).account()).isEqualTo("alice");

        // 模拟登出/改密后数据库版本递增：新 Token 触发缓存刷新，旧 Token 再请求应被拒绝。
        dbVersion.set(1);
        String newToken = token(jwt, 1);
        assertThat(security.currentIdentity(newToken).account()).isEqualTo("alice");
        assertThat(queries.get()).isEqualTo(2);
        assertThatThrownBy(() -> security.currentIdentity(oldToken))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("登录态已失效");
    }

    @Test
    void disabledAccountIsRejected() {
        JwtService jwt = jwt();
        AtomicLong dbVersion = new AtomicLong(0);
        AtomicBoolean enabled = new AtomicBoolean(false);
        AtomicInteger queries = new AtomicInteger();
        TenantSecurity security = new TenantSecurity(jdbc(dbVersion, enabled, queries), jwt);

        assertThatThrownBy(() -> security.currentIdentity(token(jwt, 0)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("账号已被停用");
    }
}