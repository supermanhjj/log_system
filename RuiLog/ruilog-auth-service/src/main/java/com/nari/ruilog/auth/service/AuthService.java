package com.nari.ruilog.auth.service;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.nari.ruilog.auth.repo.AuthRepository;
import com.nari.ruilog.auth.repo.AuthRepository.UserRow;
import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.common.security.PasswordService;
import com.nari.ruilog.common.web.BizException;

import com.nari.ruilog.common.security.InvalidTokenException;

/**
 * 登录、当前用户、登出、改密。失败语义与 Python 版逐条对齐：
 * 400 空账号/密码；401 账号不存在或密码错；403 停用或租户不匹配。
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final DateTimeFormatter CST =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

    private final AuthRepository repo;
    private final PasswordService passwords;
    private final JwtService jwt;

    public AuthService(AuthRepository repo, PasswordService passwords, JwtService jwt) {
        this.repo = repo;
        this.passwords = passwords;
        this.jwt = jwt;
    }

    public record LoginRequest(String account, String password, String tenant, Boolean remember) {
    }

    public record ChangePwdRequest(String oldPassword, String newPassword) {
    }

    public Map<String, Object> tenants() {
        List<Map<String, Object>> items = repo.listTenants().stream()
                .map(r -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("code", r.get("code"));
                    m.put("name", r.get("name"));
                    return m;
                })
                .toList();
        return Map.of("items", items);
    }

    public Map<String, Object> login(LoginRequest req, String ip) {
        String account = req.account() == null ? "" : req.account().trim().toLowerCase();
        String password = req.password() == null ? "" : req.password();
        if (account.isEmpty() || password.isEmpty()) {
            throw BizException.badRequest("请输入账号与密码");
        }

        UserRow user = repo.findByAccount(account);
        if (user == null || !passwords.matches(password, user.passwordHash())) {
            // 账号不存在与密码错误统一为同一句话，避免账号枚举
            audit(null, "登录失败", "账号或密码错误", ip, "failed", account, account);
            throw BizException.unauthorized("账号或密码错误，请重新输入");
        }
        if (!user.enabled()) {
            audit(user, "登录失败", "账号已停用", ip, "failed", null, null);
            throw BizException.forbidden("该账号未开通平台权限，请联系管理员");
        }

        String wantTenant = req.tenant() == null ? "" : req.tenant().trim();
        if (!wantTenant.isEmpty() && !wantTenant.equals(user.tenantCode())) {
            audit(user, "登录失败", "租户不匹配（选择 " + wantTenant + "）", ip, "failed", null, null);
            throw BizException.forbidden(
                    "该账号不属于所选租户，请联系管理员（账号所属：" + user.tenantName() + "）");
        }

        repo.touchLastLogin(user.id(), ip);
        OffsetDateTime fresh = repo.selectLastLogin(user.id());
        audit(user, "登录", "平台 Web 端", ip, "success", null, null);
        Map<String, Object> token = jwt.createToken(Map.of(
                "id", user.id(),
                "account", user.account(),
                "name", user.name(),
                "role_key", user.roleKey(),
                "tenant_code", user.tenantCode()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("token", token.get("token"));
        body.put("tokenType", "bearer");
        body.put("expiresIn", token.get("expiresIn"));
        body.put("expiresAt", token.get("expiresAt"));
        body.put("user", userPayload(user, fresh));
        body.put("permissions", repo.permissionsForRole(user.roleKey()));
        body.put("message", "登录成功，正在进入运行总览");
        body.put("note", "登录态有效期 " + (jwt.expireMinutes() / 60) + " 小时（ACCESS_TOKEN_EXPIRE_MINUTES）");
        return body;
    }

    public Map<String, Object> me(String authorization) {
        UserRow user = currentUser(authorization);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("user", userPayload(user, user.lastLoginAt()));
        body.put("permissions", repo.permissionsForRole(user.roleKey()));
        body.put("passwordRule", PasswordService.PWD_RULE);
        return body;
    }

    public Map<String, Object> logout(String authorization, String ip) {
        UserRow user = currentUser(authorization);
        audit(user, "登出", "平台 Web 端", ip, "success", null, null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("message", "已退出登录");
        return body;
    }

    public Map<String, Object> changePassword(ChangePwdRequest req, String authorization, String ip) {
        UserRow user = currentUser(authorization);
        String oldPwd = req.oldPassword() == null ? "" : req.oldPassword();
        String newPwd = req.newPassword() == null ? "" : req.newPassword();
        if (!passwords.matches(oldPwd, user.passwordHash())) {
            throw BizException.badRequest("原密码不正确");
        }
        String err = passwords.validate(newPwd);
        if (err != null) {
            throw BizException.badRequest(err);
        }
        if (oldPwd.equals(newPwd)) {
            throw BizException.badRequest("新密码不能与原密码相同");
        }
        repo.updatePassword(user.id(), passwords.hash(newPwd));
        audit(user, "修改密码", "本人账号", ip, "success", null, null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("message", "密码已修改，下次登录请使用新密码");
        return body;
    }

    /** 按 Token 里的 sub 现查库：账号被停用或删除时旧 Token 立即失效。 */
    public UserRow currentUser(String authorization) {
        String token = bearer(authorization);
        String sub;
        try {
            sub = String.valueOf(jwt.parse(token).get("sub"));
        } catch (InvalidTokenException | IllegalArgumentException ex) {
            throw BizException.unauthorized("登录态无效或已过期，请重新登录");
        }
        UserRow user = repo.findById(Long.parseLong(sub));
        if (user == null) {
            throw BizException.unauthorized("账号已不存在，请重新登录");
        }
        if (!user.enabled()) {
            throw BizException.unauthorized("账号已被停用，请联系管理员");
        }
        return user;
    }

    private String bearer(String authorization) {
        if (authorization == null || !authorization.toLowerCase().startsWith("bearer ")) {
            throw BizException.unauthorized("未登录，请先登录");
        }
        return authorization.substring(7).trim();
    }

    private Map<String, Object> userPayload(UserRow user, OffsetDateTime lastLogin) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", user.id());
        m.put("account", user.account());
        m.put("name", user.name());
        m.put("roleKey", user.roleKey());
        m.put("roleName", user.roleName());
        m.put("tenant", user.tenantCode());
        m.put("tenantName", user.tenantName());
        m.put("lastLogin", lastLogin == null ? null : CST.format(lastLogin));
        return m;
    }

    private void audit(UserRow user, String action, String target, String ip, String result,
                       String accountFallback, String nameFallback) {
        try {
            repo.insertAudit(
                    user == null ? null : user.tenantCode(),
                    user == null ? null : user.id(),
                    user == null ? (nameFallback == null ? "" : nameFallback) : user.name(),
                    user == null ? (accountFallback == null ? "" : accountFallback) : user.account(),
                    action, target, "{}", ip, result);
        } catch (Exception ex) {
            log.warn("审计日志写入失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }
}
