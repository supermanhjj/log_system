package com.nari.ruilog.system.web;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.common.util.TimeFmt;
import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.system.audit.AuditService;
import com.nari.ruilog.system.db.SystemSchema;
import com.nari.ruilog.system.security.SystemSecurity;
import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;

import jakarta.servlet.http.HttpServletRequest;

/** 角色权限：查看角色与权限树、保存角色权限（实时生效）。 */
@RestController
public class RoleController {

    public static final Map<String, String> ACTION_LABELS = Map.of(
            "view", "查看", "create", "新建", "update", "修改",
            "delete", "删除", "export", "导出", "clean", "清理");

    private final JdbcTemplate jdbc;
    private final SystemSecurity security;
    private final AuditService audit;

    public RoleController(JdbcTemplate jdbc, SystemSecurity security, AuditService audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    public record RoleIn(String name, String scopeDesc, List<String> permissions) {
    }

    @GetMapping("/roles")
    public Map<String, Object> list(
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        security.require(authorization, "role", "view");
        List<Map<String, Object>> items = jdbc.query("""
                SELECT r.*, (SELECT count(*) FROM users u WHERE u.role_key = r.key) AS member_count
                  FROM roles r ORDER BY r.sort_order, r.key
                """, (rs, i) -> roleRow(rs.getString("key"), rs.getString("name"),
                rs.getString("scope_desc"), rs.getBoolean("is_builtin"),
                rs.getInt("member_count"), rs.getObject("updated_at")));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("permissionTree", SystemSchema.PERMISSION_TREE.stream().map(p -> Map.of(
                "resource", p.resource(), "label", p.label(), "actions", p.actions())).toList());
        body.put("actionLabels", ACTION_LABELS);
        body.put("note", "成员数为用户表实时统计；权限改动即时生效，用户无需重新登录。");
        return body;
    }

    @PutMapping("/roles/{key}")
    public Map<String, Object> update(
            @PathVariable String key,
            @RequestBody RoleIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "role", "update");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM roles WHERE key=?", key);
        if (rows.isEmpty()) {
            throw BizException.notFound("角色不存在");
        }
        Map<String, Object> role = rows.get(0);

        if ("platform_admin".equals(key) && req.permissions() != null) {
            throw BizException.badRequest("平台管理员为内置最高权限角色，权限不可裁剪");
        }
        if (key.equals(user.roleKey()) && req.permissions() != null
                && !req.permissions().contains("role:update")) {
            throw BizException.badRequest("不能移除自己所在角色的「角色权限:修改」，否则将无法再管理权限");
        }
        if (req.permissions() != null) {
            List<String> bad = req.permissions().stream()
                    .filter(p -> !SystemSchema.ALL_PERMS.contains(p)).toList();
            if (!bad.isEmpty()) {
                throw BizException.badRequest("存在未定义的权限点："
                        + String.join("、", bad.subList(0, Math.min(3, bad.size()))));
            }
        }

        List<String> sets = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (req.name() != null && !req.name().trim().isEmpty()) {
            sets.add("name=?");
            params.add(req.name().trim());
        }
        if (req.scopeDesc() != null) {
            sets.add("scope_desc=?");
            params.add(req.scopeDesc().trim());
        }
        if (!sets.isEmpty()) {
            params.add(key);
            jdbc.update("UPDATE roles SET " + String.join(", ", sets)
                    + ", updated_at=now() WHERE key=?", params.toArray());
        }

        if (req.permissions() != null) {
            jdbc.update("DELETE FROM permissions WHERE role_key=?", key);
            Set<String> unique = new LinkedHashSet<>(new java.util.TreeSet<>(req.permissions()));
            for (String perm : unique) {
                int idx = perm.indexOf(':');
                String resource = perm.substring(0, idx);
                String action = perm.substring(idx + 1);
                jdbc.update("""
                        INSERT INTO permissions (role_key, resource, action)
                        VALUES (?, ?, ?) ON CONFLICT DO NOTHING
                        """, key, resource, action);
            }
            jdbc.update("UPDATE roles SET updated_at=now() WHERE key=?", key);
        }

        audit.write(user, "修改角色权限", (String) role.get("name"), "{}",
                UserController.clientIp(request));

        Map<String, Object> fresh = jdbc.query("""
                SELECT r.*, (SELECT count(*) FROM users u WHERE u.role_key = r.key) AS member_count
                  FROM roles r WHERE r.key=?
                """, rs -> rs.next() ? roleRow(rs.getString("key"), rs.getString("name"),
                rs.getString("scope_desc"), rs.getBoolean("is_builtin"),
                rs.getInt("member_count"), rs.getObject("updated_at")) : null,
                key);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("role", fresh);
        body.put("message", "角色权限已保存并实时生效");
        return body;
    }

    private Map<String, Object> roleRow(String key, String name, String scopeDesc, boolean builtin,
                                        int memberCount, Object updatedAt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("name", name);
        m.put("scopeDesc", scopeDesc);
        m.put("isBuiltin", builtin);
        m.put("memberCount", memberCount);
        m.put("updatedAt", TimeFmt.cst(updatedAt));
        m.put("permissions", jdbc.queryForList(
                "SELECT resource, action FROM permissions WHERE role_key=? ORDER BY resource, action",
                key).stream().map(r -> r.get("resource") + ":" + r.get("action")).toList());
        return m;
    }
}
