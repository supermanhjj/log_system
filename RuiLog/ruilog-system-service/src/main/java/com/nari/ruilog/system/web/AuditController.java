package com.nari.ruilog.system.web;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.common.util.TimeFmt;
import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.system.audit.AuditService;
import com.nari.ruilog.system.security.SystemSecurity;
import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;

/** 审计日志：分页查询与导出。 */
@RestController
public class AuditController {

    private final JdbcTemplate jdbc;
    private final SystemSecurity security;
    private final AuditService audit;

    public AuditController(JdbcTemplate jdbc, SystemSecurity security, AuditService audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    @GetMapping("/audit")
    public Map<String, Object> list(
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(defaultValue = "") String action,
            @RequestParam(defaultValue = "") String result,
            @RequestParam(defaultValue = "") String dateFrom,
            @RequestParam(defaultValue = "") String dateTo,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        security.require(authorization, "audit", "view");
        if (page < 1) {
            throw BizException.badRequest("page 必须大于 0");
        }
        if (pageSize < 1 || pageSize > 200) {
            throw BizException.badRequest("pageSize 取值范围 1-200");
        }

        List<Object> args = new ArrayList<>();
        String cond = filter(keyword, action, result, dateFrom, dateTo, args);
        Long total = jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE " + cond,
                Long.class, args.toArray());

        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(pageSize);
        pageArgs.add((page - 1) * pageSize);
        List<Map<String, Object>> items = jdbc.query(
                "SELECT * FROM audit_log WHERE " + cond
                        + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("time", TimeFmt.cst(rs.getObject("created_at")));
                    m.put("userName", rs.getString("user_name"));
                    m.put("account", rs.getString("account"));
                    m.put("action", rs.getString("action"));
                    m.put("target", rs.getString("target"));
                    m.put("ip", rs.getString("ip"));
                    m.put("result", rs.getString("result"));
                    return m;
                }, pageArgs.toArray());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("total", total == null ? 0 : total);
        body.put("page", page);
        body.put("pageSize", pageSize);
        body.put("actions", jdbc.queryForList(
                "SELECT DISTINCT action FROM audit_log ORDER BY action", String.class));
        return body;
    }

    @GetMapping("/audit/export.csv")
    public ResponseEntity<byte[]> export(
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(defaultValue = "") String action,
            @RequestParam(defaultValue = "") String result,
            @RequestParam(defaultValue = "") String dateFrom,
            @RequestParam(defaultValue = "") String dateTo,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        CurrentUser user = security.require(authorization, "audit", "export");
        List<Object> args = new ArrayList<>();
        String cond = filter(keyword, action, result, dateFrom, dateTo, args);
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT * FROM audit_log WHERE " + cond
                        + " ORDER BY created_at DESC, id DESC LIMIT 20000",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("time", TimeFmt.cst(rs.getObject("created_at")));
                    m.put("userName", rs.getString("user_name"));
                    m.put("account", rs.getString("account"));
                    m.put("action", rs.getString("action"));
                    m.put("target", rs.getString("target"));
                    m.put("ip", rs.getString("ip"));
                    m.put("result", rs.getString("result"));
                    return m;
                }, args.toArray());

        StringBuilder csv = new StringBuilder("\ufeff");
        csv.append("操作时间,操作人,账号,操作类型,操作对象,来源 IP,结果\n");
        for (Map<String, Object> r : rows) {
            csv.append(csvCell((String) r.get("time"))).append(',')
                    .append(csvCell((String) r.get("userName"))).append(',')
                    .append(csvCell((String) r.get("account"))).append(',')
                    .append(csvCell((String) r.get("action"))).append(',')
                    .append(csvCell((String) r.get("target"))).append(',')
                    .append(csvCell((String) r.get("ip"))).append(',')
                    .append("success".equals(r.get("result")) ? "成功" : "失败")
                    .append('\n');
        }
        audit.write(user, "导出审计日志", rows.size() + " 条记录");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType("text", "csv", StandardCharsets.UTF_8));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"audit-log.csv\"");
        return new ResponseEntity<>(csv.toString().getBytes(StandardCharsets.UTF_8), headers, 200);
    }

    private String filter(String keyword, String action, String result,
                          String dateFrom, String dateTo, List<Object> args) {
        List<String> where = new ArrayList<>();
        where.add("1=1");
        if (keyword != null && !keyword.trim().isEmpty()) {
            where.add("(user_name ILIKE ? OR account ILIKE ? OR target ILIKE ? OR action ILIKE ?)");
            String kw = "%" + keyword.trim() + "%";
            args.add(kw);
            args.add(kw);
            args.add(kw);
            args.add(kw);
        }
        if (action != null && !action.isEmpty()) {
            where.add("action = ?");
            args.add(action);
        }
        if ("success".equals(result) || "failed".equals(result)) {
            where.add("result = ?");
            args.add(result);
        }
        if (dateFrom != null && !dateFrom.isEmpty()) {
            where.add("created_at >= ?::date");
            args.add(dateFrom);
        }
        if (dateTo != null && !dateTo.isEmpty()) {
            where.add("created_at < (?::date + interval '1 day')");
            args.add(dateTo);
        }
        return String.join(" AND ", where);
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
