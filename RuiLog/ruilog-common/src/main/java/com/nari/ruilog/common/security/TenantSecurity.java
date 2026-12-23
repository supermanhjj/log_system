package com.nari.ruilog.common.security;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;

import com.nari.ruilog.common.web.BizException;

/**
 * 租户级鉴权基类（search / dashboard / alarm / ai / agent 共用）。
 *
 * <p>租户归属一律取自登录态，请求体里的 tenant 只当"管理员巡检意图"：
 * 普通账号只能看本租户；平台管理员可巡检任意已启用租户，all 仅管理员可用；
 * Token 吊销在 auth/system 服务即时查库校验；本基类承载的业务服务使用短缓存，
 * 最长 {@code IDENTITY_CACHE_SECONDS}（默认 5 秒，启动时读取、修改需重启；0=每次查库）收敛；
 * 账号被停用/删除同理。身份查询走短缓存，避免检索/列表每个请求都查 users+tenants+roles。
 *
 * <p>刻意不加 {@code @Component}：common 被所有服务扫描，加了会在没有 JdbcTemplate
 * 的服务里连带失败。各服务用自己的薄子类声明为 Bean。
 */
public class TenantSecurity {

    public static final String ADMIN_ROLE = "platform_admin";
    public static final List<String> ALL_SCOPES = List.of("all", "*");

    public record Identity(long id, String account, String name, String roleKey,
                           String roleName, String tenantCode, String tenantName, boolean enabled) {
    }

    private final JdbcTemplate jdbc;
    private final JwtService jwt;

    public TenantSecurity(JdbcTemplate jdbc, JwtService jwt) {
        this.jdbc = jdbc;
        this.jwt = jwt;
    }

    /** 身份短缓存：检索/列表每个请求都要查一次 users+tenants+roles，高 QPS 下是隐性瓶颈。 */
    private final java.util.Map<Long, CachedIdentity> identityCache = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long IDENTITY_TTL_MS = Math.max(0, (long) (Double.parseDouble(identityTtl()) * 1000));

    private static String identityTtl() {
        String v = com.nari.ruilog.common.config.RuntimeConfig.get("IDENTITY_CACHE_SECONDS");
        if (v == null || v.isBlank()) {
            v = System.getenv().getOrDefault("IDENTITY_CACHE_SECONDS", "5");
        }
        return v;
    }

    private record CachedIdentity(Identity identity, long tokenVersion, long at) {
    }

    private record LoadedIdentity(Identity identity, long tokenVersion) {
    }

    public Identity currentIdentity(String authorization) {
        if (authorization == null || !authorization.toLowerCase().startsWith("bearer ")) {
            throw BizException.unauthorized("未登录，请先登录");
        }
        String token = authorization.substring(7).trim();
        Map<String, Object> claims;
        long uid;
        long tokenVersion;
        try {
            claims = jwt.parse(token);
            uid = Long.parseLong(String.valueOf(claims.get("sub")));
            tokenVersion = JwtService.tokenVersion(claims);
        } catch (InvalidTokenException | IllegalArgumentException ex) {
            throw BizException.unauthorized("登录态无效或已过期，请重新登录");
        }
        long now = System.currentTimeMillis();
        CachedIdentity hit = identityCache.get(uid);
        if (hit != null && IDENTITY_TTL_MS > 0 && now - hit.at() < IDENTITY_TTL_MS) {
            if (tokenVersion == hit.tokenVersion()) {
                if (!hit.identity().enabled()) {
                    throw BizException.unauthorized("账号已被停用，请联系管理员");
                }
                return hit.identity();
            }
            // 缓存中的版本落后于 Token：移除后现查库，由数据库版本做最终判定
            identityCache.remove(uid);
        }
        List<LoadedIdentity> rows = jdbc.query("""
                SELECT u.id, u.account, u.name, u.role_key, u.enabled, u.token_version,
                       t.code AS tenant_code, t.name AS tenant_name, r.name AS role_name
                  FROM users u
                  JOIN tenants t ON t.id = u.tenant_id
                  JOIN roles r ON r.key = u.role_key
                 WHERE u.id = ?
                """, (rs, i) -> new LoadedIdentity(new Identity(
                rs.getLong("id"), rs.getString("account"), rs.getString("name"),
                rs.getString("role_key"), rs.getString("role_name"),
                rs.getString("tenant_code"), rs.getString("tenant_name"),
                rs.getBoolean("enabled")), rs.getLong("token_version")), uid);
        if (rows.isEmpty()) {
            throw BizException.unauthorized("账号已不存在，请重新登录");
        }
        LoadedIdentity loaded = rows.get(0);
        if (tokenVersion != loaded.tokenVersion()) {
            identityCache.remove(uid);
            throw BizException.unauthorized("登录态已失效，请重新登录");
        }
        Identity identity = loaded.identity();
        if (!identity.enabled()) {
            identityCache.remove(uid);
            throw BizException.unauthorized("账号已被停用，请联系管理员");
        }
        identityCache.put(uid, new CachedIdentity(identity, loaded.tokenVersion(), now));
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
