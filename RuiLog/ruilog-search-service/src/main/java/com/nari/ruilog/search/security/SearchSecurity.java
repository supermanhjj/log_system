package com.nari.ruilog.search.security;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.security.InvalidTokenException;
import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.common.web.BizException;

/**
 * 检索侧鉴权：租户归属一律取自登录态，请求体里的 tenant 只当"管理员巡检意图"。
 *
 * <p>普通账号只能看本租户；平台管理员可巡检任意已启用租户，all 仅管理员可用；
 * 账号被停用/删除立即失效（每次请求现查库）。
 */
@Component
public class SearchSecurity {

    public static final String ADMIN_ROLE = "platform_admin";
    public static final List<String> ALL_SCOPES = List.of("all", "*");

    public record Identity(long id, String account, String name, String roleKey,
                           String roleName, String tenantCode, String tenantName, boolean enabled) {
    }

    private final JdbcTemplate jdbc;
    private final JwtService jwt;

    public SearchSecurity(JdbcTemplate jdbc, JwtService jwt) {
        this.jdbc = jdbc;
        this.jwt = jwt;
    }

    public Identity currentIdentity(String authorization) {
        if (authorization == null || !authorization.toLowerCase().startsWith("bearer ")) {
            throw BizException.unauthorized("未登录，请先登录");
        }
        String token = authorization.substring(7).trim();
        String sub;
        try {
            sub = String.valueOf(jwt.parse(token).get("sub"));
        } catch (InvalidTokenException | IllegalArgumentException ex) {
            throw BizException.unauthorized("登录态无效或已过期，请重新登录");
        }
        List<Identity> rows = jdbc.query("""
                SELECT u.id, u.account, u.name, u.role_key, u.enabled,
                       t.code AS tenant_code, t.name AS tenant_name, r.name AS role_name
                  FROM users u
                  JOIN tenants t ON t.id = u.tenant_id
                  JOIN roles r ON r.key = u.role_key
                 WHERE u.id = ?
                """, (rs, i) -> new Identity(
                rs.getLong("id"), rs.getString("account"), rs.getString("name"),
                rs.getString("role_key"), rs.getString("role_name"),
                rs.getString("tenant_code"), rs.getString("tenant_name"),
                rs.getBoolean("enabled")), Long.parseLong(sub));
        if (rows.isEmpty()) {
            throw BizException.unauthorized("账号已不存在，请重新登录");
        }
        Identity identity = rows.get(0);
        if (!identity.enabled()) {
            throw BizException.unauthorized("账号已被停用，请联系管理员");
        }
        return identity;
    }

    public boolean isAdmin(Identity identity) {
        return identity != null && ADMIN_ROLE.equals(identity.roleKey());
    }

    public String resolveTenant(Identity identity, String requested) {
        String req = requested == null ? "" : requested.trim();
        String own = identity.tenantCode();
        if (ALL_SCOPES.contains(req)) {
            if (!isAdmin(identity)) {
                throw BizException.forbidden("无权跨租户查询全部租户日志");
            }
            return "all";
        }
        if (!isAdmin(identity)) {
            if (!req.isEmpty() && !req.equals(own)) {
                throw BizException.forbidden("无权访问其他租户的日志");
            }
            return own;
        }
        if (req.isEmpty()) {
            return own;
        }
        if (jdbc.query("SELECT 1 FROM tenants WHERE code=? AND enabled", rs -> rs.next() ? 1 : 0, req) == 0) {
            throw BizException.notFound("租户「" + req + "」不存在或已停用");
        }
        return req;
    }

    /** 已启用租户的编码/名称清单，用于虚拟字段 tenant ↔ 物理字段 tenant_id 翻译。 */
    public List<Map<String, String>> tenantDirectory() {
        List<Map<String, String>> out = new ArrayList<>();
        try {
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT code, name FROM tenants WHERE enabled ORDER BY id")) {
                Map<String, String> item = new LinkedHashMap<>();
                item.put("code", String.valueOf(row.get("code")));
                item.put("name", String.valueOf(row.get("name")));
                out.add(item);
            }
        } catch (RuntimeException ex) {
            return new ArrayList<>();
        }
        return out;
    }
}
