package com.nari.ruilog.system.web;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.common.util.TimeFmt;
import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.system.audit.AuditService;
import com.nari.ruilog.system.security.SystemSecurity;
import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;
import com.nari.ruilog.system.storage.StorageService;

import jakarta.servlet.http.HttpServletRequest;

/** 租户管理 + namespace → tenant 归属映射。 */
@RestController
public class TenantController {

    public static final String TENANT_CODE_RULE =
            "租户编码由小写字母开头，可含小写字母、数字与下划线，长度 2-32";
    public static final List<String> RESERVED_TENANT_CODES = List.of("all", "*");

    private static final String SELECT_TENANT = """
            SELECT t.id, t.code, t.name, t.enabled, t.created_at,
                   (SELECT max(q.updated_at) FROM tenant_quotas q WHERE q.tenant_code = t.code) AS updated_at,
                   COALESCE(q.quota_gb, 0) AS quota_gb,
                   (SELECT count(*) FROM users u WHERE u.tenant_id = t.id) AS user_count
              FROM tenants t
              LEFT JOIN tenant_quotas q ON q.tenant_code = t.code
            """;

    private final JdbcTemplate jdbc;
    private final SystemSecurity security;
    private final StorageService storage;
    private final AuditService audit;

    public TenantController(JdbcTemplate jdbc, SystemSecurity security,
                            StorageService storage, AuditService audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.storage = storage;
        this.audit = audit;
    }

    public record TenantIn(String code, String name, Boolean enabled, Integer quotaGB) {
    }

    public record TenantEnabledIn(boolean enabled) {
    }

    public record NamespaceMappingIn(String namespace, String tenant, String note) {
    }

    @GetMapping("/tenants")
    public Map<String, Object> list(
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(defaultValue = "") String enabled,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        security.require(authorization, "tenant", "view");
        List<String> where = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        where.add("1=1");
        if (!keyword.trim().isEmpty()) {
            where.add("(t.code ILIKE ? OR t.name ILIKE ?)");
            String kw = "%" + keyword.trim() + "%";
            params.add(kw);
            params.add(kw);
        }
        if ("true".equals(enabled) || "false".equals(enabled)) {
            where.add("t.enabled = ?");
            params.add(Boolean.parseBoolean(enabled));
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                SELECT_TENANT + " WHERE " + String.join(" AND ", where) + " ORDER BY t.id",
                params.toArray());

        Map<String, long[]> stats = storage.tenantIndexStats();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(tenantRow(r, stats));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("note", "有用户或有日志数据的租户不允许删除；配额与「日志空间」共用同一份数据。");
        return body;
    }

    @PostMapping("/tenants")
    public org.springframework.http.ResponseEntity<Map<String, Object>> create(
            @RequestBody TenantIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "tenant", "create");
        String code = req.code() == null ? "" : req.code().trim().toLowerCase();
        String name = req.name() == null ? "" : req.name().trim();
        if (code.isEmpty() || name.isEmpty()) {
            throw BizException.badRequest("租户编码与名称不能为空");
        }
        if (!tenantCodeValid(code)) {
            throw BizException.badRequest(TENANT_CODE_RULE);
        }
        if (RESERVED_TENANT_CODES.contains(code)) {
            throw BizException.badRequest("「" + code + "」为系统保留编码，不可使用");
        }
        if (scalarInt("SELECT 1 FROM tenants WHERE code=?", code) != null) {
            throw BizException.conflict("该租户编码已存在");
        }

        int quota = req.quotaGB() == null ? 0 : req.quotaGB();
        if (quota < 0) {
            throw BizException.badRequest("配额不能为负数（0 表示不设上限）");
        }
        if (quota > 0) {
            Map<String, Object> cfg = storage.readConfig();
            int total = ((Number) cfg.get("totalGB")).intValue();
            int already = storage.allocatedGb(null);
            if (total > 0 && already + quota > total) {
                throw BizException.badRequest("其他租户已分配 " + already + " GB，新增该租户 " + quota
                        + " GB 后将超过平台总容量 " + total + " GB（剩余可分配 "
                        + Math.max(total - already, 0) + " GB）。");
            }
        }

