package com.nari.ruilog.alarm.web;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

import com.nari.ruilog.alarm.es.EsClient;
import com.nari.ruilog.alarm.security.AlarmSecurity;
import com.nari.ruilog.common.security.TenantSecurity;
import com.nari.ruilog.common.web.BizException;

/**
 * 告警中心：规则模板 / 租户规则 / 告警事件（Python alarm-service main.py 移植）。
 *
 * <p>事件是"实时判定 + 人工状态覆盖"的合成结果：命中事实来自 Elasticsearch，
 * 已恢复/维护中与处理人来自 alarm_event_states，两者在列表接口合并。
 * 判定结果按租户缓存 15 秒，避免每次刷新都打满检索集群。
 */
@RestController
public class AlarmController {

    private static final Logger log = LoggerFactory.getLogger(AlarmController.class);

    /**
     * 通知渠道：inapp=站内信（顶栏铃铛，平台自带、默认开启）；
     * sms/email 为既有渠道口径（当前仅作为标记位）；webhook 为历史值，外部推送由 ALARM_WEBHOOK_URL 决定。
     */
    private static final Set<String> NOTIFY_VALUES = Set.of("inapp", "sms", "email", "webhook");
    private static final Set<String> LEVELS = Set.of("严重", "警告", "提示");
    private static final long EVAL_CACHE_TTL = 15_000L;

    /** 真实业务数据源（与 log-generator 对齐，"关联数据源"下拉候选）。 */
    private static final List<String> REAL_SOURCES = List.of(
            "order-service", "user-service", "payment-gateway", "inventory-svc", "api-gateway");

    private final AlarmSecurity security;
    private final JdbcTemplate jdbc;
    private final NotificationService notifications;
    private final EsClient es;
    private final RuleEvaluator evaluator;

    private final Map<String, Object[]> evalCache = new ConcurrentHashMap<>();
    private final Map<String, Long> analysisLogTs = new ConcurrentHashMap<>();

    public AlarmController(AlarmSecurity security, JdbcTemplate jdbc, EsClient es,
                           NotificationService notifications) {
        this.security = security;
        this.jdbc = jdbc;
        this.es = es;
        this.notifications = notifications;
        this.evaluator = new RuleEvaluator(es);
    }

    static String indexFor(String tenant) {
        if (tenant == null || "all".equals(tenant) || "*".equals(tenant) || "".equals(tenant)) {
            return "logs-*";
        }
        return "logs-" + tenant;
    }

