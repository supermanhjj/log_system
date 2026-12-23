package com.nari.ruilog.ingest.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.nari.ruilog.common.security.InvalidTokenException;
import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.db.IngestDb;

/**
 * 租户鉴权：服务端强制隔离（与 auth-service / system-service 共用同一套 JWT）。
 *
 * <p>原则（商用口径，与 Python authz.py 一致）：
 * <ol>
 *   <li>租户归属一律取自登录态现查 users/tenants，绝不相信请求体里的 tenant</li>
 *   <li>普通账号只能访问自己租户；平台管理员可巡检任意已启用租户，all 表示跨租户</li>
 *   <li>未知租户不静默落到默认租户：查询 404，写入直接拒收（无兜底桶）</li>
 * </ol>
 */
@Component
public class IngestSecurity {

    public static final String ADMIN_ROLE = "platform_admin";
    public static final List<String> ALL_SCOPES = List.of("all", "*");

    public record Identity(long id, String account, String name, String roleKey,
                           String roleName, String tenantCode, String tenantName, boolean enabled,
                           long tokenVersion) {
    }

    private final IngestDb db;
    private final JwtService jwt;
    private final String apiKeys;

    public IngestSecurity(IngestDb db, JwtService jwt) {
        this.db = db;
        this.jwt = jwt;
        this.apiKeys = Env.get("INGEST_API_KEYS", "");
    }

    private static String bearer(String authorization) {
        if (authorization == null || !authorization.toLowerCase().startsWith("bearer ")) {
            throw BizException.unauthorized("未登录，请先登录");
        }
        return authorization.substring(7).trim();
    }

    /** 解析并校验当前登录身份（每次现查库，停用/删除立即生效）。 */
    public Identity currentIdentity(String authorization) {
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
        List<Identity> rows = db.jdbc().query("""
                SELECT u.id, u.account, u.name, u.role_key, u.enabled, u.token_version,
                       t.code AS tenant_code, t.name AS tenant_name, r.name AS role_name
                  FROM users u
                  JOIN tenants t ON t.id = u.tenant_id
                  JOIN roles r ON r.key = u.role_key
                 WHERE u.id = ?
                """, (rs, i) -> new Identity(
                rs.getLong("id"), rs.getString("account"), rs.getString("name"),
                rs.getString("role_key"), rs.getString("role_name"),
                rs.getString("tenant_code"), rs.getString("tenant_name"),
                rs.getBoolean("enabled"), rs.getLong("token_version")), Long.parseLong(sub));
        if (rows.isEmpty()) {
            throw BizException.unauthorized("账号已不存在，请重新登录");
        }
        Identity identity = rows.get(0);
        if (tokenVersion != identity.tokenVersion()) {
            throw BizException.unauthorized("登录态已失效，请重新登录");
        }
        if (!identity.enabled()) {
            throw BizException.unauthorized("账号已被停用，请联系管理员");
        }
        return identity;
    }

    public boolean isAdmin(Identity identity) {
        return identity != null && ADMIN_ROLE.equals(identity.roleKey());
    }

    /** 计算本次请求实际生效的租户；越权 403，未知租户 404。 */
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
        if (!tenantEnabled(req)) {
            throw BizException.notFound("租户「" + req + "」不存在或已停用");
        }
        return req;
    }

    /** 写入端租户解析：返回空串表示无法归属（调用方应拒收并计数）。 */
    public String resolveIngestTenant(Identity identity, String requested) {
        String req = requested == null ? "" : requested.trim();
        String own = identity.tenantCode();
        String target = req.isEmpty() ? own : req;
        if (!tenantEnabled(target)) {
            return "";
        }
        if (!isAdmin(identity) && !target.equals(own)) {
            throw BizException.forbidden("无权向其他租户写入日志");
        }
        return target;
    }

    public boolean tenantEnabled(String code) {
        try {
            return !db.query("SELECT 1 FROM tenants WHERE code=? AND enabled", code).isEmpty();
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** 环境变量 API Key → 租户（机器接入：租户绑在凭证上，与请求体无关）。 */
    public String tenantByApiKey(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        for (String pair : apiKeys.split(",")) {
            int idx = pair.indexOf('=');
            if (idx <= 0) {
                continue;
            }
            String k = pair.substring(0, idx).trim();
            String t = pair.substring(idx + 1).trim();
            if (!k.isEmpty() && !t.isEmpty()
                    && MessageDigest.isEqual(k.getBytes(StandardCharsets.UTF_8), key.trim().getBytes(StandardCharsets.UTF_8))) {
                return t;
            }
        }
        return null;
    }
}
