package com.nari.ruilog.auth.repo;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * 认证数据访问。表由 system-service 建并拥有，本服务只查询 + 两处必要写入
 * （last_login、audit_log），与 Python 版表归属约定一致。
 */
@Repository
public class AuthRepository {

    private final JdbcTemplate jdbc;

    public AuthRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record UserRow(
            long id,
            String account,
            String name,
            String roleKey,
            String roleName,
            String passwordHash,
            boolean enabled,
            String tenantCode,
            String tenantName,
            OffsetDateTime lastLoginAt,
            String lastLoginIp,
            long tokenVersion) {
    }

    private static final RowMapper<UserRow> USER_MAPPER = (ResultSet rs, int i) -> new UserRow(
            rs.getLong("id"),
            rs.getString("account"),
            rs.getString("name"),
            rs.getString("role_key"),
            rs.getString("role_name"),
            rs.getString("password_hash"),
            rs.getBoolean("enabled"),
            rs.getString("tenant_code"),
            rs.getString("tenant_name"),
            rs.getObject("last_login_at", OffsetDateTime.class),
            rs.getString("last_login_ip"),
            rs.getLong("token_version"));

    private static final String USER_SELECT = """
            SELECT u.id, u.account, u.name, u.role_key, u.password_hash, u.enabled,
                   u.last_login_at, u.last_login_ip, u.token_version,
                   t.code AS tenant_code, t.name AS tenant_name, r.name AS role_name
              FROM users u
              JOIN tenants t ON t.id = u.tenant_id
              JOIN roles r ON r.key = u.role_key
            """;

    public UserRow findByAccount(String account) {
        List<UserRow> rows = jdbc.query(USER_SELECT + " WHERE u.account = ?", USER_MAPPER, account);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public UserRow findById(long id) {
        List<UserRow> rows = jdbc.query(USER_SELECT + " WHERE u.id = ?", USER_MAPPER, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Map<String, Object>> listTenants() {
        return jdbc.queryForList("SELECT code, name FROM tenants WHERE enabled ORDER BY id");
    }

    public List<String> permissionsForRole(String roleKey) {
        return jdbc.queryForList(
                "SELECT resource, action FROM permissions WHERE role_key=? ORDER BY resource, action",
                roleKey).stream()
                .map(r -> r.get("resource") + ":" + r.get("action"))
                .toList();
    }

    public void touchLastLogin(long userId, String ip) {
        jdbc.update("UPDATE users SET last_login_at=now(), last_login_ip=? WHERE id=?", ip, userId);
    }

    public OffsetDateTime selectLastLogin(long userId) {
        List<OffsetDateTime> rows = jdbc.query(
                "SELECT last_login_at FROM users WHERE id=?",
                (rs, i) -> rs.getObject(1, OffsetDateTime.class), userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void updatePassword(long userId, String hash) {
        jdbc.update("UPDATE users SET password_hash=?, token_version=token_version+1, updated_at=now() WHERE id=?",
                hash, userId);
    }

    /** 登出等场景只递增版本，不修改其他字段。 */
    public void bumpTokenVersion(long userId) {
        jdbc.update("UPDATE users SET token_version=token_version+1, updated_at=now() WHERE id=?", userId);
    }

    /** 登录安全参数读取；表不存在或查询失败由调用方回落默认值。 */
    public List<Map<String, Object>> loginSecurityParams(String... keys) {
        String placeholders = String.join(",", java.util.Collections.nCopies(keys.length, "?"));
        return jdbc.queryForList(
                "SELECT pkey, pvalue FROM system_params WHERE pkey IN (" + placeholders + ")",
                (Object[]) keys);
    }

    /** 审计写入失败不阻断业务，由调用方兜住异常。 */
    public void insertAudit(String tenantCode, Long userId, String userName, String account,
                            String action, String target, String detailJson, String ip, String result) {
        jdbc.update("""
                INSERT INTO audit_log (tenant_id, user_id, user_name, account,
                                       action, target, detail, ip, result)
                VALUES ((SELECT id FROM tenants WHERE code=?), ?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                """, tenantCode, userId, userName, account, action, target, detailJson, ip, result);
    }
}
