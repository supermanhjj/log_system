package com.nari.ruilog.system.web;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.common.security.PasswordService;
import com.nari.ruilog.common.util.TimeFmt;
import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.common.web.ClientIp;
import com.nari.ruilog.system.audit.AuditService;
import com.nari.ruilog.system.security.SystemSecurity;
import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;

import jakarta.servlet.http.HttpServletRequest;

/** 用户管理：列表、导出、新建、修改、启停、重置密码、批量操作。 */
@RestController
public class UserController {

    private static final String SELECT_USER = """
            SELECT u.id, u.account, u.name, u.role_key, r.name AS role_name,
                   t.code AS tenant, t.name AS tenant_name, u.phone, u.email,
                   u.enabled, u.is_builtin, u.last_login_at, u.last_login_ip, u.created_at
              FROM users u
              JOIN roles r ON r.key = u.role_key
              JOIN tenants t ON t.id = u.tenant_id
            """;

    private final JdbcTemplate jdbc;
    private final SystemSecurity security;
    private final PasswordService passwords;
    private final AuditService audit;

    public UserController(JdbcTemplate jdbc, SystemSecurity security,
                          PasswordService passwords, AuditService audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.passwords = passwords;
        this.audit = audit;
    }

    public record UserIn(String account, String name, String password, String roleKey,
                         String tenant, String phone, String email, Boolean enabled) {
    }

    public record EnabledIn(boolean enabled) {
    }

    public record BatchEnabledIn(List<Long> ids, boolean enabled) {
    }

    public record BatchIdsIn(List<Long> ids) {
    }

    @GetMapping("/users")
    public Map<String, Object> list(
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(defaultValue = "") String role,
            @RequestParam(defaultValue = "") String tenant,
            @RequestParam(defaultValue = "") String enabled,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        CurrentUser user = security.require(authorization, "user", "view");
        if (page < 1) {
            throw BizException.badRequest("page 必须大于 0");
        }
        if (pageSize < 1 || pageSize > 200) {
            throw BizException.badRequest("pageSize 取值范围 1-200");
        }

        List<Object> args = new ArrayList<>();
        String cond = filter(keyword, role, tenant, enabled, user, args);
        Long total = jdbc.queryForObject(
                "SELECT count(*) FROM users u JOIN tenants t ON t.id=u.tenant_id WHERE " + cond,
                Long.class, args.toArray());

        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(pageSize);
        pageArgs.add((page - 1) * pageSize);
        List<Map<String, Object>> items = jdbc.query(
                SELECT_USER + " WHERE " + cond + " ORDER BY u.id LIMIT ? OFFSET ?",
                (rs, i) -> rowUser(rs.getLong("id"), rs.getString("account"), rs.getString("name"),
                        rs.getString("role_key"), rs.getString("role_name"), rs.getString("tenant"),
                        rs.getString("tenant_name"), rs.getString("phone"), rs.getString("email"),
                        rs.getBoolean("enabled"), rs.getBoolean("is_builtin"),
                        rs.getObject("last_login_at"),
                        rs.getString("last_login_ip"),
                        rs.getObject("created_at")),
                pageArgs.toArray());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("total", total == null ? 0 : total);
        body.put("page", page);
        body.put("pageSize", pageSize);
        return body;
    }

    @GetMapping("/users/export.csv")
    public ResponseEntity<byte[]> export(
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(defaultValue = "") String role,
            @RequestParam(defaultValue = "") String tenant,
            @RequestParam(defaultValue = "") String enabled,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        CurrentUser user = security.require(authorization, "user", "export");
        List<Object> args = new ArrayList<>();
        String cond = filter(keyword, role, tenant, enabled, user, args);
        List<Map<String, Object>> rows = jdbc.query(
                SELECT_USER + " WHERE " + cond + " ORDER BY u.id",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", rs.getString("name"));
                    m.put("account", rs.getString("account"));
                    m.put("role", rs.getString("role_name"));
                    m.put("tenant", rs.getString("tenant_name"));
                    m.put("enabled", rs.getBoolean("enabled"));
                    m.put("phone", rs.getString("phone"));
                    m.put("lastLogin", rs.getObject("last_login_at", OffsetDateTime.class));
                    return m;
                }, args.toArray());

