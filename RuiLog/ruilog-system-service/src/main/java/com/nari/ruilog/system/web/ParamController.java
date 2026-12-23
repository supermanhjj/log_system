package com.nari.ruilog.system.web;

import java.time.OffsetDateTime;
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

import com.nari.ruilog.common.util.TimeFmt;
import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.system.audit.AuditService;
import com.nari.ruilog.system.security.SystemSecurity;
import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;

import jakarta.servlet.http.HttpServletRequest;

/** 系统参数：列表与保存。迁移标记（migration.*）不对前端暴露、也不允许改写。 */
@RestController
public class ParamController {

    private static final String INTERNAL_PREFIX = "migration.";
    private static final String EXPORT_PREFIX = "search_export_";
    private static final String SEARCH_PREFIX = "search_";
    private static final String LOGIN_PREFIX = "login_";
    /** 早期通用系统参数仍留在「系统参数」页签，其余 search_* 由「检索设置」维护。 */
    private static final java.util.Set<String> LEGACY_SEARCH_KEYS =
            java.util.Set.of("search_limit", "search_p95_target");

    private final JdbcTemplate jdbc;
    private final SystemSecurity security;
    private final AuditService audit;

    public ParamController(JdbcTemplate jdbc, SystemSecurity security, AuditService audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    public record ParamsIn(Map<String, Object> items) {
    }

    @GetMapping("/params")
    public Map<String, Object> list(
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        security.require(authorization, "param", "view");
        Map<String, Map<String, Object>> rows = defs();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", r.get("pkey"));
            m.put("label", r.get("label"));
            m.put("value", r.get("pvalue"));
            m.put("type", r.get("ptype"));
            m.put("note", r.get("note"));
            m.put("options", parseOptions(r.get("options")));
            m.put("updatedAt", TimeFmt.cst(r.get("updated_at")));
            items.add(m);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("note", "日志保留天数已归「日志空间管理 · 存储配置」统一设置，此处不再重复；"
                + "检索耗时目标已驱动运行总览的达标判定，单次检索上限仍是登记项。");
        return body;
    }

    @PutMapping("/params")
    public Map<String, Object> save(
            @RequestBody ParamsIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "param", "update");
        if (req.items() == null || req.items().isEmpty()) {
            throw BizException.badRequest("没有需要保存的参数");
        }
        Map<String, Map<String, Object>> defs = defs();
        List<String> unknown = req.items().keySet().stream()
                .filter(k -> !defs.containsKey(k)).toList();
        if (!unknown.isEmpty()) {
            throw BizException.badRequest("未知参数：" + String.join("、", unknown));
        }

        for (Map.Entry<String, Object> e : req.items().entrySet()) {
            Map<String, Object> def = defs.get(e.getKey());
            Object raw = e.getValue();
            String val = raw instanceof Boolean b ? String.valueOf(b).toLowerCase()
                    : (raw == null ? "" : String.valueOf(raw).trim());
            String type = String.valueOf(def.get("ptype"));
            if ("int".equals(type)) {
                if (!val.replaceFirst("^-", "").matches("\\d+")) {
                    throw BizException.badRequest("「" + def.get("label") + "」必须是整数");
                }
            } else if ("enum".equals(type)) {
                List<?> options = parseOptions(def.get("options"));
                if (!options.isEmpty()
                        && options.stream().noneMatch(String.valueOf(val)::equals)) {
                    throw BizException.badRequest("「" + def.get("label") + "」取值不在可选范围内");
                }
            } else if ("bool".equals(type)) {
                if (!"true".equals(val) && !"false".equals(val)) {
                    throw BizException.badRequest("「" + def.get("label") + "」必须是 true/false");
                }
            }
            jdbc.update("UPDATE system_params SET pvalue=?, updated_at=now() WHERE pkey=?", val, e.getKey());
        }

        audit.write(user, "修改系统参数", req.items().size() + " 项", "{}",
                UserController.clientIp(request));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("message", "系统参数已保存");
        return body;
    }

    /** jsonb 列在 pgjdbc 里是 PGobject，取文本再解析成数组，前端拿到的仍是 options 数组。 */
    private List<?> parseOptions(Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof List<?> list) {
            return list;
        }
        String text = value.toString();
        if (text.startsWith("[")) {
            try {
                return new com.fasterxml.jackson.databind.ObjectMapper().readValue(text, List.class);
            } catch (Exception ex) {
                return List.of();
            }
        }
        return List.of();
    }

    /** 非迁移类参数的 pkey → 行。 */
    private Map<String, Map<String, Object>> defs() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM system_params ORDER BY pkey")) {
            String key = String.valueOf(r.get("pkey"));
            if (!key.startsWith(INTERNAL_PREFIX)
                    && !key.startsWith(EXPORT_PREFIX)
                    && !key.startsWith(LOGIN_PREFIX)
                    && (!key.startsWith(SEARCH_PREFIX) || LEGACY_SEARCH_KEYS.contains(key))) {
                out.put(key, r);
            }
        }
        return out;
    }
}