    // ==================================================================
    // 基础
    // ==================================================================
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("service", "alarm-service");
        return out;
    }

    @GetMapping("/")
    public Map<String, Object> root() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("service", "alarm-service");
        out.put("docs", "/docs");
        out.put("endpoints", List.of(
                "/rules (租户规则 CRUD)",
                "/templates (平台规则模板：列表/拉取)",
                "/events (规则实时判定的告警事件)",
                "/events/close (关闭/批量关闭)"));
        return out;
    }

    // ==================================================================
    // 规则模板
    // ==================================================================
    @GetMapping("/templates")
    public Map<String, Object> listTemplates(@RequestParam(defaultValue = "") String keyword,
                                             @RequestParam(defaultValue = "") String category,
                                             @RequestHeader(value = "Authorization", required = false) String auth) {
        security.currentIdentity(auth);
        StringBuilder sql = new StringBuilder("SELECT * FROM alarm_rule_templates WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (!keyword.isEmpty()) {
            sql.append(" AND (name ILIKE ? OR description ILIKE ?)");
            params.add("%" + keyword + "%");
            params.add("%" + keyword + "%");
        }
        if (!category.isEmpty()) {
            sql.append(" AND category = ?");
            params.add(category);
        }
        sql.append(" ORDER BY sort_order, id");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), params.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(rowToTemplate(r));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }

    @GetMapping("/templates/{templateId}")
    public Map<String, Object> getTemplate(@PathVariable long templateId,
                                           @RequestHeader(value = "Authorization", required = false) String auth) {
        security.currentIdentity(auth);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM alarm_rule_templates WHERE id = ?", templateId);
        if (rows.isEmpty()) {
            throw BizException.notFound("规则模板不存在");
        }
        return rowToTemplate(rows.get(0));
    }

    @PostMapping("/templates")
    public Map<String, Object> createTemplate(@RequestBody Map<String, Object> payload,
                                              @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        if (!security.isAdmin(identity)) {
            throw BizException.forbidden("仅平台管理员可维护规则模板");
        }
        Map<String, Object> body = validateRule(payload, true);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                INSERT INTO alarm_rule_templates
                    (name, category, description, match_source, match_log_class, match_source_type,
                     match_level, match_status_gte, keyword, window_minutes, threshold, level,
                     notify, enabled, owner, sort_order)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, body.get("name"), body.get("category"), body.get("description"),
                body.get("match_source"), body.get("match_log_class"), body.get("match_source_type"),
                body.get("match_level"), body.get("match_status_gte"), body.get("keyword"),
                body.get("window_minutes"), body.get("threshold"), body.get("level"),
                body.get("notify"), body.get("enabled"), body.get("owner"), body.get("sort_order"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", rows.get(0).get("id"));
        out.put("ok", true);
        return out;
    }

    @PutMapping("/templates/{templateId}")
    public Map<String, Object> updateTemplate(@PathVariable long templateId,
                                              @RequestBody Map<String, Object> payload,
                                              @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        if (!security.isAdmin(identity)) {
            throw BizException.forbidden("仅平台管理员可维护规则模板");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id FROM alarm_rule_templates WHERE id = ?", templateId);
        if (rows.isEmpty()) {
            throw BizException.notFound("规则模板不存在");
        }
        Map<String, Object> body = validateRule(payload, true);
        jdbc.update("""
                UPDATE alarm_rule_templates SET
                    name = ?, category = ?, description = ?, match_source = ?, match_log_class = ?,
                    match_source_type = ?, match_level = ?, match_status_gte = ?, keyword = ?,
                    window_minutes = ?, threshold = ?, level = ?, notify = ?, enabled = ?,
                    owner = ?, sort_order = ?, updated_at = now()
                 WHERE id = ?
                """, body.get("name"), body.get("category"), body.get("description"),
                body.get("match_source"), body.get("match_log_class"), body.get("match_source_type"),
                body.get("match_level"), body.get("match_status_gte"), body.get("keyword"),
                body.get("window_minutes"), body.get("threshold"), body.get("level"),
                body.get("notify"), body.get("enabled"), body.get("owner"), body.get("sort_order"),
                templateId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", templateId);
        out.put("ok", true);
        return out;
    }

    @DeleteMapping("/templates/{templateId}")
    public Map<String, Object> deleteTemplate(@PathVariable long templateId,
                                              @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        if (!security.isAdmin(identity)) {
            throw BizException.forbidden("仅平台管理员可维护规则模板");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id FROM alarm_rule_templates WHERE id = ?", templateId);
        if (rows.isEmpty()) {
            throw BizException.notFound("规则模板不存在");
        }
        jdbc.update("DELETE FROM alarm_rule_templates WHERE id = ?", templateId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", templateId);
        out.put("ok", true);
        return out;
    }

    /** 把模板拉取成当前租户的一条规则；模板本身不变，之后修改只影响本租户。 */
    @PostMapping("/templates/{templateId}/apply")
    public Map<String, Object> applyTemplate(@PathVariable long templateId,
                                             @RequestParam(required = false) String tenant,
                                             @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        if ("all".equals(t)) {
            throw BizException.badRequest("请先选择具体租户，再拉取规则模板");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM alarm_rule_templates WHERE id = ?", templateId);
        if (rows.isEmpty()) {
            throw BizException.notFound("规则模板不存在");
        }
        Map<String, Object> tpl = rows.get(0);
        List<Map<String, Object>> exists = jdbc.queryForList(
                "SELECT id FROM alarm_rules WHERE tenant = ? AND name = ?", t, tpl.get("name"));
        Map<String, Object> out = new LinkedHashMap<>();
        if (!exists.isEmpty()) {
            out.put("id", exists.get(0).get("id"));
            out.put("ok", true);
            out.put("existing", true);
            out.put("tenant", t);
            return out;
        }
        List<Map<String, Object>> inserted = jdbc.queryForList("""
                INSERT INTO alarm_rules
                    (tenant, name, match_source, match_log_class, match_source_type,
                     match_level, match_status_gte, keyword, window_minutes, threshold,
                     level, notify, enabled, owner)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, t, tpl.get("name"), tpl.get("match_source"), tpl.get("match_log_class"),
                tpl.get("match_source_type"), tpl.get("match_level"), tpl.get("match_status_gte"),
                tpl.get("keyword"), tpl.get("window_minutes"), tpl.get("threshold"),
                tpl.get("level"), tpl.get("notify") == null ? "" : tpl.get("notify"),
                tpl.get("enabled"), tpl.get("owner") == null || "".equals(tpl.get("owner"))
                        ? "system" : tpl.get("owner"));
        evalCache.clear();
        out.put("id", inserted.get(0).get("id"));
        out.put("ok", true);
        out.put("existing", false);
        out.put("tenant", t);
        return out;
    }

    // ==================================================================
    // 租户规则
    // ==================================================================
    @GetMapping("/rules")
    public Map<String, Object> listRules(@RequestParam(required = false) String tenant,
                                         @RequestParam(defaultValue = "") String keyword,
                                         @RequestParam(defaultValue = "") String level,
                                         @RequestParam(defaultValue = "") String enabled,
                                         @RequestParam(defaultValue = "") String owner,
                                         @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        StringBuilder sql = new StringBuilder("SELECT * FROM alarm_rules WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (!"all".equals(t)) {
            // 只看本租户规则；平台共享配置在模板库，不在这里混入
            sql.append(" AND tenant = ?");
            params.add(t);
        }
        if (!keyword.isEmpty()) {
            sql.append(" AND name ILIKE ?");
            params.add("%" + keyword + "%");
        }
        if (!level.isEmpty()) {
            sql.append(" AND level = ?");
            params.add(level);
        }
        if ("true".equals(enabled) || "false".equals(enabled)) {
            sql.append(" AND enabled = ?");
            params.add("true".equals(enabled));
        }
        if (!owner.isEmpty()) {
            sql.append(" AND owner ILIKE ?");
            params.add("%" + owner + "%");
        }
        sql.append(" ORDER BY id");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), params.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(rowToRule(r));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        out.put("tenant", t);
        return out;
    }

    @PostMapping("/rules")
    public Map<String, Object> createRule(@RequestBody Map<String, Object> payload,
                                          @RequestParam(required = false) String tenant,
                                          @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        if ("all".equals(t)) {
            throw BizException.badRequest("规则必须归属具体租户；平台共享配置请维护规则模板");
        }
        Map<String, Object> body = validateRule(payload, false);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                INSERT INTO alarm_rules
                    (tenant, name, match_source, match_log_class, match_source_type,
                     match_level, match_status_gte, keyword,
                     window_minutes, threshold, level, notify, enabled, owner)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, t, body.get("name"), body.get("match_source"), body.get("match_log_class"),
                body.get("match_source_type"), body.get("match_level"), body.get("match_status_gte"),
                body.get("keyword"), body.get("window_minutes"), body.get("threshold"),
                body.get("level"), body.get("notify"), body.get("enabled"), body.get("owner"));
        evalCache.clear();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", rows.get(0).get("id"));
        out.put("ok", true);
        out.put("tenant", t);
        return out;
    }

    @GetMapping("/rules/{ruleId}")
    public Map<String, Object> getRule(@PathVariable long ruleId,
                                       @RequestParam(required = false) String tenant,
                                       @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM alarm_rules WHERE id = ?", ruleId);
        if (rows.isEmpty() || !ruleVisible(rows.get(0), t)) {
            throw BizException.notFound("规则不存在");
        }
        return rowToRule(rows.get(0));
    }

    @PutMapping("/rules/{ruleId}")
    public Map<String, Object> updateRule(@PathVariable long ruleId,
                                          @RequestBody Map<String, Object> payload,
                                          @RequestParam(required = false) String tenant,
                                          @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM alarm_rules WHERE id = ?", ruleId);
        if (rows.isEmpty() || !ruleVisible(rows.get(0), t)) {
            throw BizException.notFound("规则不存在");
        }
        if (!ruleWritable(rows.get(0), t)) {
            throw BizException.forbidden("无权修改该租户的告警规则");
        }
        Map<String, Object> body = validateRule(payload, false);
        jdbc.update("""
                UPDATE alarm_rules SET
                    name = ?, match_source = ?, match_log_class = ?, match_source_type = ?,
                    match_level = ?, match_status_gte = ?, keyword = ?,
                    window_minutes = ?, threshold = ?, level = ?, notify = ?, enabled = ?,
                    owner = ?, updated_at = now()
                 WHERE id = ?
                """, body.get("name"), body.get("match_source"), body.get("match_log_class"),
                body.get("match_source_type"), body.get("match_level"), body.get("match_status_gte"),
                body.get("keyword"), body.get("window_minutes"), body.get("threshold"),
                body.get("level"), body.get("notify"), body.get("enabled"), body.get("owner"), ruleId);
        evalCache.clear();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", ruleId);
        out.put("ok", true);
        return out;
    }

    @DeleteMapping("/rules/{ruleId}")
    public Map<String, Object> deleteRule(@PathVariable long ruleId,
                                          @RequestParam(required = false) String tenant,
                                          @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM alarm_rules WHERE id = ?", ruleId);
        if (rows.isEmpty() || !ruleVisible(rows.get(0), t)) {
            throw BizException.notFound("规则不存在");
        }
        if (!ruleWritable(rows.get(0), t)) {
            throw BizException.forbidden("无权删除该租户的告警规则");
        }
        jdbc.update("DELETE FROM alarm_rules WHERE id = ?", ruleId);
        evalCache.clear();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", ruleId);
        out.put("ok", true);
        return out;
    }

    @PostMapping("/rules/{ruleId}/toggle")
    public Map<String, Object> toggleRule(@PathVariable long ruleId,
                                          @RequestBody(required = false) Map<String, Object> payload,
                                          @RequestParam(required = false) String tenant,
                                          @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM alarm_rules WHERE id = ?", ruleId);
        if (rows.isEmpty() || !ruleVisible(rows.get(0), t)) {
            throw BizException.notFound("规则不存在");
        }
        if (!ruleWritable(rows.get(0), t)) {
            throw BizException.forbidden("无权启停该租户的告警规则");
        }
        Object raw = payload == null ? null : payload.get("enabled");
        boolean enabled = raw == null || Boolean.parseBoolean(String.valueOf(raw));
        jdbc.update("UPDATE alarm_rules SET enabled = ?, updated_at = now() WHERE id = ?", enabled, ruleId);
        evalCache.clear();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", ruleId);
        out.put("enabled", enabled);
        out.put("ok", true);
        return out;
    }

    // ==================================================================
    // 告警事件
    // ==================================================================
    @GetMapping("/events")
    public Map<String, Object> listEvents(@RequestParam(required = false) String tenant,
                                          @RequestParam(defaultValue = "") String keyword,
                                          @RequestParam(defaultValue = "") String level,
                                          @RequestParam(defaultValue = "") String status,
                                          @RequestParam(defaultValue = "") String eventType,
                                          @RequestParam(defaultValue = "") String source,
                                          @RequestParam(defaultValue = "") String date,
                                          @RequestParam(defaultValue = "1") int page,
                                          @RequestParam(defaultValue = "20") int pageSize,
                                          @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        List<Map<String, Object>> events = buildEvents(t);

        String kw = keyword.trim().toLowerCase();
        List<Map<String, Object>> filtered = new ArrayList<>();
        for (Map<String, Object> e : events) {
            String name = RuleEvaluator.str(e.get("name")).toLowerCase();
            String src = RuleEvaluator.str(e.get("source")).toLowerCase();
            if (!kw.isEmpty() && !name.contains(kw) && !src.contains(kw)) {
                continue;
            }
            if (!level.isEmpty() && !level.equals(e.get("level"))) {
                continue;
            }
            if (!status.isEmpty() && !status.equals(e.get("status"))) {
                continue;
            }
            if (!eventType.isEmpty() && !eventType.equals(e.get("eventType"))) {
                continue;
            }
            if (!source.isEmpty() && !RuleEvaluator.str(e.get("source")).contains(source)) {
                continue;
            }
            if (!date.isEmpty() && !RuleEvaluator.str(e.get("firstSeen")).startsWith(date)) {
                continue;
            }
            filtered.add(e);
        }
        int p = Math.max(1, page);
        int size = Math.max(1, Math.min(200, pageSize));
        int start = Math.min(filtered.size(), (p - 1) * size);
        int end = Math.min(filtered.size(), start + size);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", filtered.size());
        out.put("page", p);
        out.put("pageSize", size);
        out.put("items", new ArrayList<>(filtered.subList(start, end)));
        return out;
    }

    @GetMapping("/events/{eventId}/related-query")
    public Map<String, Object> eventRelatedQuery(@PathVariable String eventId,
                                                 @RequestParam(required = false) String tenant,
                                                 @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        Map<String, Object> ev = findEvent(buildEvents(t), eventId);
        if (ev == null) {
            throw BizException.notFound("事件不存在或当前未触发");
        }
        if ("platform_health".equals(ev.get("eventType"))) {
            throw BizException.badRequest("平台自监测事件没有关联日志");
        }
        String rid = RuleEvaluator.str(ev.get("ruleId"));
        int cut = rid.lastIndexOf(':');
        if (cut >= 0) {
            rid = rid.substring(cut + 1);
        }
        Map<String, Object> rule;
        List<Map<String, Object>> rows = rid.matches("\\d+")
                ? jdbc.queryForList("SELECT * FROM alarm_rules WHERE id = ?", Long.parseLong(rid))
                : List.of();
        if (!rows.isEmpty()) {
            rule = new LinkedHashMap<>(rows.get(0));
        } else {
            // 规则已被删除时的降级：只用事件里残留的条件信息
            rule = new LinkedHashMap<>();
            Map<String, Object> smp = RuleEvaluator.mapOf(ev.get("sample"));
            rule.put("match_source", "全部数据源".equals(ev.get("source")) ? null : ev.get("source"));
            rule.put("match_log_class", ev.get("matchLogClass"));
            rule.put("match_source_type", ev.get("matchSourceType"));
            rule.put("match_level", ev.get("matchLevel") == null ? smp.get("level") : ev.get("matchLevel"));
            rule.put("match_status_gte", ev.get("matchStatusGte"));
            rule.put("keyword", ev.get("keyword"));
            rule.put("window_minutes", ev.get("windowMinutes") == null ? 5 : ev.get("windowMinutes"));
        }
        return evaluator.buildRelatedPql(rule, ev, t);
    }

    @GetMapping("/events/{eventId}")
    public Map<String, Object> eventDetail(@PathVariable String eventId,
                                           @RequestParam(required = false) String tenant,
                                           @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        Map<String, Object> ev = findEvent(buildEvents(t), eventId);
        if (ev == null) {
            throw BizException.notFound("事件不存在或当前未触发");
        }
        return ev;
    }

    @PostMapping("/events/close")
    public Map<String, Object> closeEvents(@RequestBody(required = false) Map<String, Object> payload,
                                           @RequestParam(required = false) String tenant,
                                           @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        List<Object> ids = payload == null ? List.of() : RuleEvaluator.listOf(payload.get("ids"));
        if (ids.isEmpty()) {
            throw BizException.badRequest("ids 不能为空");
        }
        String reason = payload.get("reason") == null ? null : String.valueOf(payload.get("reason"));
        String handler = payload.get("handler") == null ? null : String.valueOf(payload.get("handler"));
        List<Map<String, Object>> visible = buildEvents(t);
        int skipped = 0;
        int closed = 0;
        for (Object id : ids) {
            String eid = String.valueOf(id);
            String et = eventTenant(t, visible, eid);
            // 已恢复的事件直接跳过：重复关闭会覆盖首个处理人与关闭时间，关闭后的新命中判定也跟着漂移
            if ("已恢复".equals(eventStatus(et, eid))) {
                skipped++;
                continue;
            }
            setEventState(et, eid, "已恢复", handler, reason);
            closed++;
        }
        if (closed > 0) {
            List<String> shown = new ArrayList<>();
            for (Object id : ids.subList(0, Math.min(10, ids.size()))) {
                shown.add(String.valueOf(id));
            }
            log.info("告警消缺：用户 {} 关闭 {} 个告警事件（{}），原因：{}",
                    handler == null || handler.isEmpty() ? "未署名" : handler, closed,
                    String.join("、", shown),
                    reason == null || reason.isEmpty() ? "未填写" : reason);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("closed", closed);
        out.put("skipped", skipped);
        return out;
    }

    @PostMapping("/events/{eventId}/close")
    public Map<String, Object> closeOne(@PathVariable String eventId,
                                        @RequestBody(required = false) Map<String, Object> payload,
                                        @RequestParam(required = false) String tenant,
                                        @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        Map<String, Object> out = new LinkedHashMap<>();
        String et = eventTenant(t, buildEvents(t), eventId);
        if ("已恢复".equals(eventStatus(et, eventId))) {
            out.put("ok", true);
            out.put("eventId", eventId);
            out.put("status", "已恢复");
            out.put("skipped", true);
            return out;
        }
        setEventState(et, eventId, "已恢复",
                payload == null ? null : RuleEvaluator.str(payload.get("handler")),
                payload == null ? null : RuleEvaluator.str(payload.get("reason")));
        out.put("ok", true);
        out.put("eventId", eventId);
        out.put("status", "已恢复");
        return out;
    }

    @PostMapping("/events/{eventId}/maintain")
    public Map<String, Object> maintainOne(@PathVariable String eventId,
                                           @RequestBody(required = false) Map<String, Object> payload,
                                           @RequestParam(required = false) String tenant,
                                           @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String t = security.resolveTenant(identity, tenant);
        String et = eventTenant(t, buildEvents(t), eventId);
        setEventState(et, eventId, "维护中",
                payload == null ? null : RuleEvaluator.str(payload.get("handler")),
                payload == null ? null : RuleEvaluator.str(payload.get("reason")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("eventId", eventId);
        out.put("status", "维护中");
        return out;
    }

    // ==================================================================
    // 事件判定
    // ==================================================================
    List<Map<String, Object>> buildEvents(String tenant) {
        long t0 = System.currentTimeMillis();
        Object[] cached = evalCache.get(tenant);
        if (cached != null && System.currentTimeMillis() - (long) cached[0] < EVAL_CACHE_TTL) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> data = (List<Map<String, Object>>) cached[1];
            return data;
        }
        long now = System.currentTimeMillis();
        // 规则严格按归属租户取用：避免 A 租户规则扫描 B 租户日志产生串租户告警
        List<Map<String, Object>> rules = "all".equals(tenant)
                ? jdbc.queryForList("SELECT * FROM alarm_rules WHERE enabled = TRUE ORDER BY id")
                : jdbc.queryForList("SELECT * FROM alarm_rules WHERE enabled = TRUE AND tenant = ? ORDER BY id",
                        tenant);

        List<Map<String, Object>> events = new ArrayList<>();
        Map<String, String> idxByTenant = new HashMap<>();
        for (Map<String, Object> r : rules) {
            // 规则只看自己租户的索引，否则“全部租户”下每条规则都会扫 logs-*，同一批日志被重复计数
            String ruleTenant = RuleEvaluator.str(r.get("tenant"));
            Map<String, Object> ev;
            try {
                ev = evaluator.evaluate(r, idxByTenant.computeIfAbsent(ruleTenant, AlarmController::indexFor), now);
            } catch (BizException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                log.warn("告警分析异常：规则「{}」评估失败，已跳过，原因 {}", r.get("name"), ex.getMessage());
                continue;
            }
            if (ev == null) {
                continue;
            }
            String eventId = "rule:" + r.get("id");
            ev.put("id", eventId);
            ev.put("eventType", "log_rule");
            ev.put("tenant", ruleTenant);

            List<Map<String, Object>> st = jdbc.queryForList(
                    "SELECT status, handler, reason, updated_at FROM alarm_event_states "
                            + "WHERE tenant = ? AND event_id = ?", ruleTenant, eventId);
            if (!st.isEmpty()) {
                Map<String, Object> state = st.get(0);
                if (closedEventHasNewHit(state, ev)) {
                    // 关闭后又出现新日志：视为一次新告警，重新计一个通知批次
                    notifications.resetEpisode(ruleTenant, eventId);
                    setEventState(ruleTenant, eventId, "告警中", null, null);
                    state.put("status", "告警中");
                    state.put("handler", null);
                    state.put("reason", null);
                }
                ev.put("status", state.get("status"));
                ev.put("handler", state.get("handler"));
                ev.put("closeReason", state.get("reason"));
            } else {
                ev.put("status", "告警中");
                ev.put("handler", null);
                ev.put("closeReason", null);
            }
            events.add(ev);
        }
        // 平台自监测事件与日志规则事件合并为一个入口，前端按 eventType 分型
        events.addAll(buildPlatformEvents(tenant));

        Map<String, String> aliases = sourceAliases(tenant);
        for (Map<String, Object> e : events) {
            if ("platform_health".equals(e.get("eventType"))) {
                e.put("sourceName", "平台自监测");
                continue;
            }
            e.put("sourceName", aliases.getOrDefault(RuleEvaluator.str(e.get("source")),
                    RuleEvaluator.str(e.get("source"))));
            List<String> names = new ArrayList<>();
            for (Object s : RuleEvaluator.listOf(e.get("matchedSources"))) {
                names.add(aliases.getOrDefault(String.valueOf(s), String.valueOf(s)));
            }
            e.put("matchedSourceNames", names);
            if (e.get("sample") instanceof Map<?, ?> smpRaw) {
                Map<String, Object> smp = RuleEvaluator.mapOf(smpRaw);
                smp.put("sourceName", aliases.getOrDefault(RuleEvaluator.str(smp.get("source")),
                        RuleEvaluator.str(smp.get("source"))));
            }
        }
        events.sort(Comparator.comparingLong(
                (Map<String, Object> e) -> e.get("firstSeenTs") instanceof Number n ? n.longValue() : 0L)
                .reversed());

        evalCache.put(tenant, new Object[] {System.currentTimeMillis(), events});

        long nowSec = System.currentTimeMillis();
        Long last = analysisLogTs.get(tenant);
        if (last == null || nowSec - last >= 60_000L) {
            analysisLogTs.put(tenant, nowSec);
            long fired = events.stream().filter(e -> "log_rule".equals(e.get("eventType"))).count();
            log.info("告警分析完成：租户 {}，评估 {} 条规则，命中 {} 条，累计事件 {} 条，耗时 {}ms",
                    tenant, rules.size(), fired, events.size(), System.currentTimeMillis() - t0);
        }
        return events;
    }

    /** 已关闭事件是否出现"关闭之后"的新命中：有则说明这是一次新告警。 */
    private static boolean closedEventHasNewHit(Map<String, Object> state, Map<String, Object> ev) {
        if (!"已恢复".equals(state.get("status"))) {
            return false;
        }
        Long closedMs = AlarmTime.toLocalMs(state.get("updated_at"));
        Long lastMs = ev.get("lastSeenTs") instanceof Number n ? n.longValue() : null;
        return closedMs != null && lastMs != null && lastMs > closedMs;
    }

    /** 平台告警的人工关闭是否覆盖本次告警：关闭时间 >= 本次 first_seen 才算关掉。 */
    private static boolean platformClosedCoversEvent(Map<String, Object> state, Long firstMs) {
        if (!"已恢复".equals(state.get("status"))) {
            return false;
        }
        Long closedMs = AlarmTime.toLocalMs(state.get("updated_at"));
        return closedMs != null && firstMs != null && closedMs >= firstMs;
    }

    /** system-service 落库的平台组件告警 → 统一事件结构（人工状态仍按租户维度）。 */
    List<Map<String, Object>> buildPlatformEvents(String tenant) {
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList(
                    "SELECT event_id, name, level, source, component, group_name,"
                            + " health_status, detail, status, first_seen, last_seen"
                            + " FROM platform_health_events WHERE status = '告警中'"
                            // 数据源静默事件按租户隔离；health:*/mq:* 等平台级事件对所有租户可见
                            + " AND (event_id NOT LIKE 'source:%'"
                            + "      OR event_id LIKE CONCAT('source:', ?, ':%'))"
                            + " ORDER BY last_seen DESC", tenant);
        } catch (RuntimeException ex) {
            // 表尚未建立或 system-service 未启动时，不能拖垮日志告警列表
            log.warn("平台自监测事件读取跳过：{}", ex.getMessage());
            return new ArrayList<>();
        }
        List<Map<String, Object>> events = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Map<String, Object> r : rows) {
            String eid = RuleEvaluator.str(r.get("event_id"));
            if (eid.isEmpty()) {
                continue;
            }
            // 平台健康事件表存 UTC naive，需按 UTC 解释（其余表为带时区/本地时间，走 toLocalMs）
            Long firstMs = AlarmTime.toLocalMsUtcNaive(r.get("first_seen"));
            Long lastMs = AlarmTime.toLocalMsUtcNaive(r.get("last_seen"));
            String status = "告警中";
            Object handler = null;
            Object closeReason = null;
            List<Map<String, Object>> st;
            try {
                st = jdbc.queryForList("SELECT status, handler, reason, updated_at FROM alarm_event_states "
                        + "WHERE tenant = ? AND event_id = ?", tenant, eid);
            } catch (RuntimeException ex) {
                st = List.of();
            }
            if (!st.isEmpty()) {
                Map<String, Object> state = st.get(0);
                if ("维护中".equals(state.get("status"))) {
                    status = "维护中";
                    handler = state.get("handler");
                    closeReason = state.get("reason");
                } else if ("已恢复".equals(state.get("status"))) {
                    if (platformClosedCoversEvent(state, firstMs)) {
                        status = "已恢复";
                        handler = state.get("handler");
                        closeReason = state.get("reason");
                    } else if (firstMs != null) {
                        // 关闭后再次故障：与日志告警一致，自动回到告警中
                        setEventState(tenant, eid, "告警中", null, null);
                    }
                }
            }
            String evTenant = "platform";
            if (eid.startsWith("source:")) {
                String rest = eid.substring("source:".length());
                int cut = rest.indexOf(':');
                evTenant = cut > 0 ? rest.substring(0, cut) : rest;
            }
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("id", eid);
            ev.put("eventType", "platform_health");
            ev.put("tenant", evTenant);
            ev.put("ruleId", null);
            ev.put("name", r.get("name") == null ? "平台组件异常" : r.get("name"));
            ev.put("level", r.get("level") == null ? "警告" : r.get("level"));
            ev.put("source", r.get("source") == null ? "平台自监测" : r.get("source"));
            ev.put("sourceName", "平台自监测");
            ev.put("windowMinutes", null);
            ev.put("threshold", null);
            ev.put("count", null);
            ev.put("firstSeen", AlarmTime.toLocalUtcNaive(r.get("first_seen")));
            ev.put("firstSeenTs", firstMs);
            ev.put("lastSeen", AlarmTime.toLocalUtcNaive(r.get("last_seen")));
            ev.put("lastSeenTs", lastMs);
            ev.put("durationSec", Math.max(0, (now - (firstMs == null ? now : firstMs)) / 1000));
            ev.put("matchedSources", new ArrayList<>());
            ev.put("matchedHosts", new ArrayList<>());
            ev.put("sample", null);
            ev.put("status", status);
            ev.put("handler", handler);
            ev.put("closeReason", closeReason);
            ev.put("detail", r.get("detail") == null ? "" : r.get("detail"));
            ev.put("component", r.get("component"));
            ev.put("group", r.get("group_name"));
            ev.put("healthStatus", r.get("health_status"));
            events.add(ev);
        }
        return events;
    }

    private String eventStatus(String tenant, String eventId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status FROM alarm_event_states WHERE tenant = ? AND event_id = ?", tenant, eventId);
        return rows.isEmpty() ? null : RuleEvaluator.str(rows.get(0).get("status"));
    }

    void setEventState(String tenant, String eventId, String status, Object handler, Object reason) {
        jdbc.update("""
                INSERT INTO alarm_event_states (tenant, event_id, status, handler, reason, updated_at)
                VALUES (?, ?, ?, ?, ?, now())
                ON CONFLICT (tenant, event_id) DO UPDATE
                    SET status = EXCLUDED.status, handler = EXCLUDED.handler,
                        reason = EXCLUDED.reason, updated_at = now()
                """, tenant, eventId, status, handler, reason);
        // 状态变更立即可见；跨租户视图缓存也要一起失效
        evalCache.remove(tenant);
        evalCache.remove("all");
    }

    /** 写状态时用的租户：事件自带归属租户（全部租户视图下不能都记到 all）。 */
    private static String eventTenant(String scope, List<Map<String, Object>> events, String eventId) {
        Map<String, Object> ev = findEvent(events, eventId);
        String et = ev == null ? "" : RuleEvaluator.str(ev.get("tenant"));
        if (et.isEmpty() || "all".equals(et) || "platform".equals(et)) {
            return scope;
        }
        return et;
    }

    private static Map<String, Object> findEvent(List<Map<String, Object>> events, String eventId) {
        for (Map<String, Object> e : events) {
            if (eventId.equals(e.get("id"))) {
                return e;
            }
        }
        return null;
    }

    /** 数据源显示名：source_key → display_name；没配显示名就回落到原始标识。 */
    Map<String, String> sourceAliases(String tenant) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows;
            if (tenant == null || "all".equals(tenant) || "*".equals(tenant) || "".equals(tenant)) {
                rows = jdbc.queryForList("SELECT source_key, display_name FROM data_sources "
                        + "WHERE display_name IS NOT NULL AND display_name <> ''");
            } else {
                rows = jdbc.queryForList("SELECT source_key, display_name FROM data_sources "
                        + "WHERE tenant IN (?, 'all') AND display_name IS NOT NULL AND display_name <> ''", tenant);
            }
            for (Map<String, Object> r : rows) {
                out.put(RuleEvaluator.str(r.get("source_key")), RuleEvaluator.str(r.get("display_name")));
            }
        } catch (RuntimeException ex) {
            log.warn("数据源别名加载跳过（使用内置映射）：{}", ex.getMessage());
        }
        return out;
    }

    // ==================================================================
    // 行映射与校验
    // ==================================================================
    private static void put(Map<String, Object> out, String key, Object value) {
        out.put(key, value);
    }

    Map<String, Object> rowToRule(Map<String, Object> r) {
        List<String> notify = new ArrayList<>();
        for (String x : RuleEvaluator.str(r.get("notify")).split(",")) {
            if (!x.isEmpty()) {
                notify.add(x);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        put(out, "id", r.get("id"));
        put(out, "tenant", r.get("tenant"));
        put(out, "name", r.get("name"));
        put(out, "matchSource", r.get("match_source"));
        put(out, "matchLogClass", r.get("match_log_class"));
        put(out, "matchSourceType", r.get("match_source_type"));
        put(out, "matchLevel", r.get("match_level"));
        put(out, "matchStatusGte", r.get("match_status_gte"));
        put(out, "keyword", r.get("keyword"));
        put(out, "windowMinutes", r.get("window_minutes"));
        put(out, "threshold", r.get("threshold"));
        put(out, "level", r.get("level"));
        put(out, "notify", notify);
        put(out, "enabled", r.get("enabled"));
        put(out, "owner", r.get("owner"));
        put(out, "createdAt", AlarmTime.toLocal(r.get("created_at")));
        put(out, "updatedAt", AlarmTime.toLocal(r.get("updated_at")));
        return out;
    }

    Map<String, Object> rowToTemplate(Map<String, Object> r) {
        List<String> notify = new ArrayList<>();
        for (String x : RuleEvaluator.str(r.get("notify")).split(",")) {
            if (!x.isEmpty()) {
                notify.add(x);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        put(out, "id", r.get("id"));
        put(out, "name", r.get("name"));
        put(out, "category", r.get("category") == null || "".equals(r.get("category")) ? "通用" : r.get("category"));
        put(out, "description", r.get("description") == null ? "" : r.get("description"));
        put(out, "matchSource", r.get("match_source"));
        put(out, "matchLogClass", r.get("match_log_class"));
        put(out, "matchSourceType", r.get("match_source_type"));
        put(out, "matchLevel", r.get("match_level"));
        put(out, "matchStatusGte", r.get("match_status_gte"));
        put(out, "keyword", r.get("keyword"));
        put(out, "windowMinutes", r.get("window_minutes"));
        put(out, "threshold", r.get("threshold"));
        put(out, "level", r.get("level"));
        put(out, "notify", notify);
        put(out, "enabled", r.get("enabled"));
        put(out, "owner", r.get("owner"));
        put(out, "sortOrder", r.get("sort_order") == null ? 0 : r.get("sort_order"));
        put(out, "createdAt", AlarmTime.toLocal(r.get("created_at")));
        put(out, "updatedAt", AlarmTime.toLocal(r.get("updated_at")));
        return out;
    }

    /**
     * 校验并归一化规则请求体（对应 Python RuleIn 的 pydantic 校验）。
     *
     * <p>notify 在库里是逗号串、在接口上是数组：这里是唯一的转换点，
     * 非法渠道按 422 拒绝，避免写进库变成前端不认识的渠道。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> validateRule(Map<String, Object> payload, boolean template) {
        String name = RuleEvaluator.str(payload.get("name")).trim();
        if (name.isEmpty()) {
            throw new BizException(422, "name 不能为空");
        }
        if (name.length() > 120) {
            throw new BizException(422, "name 长度不能超过 120");
        }
        List<String> notify = new ArrayList<>();
        Object rawNotify = payload.get("notify");
        if (rawNotify instanceof List<?> list) {
            for (Object item : list) {
                String v = String.valueOf(item);
                if (!NOTIFY_VALUES.contains(v)) {
                    throw new BizException(422, "不支持的通知方式：" + v);
                }
                notify.add(v);
            }
        } else if (rawNotify != null && !"".equals(rawNotify)) {
            for (String v : String.valueOf(rawNotify).split(",")) {
                String s = v.trim();
                if (s.isEmpty()) {
                    continue;
                }
                if (!NOTIFY_VALUES.contains(s)) {
                    throw new BizException(422, "不支持的通知方式：" + s);
                }
                notify.add(s);
            }
        }
        String level = RuleEvaluator.str(payload.get("level")).isEmpty() ? "警告"
                : RuleEvaluator.str(payload.get("level"));
        if (!LEVELS.contains(level)) {
            throw new BizException(422, "不支持告警级别：" + level);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("category", RuleEvaluator.str(payload.get("category")).isEmpty() ? "通用"
                : RuleEvaluator.str(payload.get("category")));
        out.put("description", RuleEvaluator.str(payload.get("description")));
        out.put("match_source", blankToNull(payload.get("match_source")));
        out.put("match_log_class", blankToNull(payload.get("match_log_class")));
        out.put("match_source_type", blankToNull(payload.get("match_source_type")));
        out.put("match_level", blankToNull(payload.get("match_level")));
        out.put("match_status_gte", payload.get("match_status_gte"));
        out.put("keyword", blankToNull(payload.get("keyword")));
        out.put("window_minutes", payload.get("window_minutes") == null ? 5
                : RuleEvaluator.intOf(payload.get("window_minutes"), 5));
        out.put("threshold", payload.get("threshold") == null ? 1
                : RuleEvaluator.intOf(payload.get("threshold"), 1));
        out.put("level", level);
        out.put("notify", String.join(",", notify));
        Object enabled = payload.get("enabled");
        out.put("enabled", enabled == null || Boolean.parseBoolean(String.valueOf(enabled)));
        out.put("owner", RuleEvaluator.str(payload.get("owner")).isEmpty() ? "system"
                : RuleEvaluator.str(payload.get("owner")));
        if (template) {
            String category = RuleEvaluator.str(payload.get("category"));
            out.put("category", category.isEmpty() ? "通用" : category);
            out.put("sort_order", payload.get("sort_order") == null ? 0
                    : RuleEvaluator.intOf(payload.get("sort_order"), 0));
        }
        return out;
    }

    private static Object blankToNull(Object v) {
        return v == null || "".equals(String.valueOf(v)) ? null : v;
    }

    private static boolean ruleVisible(Map<String, Object> rule, String tenant) {
        if ("all".equals(tenant)) {
            return true;
        }
        return tenant.equals(RuleEvaluator.str(rule.get("tenant")));
    }

    private static boolean ruleWritable(Map<String, Object> rule, String tenant) {
        return "all".equals(tenant) || tenant.equals(RuleEvaluator.str(rule.get("tenant")));
    }

    static List<String> realSources() {
        return new ArrayList<>(new LinkedHashSet<>(REAL_SOURCES));
    }
}