        jdbc.update("INSERT INTO tenants (code, name, enabled) VALUES (?, ?, ?)",
                code, name, req.enabled() == null || req.enabled());
        jdbc.update("""
                INSERT INTO tenant_quotas (tenant_code, quota_gb) VALUES (?, ?)
                ON CONFLICT (tenant_code) DO UPDATE SET quota_gb=EXCLUDED.quota_gb, updated_at=now()
                """, code, quota);
        boolean indexOk = storage.ensureTenantIndex(code);
        audit.write(user, "新建租户", name + "（" + code + "）",
                "{\"quotaGB\":" + quota + ",\"indexCreated\":" + indexOk + "}",
                UserController.clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("code", code);
        body.put("index", "logs-" + code);
        body.put("message", indexOk
                ? "租户「" + name + "」已创建，日志索引 logs-" + code + " 已就绪"
                : "租户「" + name + "」已创建，但索引 logs-" + code + " 创建失败，请检查 Elasticsearch");
        return org.springframework.http.ResponseEntity.status(201).body(body);
    }

    @PutMapping("/tenants/{code}")
    public Map<String, Object> update(
            @PathVariable String code,
            @RequestBody TenantIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "tenant", "update");
        Map<String, Object> cur = tenantRowByCode(code);
        if (cur == null) {
            throw BizException.notFound("租户不存在");
        }

        String name = req.name() != null ? req.name().trim() : (String) cur.get("name");
        if (name.isEmpty()) {
            throw BizException.badRequest("租户名称不能为空");
        }
        if (req.code() != null && !req.code().trim().toLowerCase().equals(code)) {
            throw BizException.badRequest("租户编码即索引隔离边界，创建后不可修改；如需更换请新建租户并迁移数据");
        }
        if (Boolean.FALSE.equals(req.enabled()) && RESERVED_TENANT_CODES.contains(code)) {
            throw BizException.badRequest("系统保留租户「" + code + "」不可停用");
        }
        if (Boolean.FALSE.equals(req.enabled()) && code.equals(user.tenantCode())) {
            throw BizException.badRequest("不能停用当前登录账号所属的租户");
        }

        boolean enabled = req.enabled() == null ? Boolean.TRUE.equals(cur.get("enabled")) : req.enabled();
        Integer quota = null;
        if (req.quotaGB() != null) {
            quota = req.quotaGB();
            if (quota < 0) {
                throw BizException.badRequest("配额不能为负数（0 表示不设上限）");
            }
            Map<String, Object> cfg = storage.readConfig();
            int total = ((Number) cfg.get("totalGB")).intValue();
            int others = storage.allocatedGb(code);
            if (total > 0 && others + quota > total) {
                throw BizException.badRequest("其他租户已分配 " + others + " GB，本租户设 " + quota
                        + " GB 后将超过平台总容量 " + total + " GB（剩余可分配 "
                        + Math.max(total - others, 0) + " GB）。");
            }
        }

        jdbc.update("UPDATE tenants SET name=?, enabled=? WHERE code=?", name, enabled, code);
        if (quota != null) {
            jdbc.update("""
                    INSERT INTO tenant_quotas (tenant_code, quota_gb, updated_at)
                    VALUES (?, ?, now())
                    ON CONFLICT (tenant_code) DO UPDATE SET quota_gb=EXCLUDED.quota_gb, updated_at=now()
                    """, code, quota);
        }
        audit.write(user, "修改租户", code, "{}", UserController.clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("message", "租户信息已保存");
        return body;
    }

