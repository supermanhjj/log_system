package com.nari.ruilog.system.web;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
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
 * 系统设置 · 日志导出配置：读写 system_params 中的 search_export_* 参数。
 *
 * <p>这些参数从「系统参数」页签拆出单独维护，保存后搜索服务在下一次创建/执行导出任务时读取生效。
 */
@RestController
public class ExportConfigController {

    private static final String PREFIX = "search_export_";
    private static final String KEY_MAX_ROWS = PREFIX + "max_rows";
    private static final String KEY_TTL_HOURS = PREFIX + "ttl_hours";
    private static final String KEY_MAX_ACTIVE_PER_USER = PREFIX + "max_active_per_user";
    private static final String KEY_MAX_ACTIVE_PER_TENANT = PREFIX + "max_active_per_tenant";
    private static final String KEY_BATCH_SIZE = PREFIX + "batch_size";
    private static final String KEY_DIR = PREFIX + "dir";

    private record Field(String key, String label, String type, String defaultValue,
                         Integer min, Integer max, String unit, String note) {
    }

    private static final List<Field> FIELDS = List.of(
            new Field(KEY_MAX_ROWS, "单次导出上限", "int", "50000", 1, 1_000_000, "条",
                    "单次异步导出最多导出的日志条数，超过后按时间倒序截断并提示"),
            new Field(KEY_TTL_HOURS, "文件保留时长", "int", "24", 1, 720, "小时",
                    "导出文件超过保留时长后自动清理"),
            new Field(KEY_MAX_ACTIVE_PER_USER, "单账号并发任务", "int", "1", 1, 20, "个",
                    "同一账号同时运行的导出任务上限"),
            new Field(KEY_MAX_ACTIVE_PER_TENANT, "单租户并发任务", "int", "2", 1, 100, "个",
                    "同一租户同时运行的导出任务上限，不能小于单账号并发任务"),
            new Field(KEY_BATCH_SIZE, "每批读取条数", "int", "1000", 100, 5000, "条",
                    "后台从 ES scroll 读取的批大小，读取完成后逐行写入 CSV"),
            new Field(KEY_DIR, "导出目录", "string", "/tmp/ruilog-exports", null, null, "",
                    "搜索服务容器内本地目录，仅影响之后发起的任务；多副本部署需使用共享存储")
    );

    private final JdbcTemplate jdbc;
    private final SystemSecurity security;
    private final AuditService audit;

    public ExportConfigController(JdbcTemplate jdbc, SystemSecurity security, AuditService audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    public record ExportConfigIn(Map<String, Object> items) {
    }

    @GetMapping("/export-config")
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
        body.put("note", "保存后立即生效；修改导出目录只影响之后发起的任务。");
        return body;
    }

    @PutMapping("/export-config")
    public Map<String, Object> save(
            @RequestBody ExportConfigIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {
        CurrentUser user = security.require(authorization, "param", "update");
        if (req.items() == null || req.items().isEmpty()) {
            throw BizException.badRequest("没有需要保存的日志导出配置");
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
            Object raw = e.getValue();
            String val = raw == null ? "" : String.valueOf(raw).trim();
            if ("int".equals(f.type)) {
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
            } else {
                if (val.isEmpty()) {
                    throw BizException.badRequest("「" + f.label + "」不能为空");
                }
                if (val.length() > 512) {
                    throw BizException.badRequest("「" + f.label + "」长度不能超过 512 个字符");
                }
                if (KEY_DIR.equals(f.key)) {
                    if (!val.startsWith("/")) {
                        throw BizException.badRequest("「" + f.label + "」必须是绝对路径");
                    }
                    try {
                        Path path = Paths.get(val).normalize();
                        if (path.toString().contains("..") || "/".equals(path.toString())) {
                            throw BizException.badRequest("「" + f.label + "」路径不合法");
                        }
                        val = path.toString();
                    } catch (InvalidPathException ex) {
                        throw BizException.badRequest("「" + f.label + "」路径不合法");
                    }
                }
                values.put(f.key, val);
            }
        }

        int perUser = parseInt(values.get(KEY_MAX_ACTIVE_PER_USER), 1);
        int perTenant = parseInt(values.get(KEY_MAX_ACTIVE_PER_TENANT), 2);
        if (perTenant < perUser) {
            throw BizException.badRequest("「单租户并发任务」不能小于「单账号并发任务」");
        }

        for (String key : req.items().keySet()) {
            jdbc.update("UPDATE system_params SET pvalue=?, updated_at=now() WHERE pkey=?",
                    values.get(key), key);
        }
        audit.write(user, "修改日志导出配置", String.join(",", req.items().keySet()), "{}",
                UserController.clientIp(request));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("message", "日志导出配置已保存");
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

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (RuntimeException ex) {
            return fallback;
        }
    }
}