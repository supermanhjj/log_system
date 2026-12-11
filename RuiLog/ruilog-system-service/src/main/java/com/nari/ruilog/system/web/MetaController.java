package com.nari.ruilog.system.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.common.security.PasswordService;
import com.nari.ruilog.system.db.DbInitializer;
import com.nari.ruilog.system.db.SystemSchema;
import com.nari.ruilog.system.security.SystemSecurity;
import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;

/** 健康检查、根信息、页面初始化元数据。 */
@RestController
public class MetaController {

    public static final String ACCOUNT_RULE =
            "账号由小写字母开头，可含小写字母、数字与下划线，长度 3-32";

    private final DbInitializer db;
    private final SystemSecurity security;
    private final JdbcTemplate jdbc;

    public MetaController(DbInitializer db, SystemSecurity security, JdbcTemplate jdbc) {
        this.db = db;
        this.security = security;
        this.jdbc = jdbc;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        db.ensureReady();
        Map<String, Object> body = new LinkedHashMap<>();
        if (db.error() != null) {
            body.put("status", "degraded");
            body.put("service", "system-service");
            body.put("dbInit", db.error());
            return body;
        }
        body.put("status", "ok");
        body.put("service", "system-service");
        body.put("dbInit", "ok");
        return body;
    }

    @GetMapping("/")
    public Map<String, Object> root() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("service", "system-service");
        body.put("version", "0.3.0");
        body.put("scope", "平台管理：用户 / 角色权限 / 系统参数 / 审计日志 / 日志空间");
        body.put("endpoints", List.of("/meta", "/users", "/tenants", "/roles", "/params", "/audit",
                "/storage/capacity", "/storage/config", "/storage/indexes", "/storage/quotas",
                "/monitor/health", "/monitor/topology", "/monitor/collectors", "/monitor/diagnose"));
        return body;
    }

    @GetMapping("/meta")
    public Map<String, Object> meta(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        CurrentUser user = security.currentUser(authorization);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roles", jdbc.query("SELECT key, name, scope_desc FROM roles ORDER BY sort_order, key",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("key", rs.getString("key"));
                    m.put("name", rs.getString("name"));
                    m.put("scopeDesc", rs.getString("scope_desc"));
                    return m;
                }));
        body.put("tenants", jdbc.query("SELECT code, name FROM tenants WHERE enabled ORDER BY id",
                (rs, i) -> Map.of("code", rs.getString("code"), "name", rs.getString("name"))));
        body.put("permissionTree", SystemSchema.PERMISSION_TREE.stream().map(p -> Map.of(
                "resource", p.resource(), "label", p.label(), "actions", p.actions())).toList());
        body.put("actionLabels", Map.of(
                "view", "查看", "create", "新建", "update", "修改",
                "delete", "删除", "export", "导出", "clean", "清理"));
        body.put("me", Map.of(
                "id", user.id(), "account", user.account(), "name", user.name(),
                "roleKey", user.roleKey(), "roleName", user.roleName(),
                "tenant", user.tenantCode(), "tenantName", user.tenantName()));
        body.put("permissions", security.permissions(user.roleKey()));
        body.put("accountRule", ACCOUNT_RULE);
        body.put("passwordRule", PasswordService.PWD_RULE);
        return body;
    }
}
