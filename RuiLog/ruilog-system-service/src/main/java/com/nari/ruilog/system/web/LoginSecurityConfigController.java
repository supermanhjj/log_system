package com.nari.ruilog.system.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.system.audit.AuditService;
import com.nari.ruilog.system.security.SystemSecurity;
import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 系统设置 · 登录安全：读写 system_params 中的 login_* 参数。
 *
 * <p>保存后认证服务最长约 5 秒内读取到新配置；账号/IP 失败计数保存在认证服务进程内。
 */
@RestController
public class LoginSecurityConfigController {

    private static final String PREFIX = "login_";
    private static final String KEY_MAX_FAILURES = PREFIX + "max_failures";
    private static final String KEY_LOCK_SECONDS = PREFIX + "lock_seconds";
    private static final String KEY_IP_MAX_FAILURES = PREFIX + "ip_max_failures";
    private static final String KEY_IP_WINDOW_SECONDS = PREFIX + "ip_window_seconds";

    private record Field(String key, String label, String type, String defaultValue,
                         Integer min, Integer max, String unit, String note) {
    }

    private static final List<Field> FIELDS = List.of(
            new Field(KEY_MAX_FAILURES, "单账号失败上限", "int", "5", 1, 20, "次",
                    "同一账号连续登录失败达到该次数后锁定"),
            new Field(KEY_LOCK_SECONDS, "账号锁定时长", "int", "900", 60, 86400, "秒",
                    "账号被锁定后禁止登录的时长，到期自动解除"),
            new Field(KEY_IP_MAX_FAILURES, "单 IP 失败上限", "int", "30", 1, 1000, "次",
                    "统计窗口内同一来源 IP 的登录失败上限"),
            new Field(KEY_IP_WINDOW_SECONDS, "IP 统计窗口", "int", "60", 10, 3600, "秒",
                    "超过窗口内失败上限后，该 IP 在窗口剩余时间禁止登录")
    );

    private final JdbcTemplate jdbc;
    private final SystemSecurity security;
    private final AuditService audit;

    public LoginSecurityConfigController(JdbcTemplate jdbc, SystemSecurity security, AuditService audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    public record LoginSecurityConfigIn(Map<String, Object> items) {
    }

    @GetMapping("/login-security-config")
    public Map<String, Object> list(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        security.require(authorization, "param", "view");
        Map<String, String> values = currentValues();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Field f : FIELDS) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", f.key);
            m.put("label", f.label);
            m.put("type", f.type);
            m.put("value", values.getOrDefault(f.key, f.defaultValue));
            m.put("min", f.min);
            m.put("max", f.max);
            m.put("unit", f.unit);
            m.put("note", f.note);
            items.add(m);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("note", "保存后约 5 秒内生效；账号与 IP 失败计数保存在认证服务进程内，当前单副本部署适用。");
        return body;
    }

    @PutMapping("/login-security-config")
    public Map<String, Object> save(
            @RequestBody LoginSecurityConfigIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {
        CurrentUser user = security.require(authorization, "param", "update");
        if (req.items() == null || req.items().isEmpty()) {
            throw BizException.badRequest("没有需要保存的登录安全配置");
        }
        Map<String, Field> byKey = new LinkedHashMap<>();
        for (Field f : FIELDS) {
            byKey.put(f.key, f);
        }
        List<String> unknown = req.items().keySet().stream().filter(k -> !byKey.containsKey(k)).toList();
        if (!unknown.isEmpty()) {
            throw BizException.badRequest("未知配置项：" + String.join("、", unknown));
        }

        Map<String, String> values = currentValues();
        for (Map.Entry<String, Object> e : req.items().entrySet()) {
            Field f = byKey.get(e.getKey());
            String val = e.getValue() == null ? "" : String.valueOf(e.getValue()).trim();
            int n;
            try {
                n = Integer.parseInt(val);
            } catch (NumberFormatException ex) {
                throw BizException.badRequest("「" + f.label + "」必须是整数");
            }
            if (n < f.min || n > f.max) {
                throw BizException.badRequest("「" + f.label + "」需在 " + f.min + "–" + f.max + " 之间");
            }
            values.put(f.key, String.valueOf(n));
        }

        List<String> saved = new ArrayList<>();
        for (String key : req.items().keySet()) {
            jdbc.update("INSERT INTO system_params (pkey, pvalue, updated_at) VALUES (?, ?, now()) "
                            + "ON CONFLICT (pkey) DO UPDATE SET pvalue=EXCLUDED.pvalue, updated_at=now()",
                    key, values.get(key));
            saved.add(key);
        }
        audit.write(user, "修改登录安全配置", String.join(",", saved), "{}",
                UserController.clientIp(request));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("saved", saved);
        body.put("message", "登录安全配置已保存");
        return body;
    }

    private Map<String, String> currentValues() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Field f : FIELDS) {
            out.put(f.key, f.defaultValue);
        }
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT pkey, pvalue FROM system_params WHERE pkey LIKE ?", PREFIX + "%")) {
            String key = String.valueOf(row.get("pkey"));
            if (out.containsKey(key) && row.get("pvalue") != null) {
                out.put(key, String.valueOf(row.get("pvalue")));
            }
        }
        return out;
    }
}