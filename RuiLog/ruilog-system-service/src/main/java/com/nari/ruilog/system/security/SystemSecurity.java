package com.nari.ruilog.system.security;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.security.InvalidTokenException;
import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.common.web.BizException;

/**
 * 管理面鉴权：Token 里只有 sub，权限每次现查库，做到改权限立即生效（与 Python 版一致）。
 */
@Component
public class SystemSecurity {

    public record CurrentUser(
            long id,
            String account,
            String name,
            String roleKey,
            String roleName,
            String tenantCode,
            String tenantName,
            boolean enabled,
            String passwordHash,
            OffsetDateTime lastLoginAt,
            long tokenVersion) {
    }

    private final JdbcTemplate jdbc;
    private final JwtService jwt;

    public SystemSecurity(JdbcTemplate jdbc, JwtService jwt) {
        this.jdbc = jdbc;
        this.jwt = jwt;
    }

    public CurrentUser currentUser(String authorization) {
        String token = bearer(authorization);
        String sub;
        long tokenVersion;
        try {
            Map<String, Object> claims = jwt.parse(token);
            sub = String.valueOf(claims.get("sub"));
            tokenVersion = JwtService.tokenVersion(claims);
        } catch (InvalidTokenException | IllegalArgumentException ex) {
            throw BizException.unauthorized("登录态无效或已过期，请重新登录");
        }
        List<CurrentUser> rows = jdbc.query("""
                SELECT u.id, u.account, u.name, u.role_key, u.enabled, u.password_hash,
                       u.last_login_at, u.token_version,
                       t.code AS tenant_code, t.name AS tenant_name, r.name AS role_name
                  FROM users u
                  JOIN tenants t ON t.id = u.tenant_id
                  JOIN roles r ON r.key = u.role_key
                 WHERE u.id = ?
                """, (rs, i) -> new CurrentUser(
                rs.getLong("id"),
                rs.getString("account"),
                rs.getString("name"),
                rs.getString("role_key"),
                rs.getString("role_name"),
                rs.getString("tenant_code"),
                rs.getString("tenant_name"),
                rs.getBoolean("enabled"),
                rs.getString("password_hash"),
                rs.getObject("last_login_at", OffsetDateTime.class),
                rs.getLong("token_version")), Long.parseLong(sub));
        if (rows.isEmpty()) {
            throw BizException.unauthorized("账号已不存在，请重新登录");
        }
        CurrentUser user = rows.get(0);
        if (tokenVersion != user.tokenVersion()) {
            throw BizException.unauthorized("登录态已失效，请重新登录");
        }
        if (!user.enabled()) {
            throw BizException.unauthorized("账号已被停用，请联系管理员");
        }
        return user;
    }

    /** 有权限则放行，否则 403；语义同 Python 的 require(resource, action)。 */
    public CurrentUser require(String authorization, String resource, String action) {
        CurrentUser user = currentUser(authorization);
        Boolean allowed = jdbc.query(
                "SELECT 1 FROM permissions WHERE role_key=? AND resource=? AND action=? LIMIT 1",
                rs -> rs.next() ? Boolean.TRUE : Boolean.FALSE, user.roleKey(), resource, action);
        if (!Boolean.TRUE.equals(allowed)) {
            throw BizException.forbidden("没有权限执行该操作");
        }
        return user;
    }

    /** 满足任一 (resource, action) 即放行，对应 Python 的 require_any。 */
    public CurrentUser requireAny(String authorization, String[]... pairs) {
        CurrentUser user = currentUser(authorization);
        for (String[] pair : pairs) {
            Boolean allowed = jdbc.query(
                    "SELECT 1 FROM permissions WHERE role_key=? AND resource=? AND action=? LIMIT 1",
                    rs -> rs.next() ? Boolean.TRUE : Boolean.FALSE, user.roleKey(), pair[0], pair[1]);
            if (Boolean.TRUE.equals(allowed)) {
                return user;
            }
        }
        throw BizException.forbidden("没有权限执行该操作");
    }

    public List<String> permissions(String roleKey) {
        return jdbc.queryForList(
                "SELECT resource, action FROM permissions WHERE role_key=? ORDER BY resource, action",
                roleKey).stream().map(r -> r.get("resource") + ":" + r.get("action")).toList();
    }

    private String bearer(String authorization) {
        if (authorization == null || !authorization.toLowerCase().startsWith("bearer ")) {
            throw BizException.unauthorized("未登录，请先登录");
        }
        return authorization.substring(7).trim();
    }
}