    @PutMapping("/tenants/{code}/enabled")
    public Map<String, Object> toggle(
            @PathVariable String code,
            @RequestBody TenantEnabledIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "tenant", "update");
        Map<String, Object> cur = tenantRowByCode(code);
        if (cur == null) {
            throw BizException.notFound("租户不存在");
        }
        if (!req.enabled() && RESERVED_TENANT_CODES.contains(code)) {
            throw BizException.badRequest("系统保留租户「" + code + "」不可停用");
        }
        if (!req.enabled() && code.equals(user.tenantCode())) {
            throw BizException.badRequest("不能停用当前登录账号所属的租户");
        }
        if (!req.enabled()) {
            Integer alive = jdbc.queryForObject("""
                    SELECT count(*) FROM users u JOIN tenants t ON t.id=u.tenant_id
                     WHERE t.code=? AND u.enabled
                    """, Integer.class, code);
            if (alive != null && alive > 0) {
                throw BizException.badRequest("该租户下仍有 " + alive + " 个启用账号，请先停用或迁移这些账号再停用租户");
            }
        }
        jdbc.update("UPDATE tenants SET enabled=? WHERE code=?", req.enabled(), code);
        audit.write(user, req.enabled() ? "启用租户" : "停用租户", code, "{}",
                UserController.clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("enabled", req.enabled());
        body.put("message", "租户「" + cur.get("name") + "」已" + (req.enabled() ? "启用" : "停用"));
        return body;
    }

    @DeleteMapping("/tenants/{code}")
    public Map<String, Object> delete(
            @PathVariable String code,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "tenant", "delete");
        Map<String, Object> cur = tenantRowByCode(code);
        if (cur == null) {
            throw BizException.notFound("租户不存在");
        }
        if (RESERVED_TENANT_CODES.contains(code)) {
            throw BizException.badRequest("系统保留租户「" + code + "」不可删除");
        }
        if (code.equals(user.tenantCode())) {
            throw BizException.badRequest("不能删除当前登录账号所属的租户");
        }
        Integer users = jdbc.queryForObject(
                "SELECT count(*) FROM users WHERE tenant_id=(SELECT id FROM tenants WHERE code=?)",
                Integer.class, code);
        if (users != null && users > 0) {
            throw BizException.conflict("该租户下仍有 " + users + " 个用户，请先迁移后再删除");
        }
        long[] st = storage.tenantIndexStats().get(code);
        long docs = st == null ? 0 : st[1];
        if (docs > 0) {
            throw BizException.conflict("该租户仍有 " + docs + " 条日志（logs-" + code
                    + "），请先在「日志空间」清理索引后再删除租户");
        }
        jdbc.update("DELETE FROM tenant_quotas WHERE tenant_code=?", code);
        jdbc.update("DELETE FROM tenants WHERE code=?", code);
        storage.dropTenantIndex(code);
        audit.write(user, "删除租户", cur.get("name") + "（" + code + "）", "{}",
                UserController.clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("message", "租户「" + cur.get("name") + "」已删除");
        return body;
    }

    // ---------------------------------------------------------------- namespace 映射