        StringBuilder csv = new StringBuilder("\ufeff");
        csv.append("姓名,账号,角色,所属租户,启用,手机号,最近登录\n");
        for (Map<String, Object> r : rows) {
            csv.append(csvCell((String) r.get("name"))).append(',')
                    .append(csvCell((String) r.get("account"))).append(',')
                    .append(csvCell((String) r.get("role"))).append(',')
                    .append(csvCell((String) r.get("tenant"))).append(',')
                    .append(Boolean.TRUE.equals(r.get("enabled")) ? "是" : "否").append(',')
                    .append(csvCell((String) r.get("phone"))).append(',')
                    .append(csvCell(TimeFmt.cst(r.get("lastLogin")) == null
                            ? "—" : TimeFmt.cst(r.get("lastLogin"))))
                    .append('\n');
        }
        audit.write(user, "导出用户", rows.size() + " 个用户");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType("text", "csv", StandardCharsets.UTF_8));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"users.csv\"");
        return new ResponseEntity<>(csv.toString().getBytes(StandardCharsets.UTF_8), headers, 200);
    }

    @PostMapping("/users")
    public Map<String, Object> create(
            @RequestBody UserIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "user", "create");
        String account = req.account() == null ? "" : req.account().trim().toLowerCase();
        String name = req.name() == null ? "" : req.name().trim();
        String roleKey = req.roleKey() == null ? "" : req.roleKey().trim();
        String tenant = req.tenant() == null ? "" : req.tenant().trim();

        if (account.isEmpty() || name.isEmpty()) {
            throw BizException.badRequest("姓名与账号不能为空");
        }
        if (!accountValid(account)) {
            throw BizException.badRequest(MetaController.ACCOUNT_RULE);
        }
        if (scalarInt("SELECT 1 FROM roles WHERE key=?", roleKey) == null) {
            throw BizException.badRequest("角色不存在");
        }
        if (scalarInt("SELECT 1 FROM tenants WHERE code=?", tenant) == null) {
            throw BizException.badRequest("租户不存在");
        }
        if (scalarInt("SELECT 1 FROM users WHERE account=?", account) != null) {
            throw BizException.conflict("该账号已存在，请更换");
        }

        String rawPwd = req.password() == null ? "" : req.password().trim();
        if (rawPwd.isEmpty()) {
            rawPwd = tempPassword();
        }
        String pwdError = passwords.validate(rawPwd);
        if (pwdError != null) {
            throw BizException.badRequest(pwdError);
        }

        Integer tenantId = scalarInt("SELECT id FROM tenants WHERE code=?", tenant);
        jdbc.update("""
                INSERT INTO users (tenant_id, account, name, password_hash, role_key,
                                   phone, email, enabled)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, tenantId, account, name, passwords.hash(rawPwd), roleKey,
                req.phone() == null ? "" : req.phone().trim(),
                req.email() == null ? "" : req.email().trim(),
                req.enabled() == null || req.enabled());

        audit.write(user, "新建用户", name + "（" + account + "）",
                "{\"roleKey\":\"" + roleKey + "\",\"tenant\":\"" + tenant + "\"}", clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("id", scalarInt("SELECT id FROM users WHERE account=?", account));
        body.put("account", account);
        body.put("initialPassword", rawPwd);
        body.put("message", "用户已保存");
        return body;
    }

    @PutMapping("/users/{uid}")
    public Map<String, Object> update(
            @PathVariable long uid,
            @RequestBody UserIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "user", "update");
        Map<String, Object> target = jdbc.query(
                "SELECT id, account, name, role_key, is_builtin FROM users WHERE id=?",
                rs -> rs.next() ? Map.of(
                        "account", rs.getString("account"),
                        "name", rs.getString("name"),
                        "role_key", rs.getString("role_key"),
                        "is_builtin", rs.getBoolean("is_builtin")) : null, uid);
        if (target == null) {
            throw BizException.notFound("用户不存在");
        }

        if (uid == user.id() && Boolean.FALSE.equals(req.enabled())) {
            throw BizException.badRequest("不能停用当前登录账号");
        }
        if (Boolean.TRUE.equals(target.get("is_builtin"))) {
            if (req.roleKey() != null && !req.roleKey().equals(target.get("role_key"))) {
                throw BizException.badRequest("内置管理员的角色不可修改");
            }
            if (req.tenant() != null && !req.tenant().equals(user.tenantCode())) {
                throw BizException.badRequest("内置管理员的租户不可修改");
            }
        }
        if (uid == user.id() && req.roleKey() != null && !req.roleKey().equals(target.get("role_key"))) {
            throw BizException.badRequest("不能修改自己的角色，请让其他管理员操作");
        }
        if (req.roleKey() != null && !req.roleKey().isBlank()
                && scalarInt("SELECT 1 FROM roles WHERE key=?", req.roleKey()) == null) {
            throw BizException.badRequest("角色不存在");
        }
        if (req.tenant() != null && !req.tenant().isBlank()
                && scalarInt("SELECT 1 FROM tenants WHERE code=?", req.tenant()) == null) {
            throw BizException.badRequest("租户不存在");
        }

        List<String> sets = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (req.name() != null) {
            String name = req.name().trim();
            if (name.isEmpty()) {
                throw BizException.badRequest("姓名不能为空");
            }
            sets.add("name=?");
            params.add(name);
        }
        if (req.roleKey() != null && !req.roleKey().isBlank()) {
            sets.add("role_key=?");
            params.add(req.roleKey());
        }
        if (req.tenant() != null && !req.tenant().isBlank()) {
            sets.add("tenant_id=(SELECT id FROM tenants WHERE code=?)");
            params.add(req.tenant());
        }
        if (req.phone() != null) {
            sets.add("phone=?");
            params.add(req.phone().trim());
        }
        if (req.email() != null) {
            sets.add("email=?");
            params.add(req.email().trim());
        }
        if (req.enabled() != null) {
            sets.add("enabled=?");
            params.add(req.enabled());
            if (!req.enabled()) {
                sets.add("token_version=token_version+1");
            }
        }
        if (sets.isEmpty()) {
            throw BizException.badRequest("没有需要更新的字段");
        }

        params.add(uid);
        jdbc.update("UPDATE users SET " + String.join(", ", sets)
                + ", updated_at=now() WHERE id=?", params.toArray());
        audit.write(user, "修改用户", target.get("name") + "（" + target.get("account") + "）",
                "{}", clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("message", "用户已保存");
        return body;
    }

    @PutMapping("/users/{uid}/enabled")
    public Map<String, Object> toggle(
            @PathVariable long uid,
            @RequestBody EnabledIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "user", "update");
        Map<String, Object> target = userRow(uid);
        if (target == null) {
            throw BizException.notFound("用户不存在");
        }
        if (uid == user.id() && !req.enabled()) {
            throw BizException.badRequest("不能停用当前登录账号");
        }
        if (Boolean.TRUE.equals(target.get("isBuiltin")) && !req.enabled()) {
            throw BizException.badRequest("内置账号不可停用");
        }
        if (req.enabled()) {
            jdbc.update("UPDATE users SET enabled=?, updated_at=now() WHERE id=?", req.enabled(), uid);
        } else {
            jdbc.update("UPDATE users SET enabled=?, token_version=token_version+1, updated_at=now() WHERE id=?",
                    req.enabled(), uid);
        }
        audit.write(user, req.enabled() ? "启用用户" : "停用用户",
                target.get("name") + "（" + target.get("account") + "）",
                "{\"enabled\":" + req.enabled() + "}", clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("enabled", req.enabled());
        body.put("message", req.enabled() ? "已启用该用户" : "已停用该用户");
        return body;
    }

    @PostMapping("/users/{uid}/reset-password")
    public Map<String, Object> resetPassword(
            @PathVariable long uid,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "user", "update");
        Map<String, Object> target = userRow(uid);
        if (target == null) {
            throw BizException.notFound("用户不存在");
        }
        String raw = tempPassword();
        jdbc.update("UPDATE users SET password_hash=?, token_version=token_version+1, updated_at=now() WHERE id=?",
                passwords.hash(raw), uid);
        audit.write(user, "重置密码", target.get("name") + "（" + target.get("account") + "）",
                "{}", clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("tempPassword", raw);
        body.put("message", target.get("name") + " 的密码已重置，临时密码仅显示一次");
        return body;
    }

    @PostMapping("/users/batch/enabled")
    public Map<String, Object> batchEnabled(
            @RequestBody BatchEnabledIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "user", "update");
        if (req.ids() == null || req.ids().isEmpty()) {
            throw BizException.badRequest("未选择用户");
        }
        List<String> placeholders = new ArrayList<>();
        req.ids().forEach(id -> placeholders.add("?"));
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT id, account, name, is_builtin FROM users WHERE id IN ("
                        + String.join(",", placeholders) + ")", req.ids().toArray(),
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("account", rs.getString("account"));
                    m.put("name", rs.getString("name"));
                    m.put("is_builtin", rs.getBoolean("is_builtin"));
                    return m;
                });

        List<String> skipped = new ArrayList<>();
        List<Long> targetIds = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (!req.enabled() && Boolean.TRUE.equals(r.get("is_builtin"))) {
                skipped.add(r.get("name") + "（内置账号不可停用）");
                continue;
            }
            if (!req.enabled() && ((Number) r.get("id")).longValue() == user.id()) {
                skipped.add(r.get("name") + "（当前登录账号）");
                continue;
            }
            targetIds.add(((Number) r.get("id")).longValue());
        }
        if (!targetIds.isEmpty()) {
            List<String> ids = new ArrayList<>();
            targetIds.forEach(id -> ids.add("?"));
            List<Object> args = new ArrayList<>();
            args.add(req.enabled());
            args.addAll(targetIds);
            jdbc.update("UPDATE users SET enabled=?"
                    + (req.enabled() ? "" : ", token_version=token_version+1")
                    + ", updated_at=now() WHERE id IN (" + String.join(",", ids) + ")", args.toArray());
        }
        audit.write(user, req.enabled() ? "批量启用用户" : "批量停用用户",
                targetIds.size() + " 个用户", "{}", clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("updated", targetIds.size());
        body.put("skipped", skipped);
        body.put("message", (req.enabled() ? "已启用 " : "已停用 ") + targetIds.size() + " 个用户");
        return body;
    }

    @PostMapping("/users/batch/reset-password")
    public Map<String, Object> batchReset(
            @RequestBody BatchIdsIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "user", "update");
        if (req.ids() == null || req.ids().isEmpty()) {
            throw BizException.badRequest("未选择用户");
        }
        List<String> placeholders = new ArrayList<>();
        req.ids().forEach(id -> placeholders.add("?"));
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT id, account, name FROM users WHERE id IN ("
                        + String.join(",", placeholders) + ")", req.ids().toArray(),
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("account", rs.getString("account"));
                    m.put("name", rs.getString("name"));
                    return m;
                });

        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String raw = tempPassword();
            jdbc.update("UPDATE users SET password_hash=?, token_version=token_version+1, updated_at=now() WHERE id=?",
                    passwords.hash(raw), r.get("id"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", r.get("id"));
            item.put("account", r.get("account"));
            item.put("name", r.get("name"));
            item.put("tempPassword", raw);
            results.add(item);
        }
        audit.write(user, "批量重置密码", results.size() + " 个用户", "{}", clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("items", results);
        body.put("message", "已重置 " + results.size() + " 个用户的密码");
        return body;
    }

    // ------------------------------------------------------------------

    private String filter(String keyword, String role, String tenant, String enabled,
                          CurrentUser user, List<Object> args) {
        List<String> where = new ArrayList<>();
        where.add("1=1");
        if (keyword != null && !keyword.trim().isEmpty()) {
            where.add("(u.name ILIKE ? OR u.account ILIKE ?)");
            String kw = "%" + keyword.trim() + "%";
            args.add(kw);
            args.add(kw);
        }
        if (role != null && !role.isEmpty()) {
            where.add("u.role_key = ?");
            args.add(role);
        }
        if (tenant != null && !tenant.isEmpty()) {
            where.add("t.code = ?");
            args.add(tenant);
        } else if (!"platform_admin".equals(user.roleKey())) {
            where.add("t.code = ?");
            args.add(user.tenantCode());
        }
        if ("true".equals(enabled) || "false".equals(enabled)) {
            where.add("u.enabled = ?");
            args.add(Boolean.parseBoolean(enabled));
        }
        return String.join(" AND ", where);
    }

    private Map<String, Object> userRow(long uid) {
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT id, account, name, role_key, is_builtin FROM users WHERE id=?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("account", rs.getString("account"));
                    m.put("name", rs.getString("name"));
                    m.put("role_key", rs.getString("role_key"));
                    m.put("isBuiltin", rs.getBoolean("is_builtin"));
                    return m;
                }, uid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> rowUser(long id, String account, String name, String roleKey,
                                        String roleName, String tenant, String tenantName,
                                        String phone, String email, boolean enabled,
                                        boolean builtin, Object lastLogin,
                                        String lastLoginIp, Object createdAt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("account", account);
        m.put("name", name);
        m.put("roleKey", roleKey);
        m.put("roleName", roleName);
        m.put("tenant", tenant);
        m.put("tenantName", tenantName);
        m.put("phone", phone == null ? "" : phone);
        m.put("email", email == null ? "" : email);
        m.put("enabled", enabled);
        m.put("isBuiltin", builtin);
        m.put("lastLogin", TimeFmt.cst(lastLogin));
        m.put("lastLoginIp", lastLoginIp == null ? "" : lastLoginIp);
        m.put("createdAt", TimeFmt.cst(createdAt));
        return m;
    }

    private Integer scalarInt(String sql, Object... args) {
        List<Integer> rows = jdbc.queryForList(sql, Integer.class, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    static boolean accountValid(String account) {
        if (account.length() < 3 || account.length() > 32) {
            return false;
        }
        char first = account.charAt(0);
        if (!Character.isLetter(first) || !Character.isLowerCase(first)) {
            return false;
        }
        for (char c : account.toCharArray()) {
            if (!(Character.isLowerCase(c) || Character.isDigit(c) || c == '_')) {
                return false;
            }
        }
        return true;
    }

    static String tempPassword() {
        int digit = ThreadLocalRandom.current().nextInt(1, 10);
        StringBuilder hex = new StringBuilder();
        String alphabet = "0123456789abcdef";
        for (int i = 0; i < 6; i++) {
            hex.append(alphabet.charAt(ThreadLocalRandom.current().nextInt(16)));
        }
        return "Tmp" + digit + hex;
    }

    static String clientIp(HttpServletRequest request) {
        return ClientIp.resolve(request);
    }

    private static String csvCell(String value) {
        if (value == null) {
            return "";
        }
        if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }
}