    @GetMapping("/namespace-mappings")
    public Map<String, Object> listMappings(
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        security.require(authorization, "tenant", "view");
        List<Map<String, Object>> items = jdbc.query("""
                SELECT m.namespace, m.tenant, m.note, m.updated_at,
                       t.name AS tenant_name, t.enabled AS tenant_enabled
                  FROM namespace_tenant m
                  LEFT JOIN tenants t ON t.code = m.tenant
                 ORDER BY m.namespace
                """, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("namespace", rs.getString("namespace"));
            m.put("tenant", rs.getString("tenant"));
            m.put("tenantName", rs.getString("tenant_name") == null ? "" : rs.getString("tenant_name"));
            m.put("tenantEnabled", rs.getBoolean("tenant_enabled"));
            m.put("note", rs.getString("note") == null ? "" : rs.getString("note"));
            m.put("updatedAt", TimeFmt.cst(rs.getObject("updated_at", OffsetDateTime.class)));
            return m;
        });

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("note", "未命中映射的 namespace 会被 ingest 拒收；接入新业务系统时先在这里登记。");
        return body;
    }

    @PostMapping("/namespace-mappings")
    public Map<String, Object> upsertMapping(
            @RequestBody NamespaceMappingIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "tenant", "update");
        String namespace = req.namespace() == null ? "" : req.namespace().trim();
        String tenant = req.tenant() == null ? "" : req.tenant().trim().toLowerCase();
        if (namespace.isEmpty() || tenant.isEmpty()) {
            throw BizException.badRequest("namespace 与 tenant 不能为空");
        }
        List<Map<String, Object>> trows = jdbc.queryForList(
                "SELECT code, name, enabled FROM tenants WHERE code=?", tenant);
        if (trows.isEmpty()) {
            throw BizException.notFound("租户 " + tenant + " 不存在");
        }
        if (!Boolean.TRUE.equals(trows.get(0).get("enabled"))) {
            throw BizException.badRequest("租户 " + tenant + " 已停用，不能接收日志");
        }
        jdbc.update("""
                INSERT INTO namespace_tenant (namespace, tenant, note, updated_at)
                VALUES (?, ?, ?, now())
                ON CONFLICT (namespace) DO UPDATE
                  SET tenant=EXCLUDED.tenant, note=EXCLUDED.note, updated_at=now()
                """, namespace, tenant, req.note() == null ? "" : req.note().trim());
        audit.write(user, "保存归属映射", namespace + " → " + tenant,
                "{\"namespace\":\"" + namespace + "\",\"tenant\":\"" + tenant + "\"}",
                UserController.clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("namespace", namespace);
        body.put("tenant", tenant);
        body.put("message", namespace + " 的日志将归属租户 " + tenant);
        return body;
    }

    @DeleteMapping("/namespace-mappings/{namespace}")
    public Map<String, Object> deleteMapping(
            @PathVariable String namespace,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "tenant", "update");
        List<String> rows = jdbc.queryForList(
                "SELECT tenant FROM namespace_tenant WHERE namespace=?", String.class, namespace);
        if (rows.isEmpty()) {
            throw BizException.notFound("映射不存在");
        }
        jdbc.update("DELETE FROM namespace_tenant WHERE namespace=?", namespace);
        audit.write(user, "删除归属映射", namespace, "{\"tenant\":\"" + rows.get(0) + "\"}",
                UserController.clientIp(request));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("message", "已删除 " + namespace + " 的归属映射");
        return body;
    }

    // ---------------------------------------------------------------- 内部

    private Map<String, Object> tenantRowByCode(String code) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT code, name, enabled FROM tenants WHERE code=?", code);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> tenantRow(Map<String, Object> r, Map<String, long[]> stats) {
        String code = (String) r.get("code");
        long[] st = stats.getOrDefault(code, new long[]{0L, 0L});
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("name", r.get("name"));
        m.put("enabled", r.get("enabled"));
        m.put("userCount", ((Number) r.get("user_count")).intValue());
        m.put("quotaGB", ((Number) r.get("quota_gb")).intValue());
        m.put("usedBytes", st[0]);
        m.put("docs", st[1]);
        m.put("isReserved", RESERVED_TENANT_CODES.contains(code));
        m.put("index", "logs-" + code);
        m.put("createdAt", TimeFmt.cst(r.get("created_at")));
        m.put("updatedAt", TimeFmt.cst(r.get("updated_at")));
        return m;
    }

    private Integer scalarInt(String sql, Object... args) {
        List<Integer> rows = jdbc.queryForList(sql, Integer.class, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    static boolean tenantCodeValid(String code) {
        if (code.length() < 2 || code.length() > 32) {
            return false;
        }
        char first = code.charAt(0);
        if (!Character.isLetter(first) || !Character.isLowerCase(first)) {
            return false;
        }
        for (char c : code.toCharArray()) {
            if (!(Character.isLowerCase(c) || Character.isDigit(c) || c == '_')) {
                return false;
            }
        }
        return true;
    }
}
