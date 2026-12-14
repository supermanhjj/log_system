package com.nari.ruilog.alarm.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import com.nari.ruilog.common.db.RuiLogJdbcTemplate;
import org.springframework.stereotype.Component;


/**
 * 告警库建表 + 模板种子 + 历史数据迁移（Python init_db 移植）。
 *
 * <p>初始化失败不阻塞启动：开发期 PG 暂时不可用时，规则/事件接口会返回明确错误，
 * 但服务本身仍应起来（否则现场排查时连 /health 都看不到）。
 */
@Component
public class AlarmBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AlarmBootstrap.class);

    private final RuiLogJdbcTemplate jdbc;

    public AlarmBootstrap(RuiLogJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(org.springframework.boot.ApplicationArguments args) {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS alarm_rules (
                        id SERIAL PRIMARY KEY,
                        tenant TEXT NOT NULL DEFAULT 'default',
                        name TEXT NOT NULL,
                        match_source TEXT,
                        match_log_class TEXT,
                        match_source_type TEXT,
                        match_level TEXT,
                        match_status_gte INT,
                        keyword TEXT,
                        window_minutes INT NOT NULL DEFAULT 5,
                        threshold INT NOT NULL DEFAULT 1,
                        level TEXT NOT NULL DEFAULT '警告',
                        notify TEXT NOT NULL DEFAULT '',
                        enabled BOOLEAN NOT NULL DEFAULT TRUE,
                        owner TEXT NOT NULL DEFAULT 'system',
                        created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                    )
                    """);
            jdbc.execute("ALTER TABLE alarm_rules ADD COLUMN IF NOT EXISTS tenant TEXT NOT NULL DEFAULT 'default'");
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_alarm_rules_tenant ON alarm_rules (tenant)");

            // 平台共享配置改"规则模板"：模板只是定义，不参与实时判定
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS alarm_rule_templates (
                        id SERIAL PRIMARY KEY,
                        name TEXT NOT NULL,
                        category TEXT NOT NULL DEFAULT '通用',
                        description TEXT NOT NULL DEFAULT '',
                        match_source TEXT,
                        match_log_class TEXT,
                        match_source_type TEXT,
                        match_level TEXT,
                        match_status_gte INT,
                        keyword TEXT,
                        window_minutes INT NOT NULL DEFAULT 5,
                        threshold INT NOT NULL DEFAULT 1,
                        level TEXT NOT NULL DEFAULT '警告',
                        notify TEXT NOT NULL DEFAULT '',
                        enabled BOOLEAN NOT NULL DEFAULT TRUE,
                        owner TEXT NOT NULL DEFAULT 'system',
                        sort_order INT NOT NULL DEFAULT 0,
                        created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                    )
                    """);
            jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_alarm_rule_templates_name "
                    + "ON alarm_rule_templates (name)");
            jdbc.execute("ALTER TABLE alarm_rules ADD COLUMN IF NOT EXISTS match_log_class TEXT");
            jdbc.execute("ALTER TABLE alarm_rules ADD COLUMN IF NOT EXISTS match_source_type TEXT");

            // 企业微信渠道已下线：历史规则里的 wecom 统一换短信并去重清空。
            // MySQL 没有 unnest/array_to_string，这里在 Java 侧做同样的规整，双方言共用。
            List<Map<String, Object>> wecomRules = jdbc.queryForList(
                    "SELECT id, notify FROM alarm_rules WHERE notify LIKE ?", "%wecom%");
            for (Map<String, Object> rule : wecomRules) {
                String raw = rule.get("notify") == null ? "" : String.valueOf(rule.get("notify"));
                Set<String> channels = new LinkedHashSet<>();
                for (String part : raw.split(",")) {
                    String ch = part.trim().replace("wecom", "sms");
                    if (!ch.isEmpty()) {
                        channels.add(ch);
                    }
                }
                List<String> sorted = new ArrayList<>(channels);
                sorted.sort(String::compareTo);
                jdbc.update("UPDATE alarm_rules SET notify = ? WHERE id = ?",
                        String.join(",", sorted), rule.get("id"));
            }

            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS alarm_event_states (
                        tenant TEXT NOT NULL DEFAULT 'default',
                        event_id TEXT NOT NULL,
                        status TEXT NOT NULL DEFAULT '告警中',
                        handler TEXT,
                        reason TEXT,
                        updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        PRIMARY KEY (tenant, event_id)
                    )
                    """);

            // 通知去重：记录每个事件最近一次推送时间，冷却期内不重复发
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS alarm_notify_state (
                        tenant TEXT NOT NULL,
                        event_id TEXT NOT NULL,
                        last_notified_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        PRIMARY KEY (tenant, event_id)
                    )
                    """);

            Integer existing = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM alarm_rule_templates", Integer.class);
            if (existing == null || existing == 0) {
                seedRules();
            }
            // 四类日志模板独立幂等播种：老环境模板表非空也要补齐，否则系统/中间件/数据库
            // 日志纳管后没有可拉取的骨架
            seedMulticlassRules();
            migratePlatformRulesToTemplates();
            cleanupLegacyDefaultRules();
        } catch (RuntimeException ex) {
            log.warn("数据库初始化跳过（表可能已存在或数据库暂不可用）：{}: {}",
                    ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /** 首次播种只写模板库，不往租户规则表塞数据。 */
    private void seedRules() {
        List<Map<String, Object>> seeds = List.of(
                seed("订单服务错误突增", "业务日志", "订单服务 ERROR 单条即告警",
                        "order-service", "ERROR", null, null, 5, 1, "严重", "sms", true, "黄金金", 10),
                seed("支付网关 5xx 异常", "业务日志", "支付网关 5xx 异常",
                        "payment-gateway", "ERROR", 500, null, 5, 1, "严重", "sms", true, "黄金金", 20),
                seed("网关 5xx 比例超阈值", "业务日志", "网关 5xx 比例超阈值",
                        "api-gateway", "ERROR", 500, null, 10, 3, "警告", "sms", true, "系统", 30),
                seed("库存服务慢查询告警", "业务日志", "库存服务慢查询",
                        "inventory-svc", "WARN", null, "slow query", 10, 1, "警告", "email", true, "黄金金", 40),
                seed("用户服务告警", "业务日志", "用户服务 WARN 告警",
                        "user-service", "WARN", null, null, 15, 1, "提示", "sms", true, "系统", 50),
                seed("全量 ERROR 汇聚告警", "业务日志", "全量 ERROR 汇聚告警",
                        null, "ERROR", null, null, 10, 5, "严重", "sms", false, "系统", 60));
        for (Map<String, Object> s : seeds) {
            insertTemplate(s);
        }
    }

    private static Map<String, Object> seed(String name, String category, String description,
                                            String matchSource, String matchLevel, Integer statusGte,
                                            String keyword, int window, int threshold, String level,
                                            String notify, boolean enabled, String owner, int sortOrder) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("category", category);
        m.put("description", description);
        m.put("match_source", matchSource);
        m.put("match_log_class", null);
        m.put("match_source_type", null);
        m.put("match_level", matchLevel);
        m.put("match_status_gte", statusGte);
        m.put("keyword", keyword);
        m.put("window_minutes", window);
        m.put("threshold", threshold);
        m.put("level", level);
        m.put("notify", notify);
        m.put("enabled", enabled);
        m.put("owner", owner);
        m.put("sort_order", sortOrder);
        return m;
    }

    private void insertTemplate(Map<String, Object> s) {
        jdbc.update("""
                INSERT INTO alarm_rule_templates
                    (name, category, description, match_source, match_log_class, match_source_type,
                     match_level, match_status_gte, keyword, window_minutes, threshold, level,
                     notify, enabled, owner, sort_order)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (name) DO NOTHING
                """, s.get("name"), s.get("category"), s.get("description"), s.get("match_source"),
                s.get("match_log_class"), s.get("match_source_type"), s.get("match_level"),
                s.get("match_status_gte"), s.get("keyword"), s.get("window_minutes"), s.get("threshold"),
                s.get("level"), s.get("notify"), s.get("enabled"), s.get("owner"), s.get("sort_order"));
    }

    /**
     * 四类日志（系统/中间件/数据库/业务）开箱模板。
     *
     * <p>按 log_class + source_type 圈定而非 match_source：系统日志的 source 是 facility、
     * 中间件/数据库每实例不同，用 match_source 等于逐台配规则，不可维护。
     */
    private void seedMulticlassRules() {
        List<Map<String, Object>> seeds = List.of(
                multiclass("系统日志致命事件（kern/daemon CRIT+）", "system", null, "FATAL", null,
                        5, 1, "严重", true, "内核/服务致命错误，单条即告警"),
                // 认证失败按关键字圈定而非 source_type=auth：上 K8s 后系统日志统一 syslog，
                // 按类型圈会导致规则永不命中（表现为"告警事件没数据"）
                multiclass("系统认证失败激增（authpriv）", "system", null, "WARN", "Failed password",
                        10, 10, "警告", true, "疑似暴力破解或凭据失效，10 分钟内 >10 次"),
                multiclass("MySQL 慢查询堆积", "database", "mysql-slow", null, null,
                        10, 5, "警告", false, "接入真实 MySQL 后启用；10 分钟内慢查询 >5 条"),
                multiclass("MySQL 错误日志", "database", "mysql-error", "ERROR", null,
                        5, 1, "严重", false, "接入真实 MySQL 后启用；实例级 ERROR（连接失败/表损坏/复制中断）"),
                multiclass("PostgreSQL 慢查询堆积", "database", "postgres", null, "duration:",
                        10, 5, "警告", true, "10 分钟内慢查询 >5 条，需结合 attrs.dbuser 定位"),
                multiclass("PostgreSQL 错误日志", "database", "postgres", "ERROR", null,
                        5, 1, "严重", true, "PG 服务端 ERROR 及以上"),
                multiclass("网关 5xx 突增（nginx access）", "middleware", "nginx-access", null, null,
                        5, 5, "严重", true, "上游不可用或后端超时", 500),
                multiclass("网关错误日志（nginx error）", "middleware", "nginx-error", "ERROR", null,
                        10, 3, "警告", true, "含 upstream timeout / connect() failed"),
                multiclass("Redis 持久化或内存告警", "middleware", "redis", "WARN", null,
                        10, 1, "警告", true, "BGSAVE 失败 / 达到 maxmemory"));

        Map<String, String> categories = Map.of(
                "system", "系统日志", "middleware", "中间件日志",
                "database", "数据库日志", "business", "业务日志");

        int idx = 0;
        for (Map<String, Object> s : seeds) {
            try {
                List<Map<String, Object>> hit = jdbc.queryForList(
                        "SELECT id FROM alarm_rule_templates WHERE name = ?", s.get("name"));
                if (!hit.isEmpty()) {
                    idx++;
                    continue;
                }
                s.put("category", categories.getOrDefault(s.get("match_log_class"), "通用"));
                s.put("description", s.get("note"));
                s.put("sort_order", 100 + idx);
                insertTemplate(s);
            } catch (RuntimeException ex) {
                log.warn("分类告警模板初始化失败（{}）：{}", s.get("name"), ex.getMessage());
            }
            idx++;
        }

        // 定点迁移：早期"认证失败激增"把条件固定成 source_type=auth（旧采集端分类），
        // 上 K8s 后该分类不存在，规则永不命中。只在仍是旧值时改，运营侧手工改过的不动。
        try {
            jdbc.update("""
                    UPDATE alarm_rule_templates
                       SET match_source_type = NULL, keyword = 'Failed password'
                     WHERE name = '系统认证失败激增（authpriv）'
                       AND match_source_type = 'auth'
                    """);
        } catch (RuntimeException ex) {
            log.warn("鉴权类告警模板迁移失败：{}", ex.getMessage());
        }
    }

    private static Map<String, Object> multiclass(String name, String logClass, String sourceType,
                                                  String level, String keyword, int window,
                                                  int threshold, String alarmLevel, boolean enabled,
                                                  String note) {
        return multiclass(name, logClass, sourceType, level, keyword, window, threshold,
                alarmLevel, enabled, note, null);
    }

    private static Map<String, Object> multiclass(String name, String logClass, String sourceType,
                                                  String level, String keyword, int window,
                                                  int threshold, String alarmLevel, boolean enabled,
                                                  String note, Integer statusGte) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("category", "通用");
        m.put("description", note);
        m.put("match_source", null);
        m.put("match_log_class", logClass);
        m.put("match_source_type", sourceType);
        m.put("match_level", level);
        m.put("match_status_gte", statusGte);
        m.put("keyword", keyword);
        m.put("window_minutes", window);
        m.put("threshold", threshold);
        m.put("level", alarmLevel);
        m.put("notify", "sms");
        m.put("enabled", enabled);
        m.put("owner", "系统");
        m.put("note", note);
        m.put("sort_order", 0);
        return m;
    }

    /**
     * 把旧模型里 tenant='all' 的共享规则迁成模板。
     *
     * <p>顺序：先幂等写模板 → 给现有租户各复制一份同名规则（保证升级后告警不丢）
     * → 全部成功才删 tenant='all'。新建租户不触发这段，因此默认零规则。
     */
    private void migratePlatformRulesToTemplates() {
        List<Map<String, Object>> platform;
        try {
            platform = jdbc.queryForList("SELECT * FROM alarm_rules WHERE tenant = 'all' ORDER BY id");
        } catch (RuntimeException ex) {
            log.error("平台告警规则迁移中止，旧规则保留待下次重试：{}", ex.getMessage());
            return;
        }
        if (platform.isEmpty()) {
            return;
        }
        Map<String, String> categoryMap = Map.of(
                "system", "系统日志", "middleware", "中间件日志",
                "database", "数据库日志", "business", "业务日志");

        for (Map<String, Object> r : platform) {
            try {
                Map<String, Object> tpl = new LinkedHashMap<>();
                tpl.put("name", r.get("name"));
                tpl.put("category", categoryMap.getOrDefault(String.valueOf(r.get("match_log_class")), "通用"));
                tpl.put("description", "由历史平台级规则迁移");
                tpl.put("match_source", r.get("match_source"));
                tpl.put("match_log_class", r.get("match_log_class"));
                tpl.put("match_source_type", r.get("match_source_type"));
                tpl.put("match_level", r.get("match_level"));
                tpl.put("match_status_gte", r.get("match_status_gte"));
                tpl.put("keyword", r.get("keyword"));
                tpl.put("window_minutes", r.get("window_minutes"));
                tpl.put("threshold", r.get("threshold"));
                tpl.put("level", r.get("level"));
                tpl.put("notify", r.get("notify"));
                tpl.put("enabled", r.get("enabled"));
                tpl.put("owner", r.get("owner"));
                tpl.put("sort_order", 1000);
                insertTemplate(tpl);
            } catch (RuntimeException ex) {
                log.warn("平台告警规则迁移失败（id={}）：{}", r.get("id"), ex.getMessage());
            }
        }

        List<String> tenants;
        try {
            tenants = jdbc.queryForList("SELECT code FROM tenants WHERE enabled ORDER BY id", String.class);
        } catch (RuntimeException ex) {
            log.warn("租户清单不可用，跳过平台规则复制：{}", ex.getMessage());
            return;
        }
        if (tenants.isEmpty()) {
            log.info("没有启用的租户，跳过平台告警规则复制");
            return;
        }

        boolean failed = false;
        for (Map<String, Object> r : platform) {
            for (String tenant : tenants) {
                try {
                    List<Long> inserted = jdbc.queryForList("""
                            INSERT INTO alarm_rules
                                (tenant, name, match_source, match_log_class, match_source_type,
                                 match_level, match_status_gte, keyword, window_minutes, threshold,
                                 level, notify, enabled, owner)
                            SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
                             WHERE NOT EXISTS (
                                   SELECT 1 FROM alarm_rules WHERE tenant = ? AND name = ?
                             )
                            RETURNING id
                            """, Long.class, tenant, r.get("name"), r.get("match_source"),
                            r.get("match_log_class"), r.get("match_source_type"), r.get("match_level"),
                            r.get("match_status_gte"), r.get("keyword"), r.get("window_minutes"),
                            r.get("threshold"), r.get("level"), r.get("notify"), r.get("enabled"),
                            r.get("owner"), tenant, r.get("name"));
                    long newRuleId;
                    if (!inserted.isEmpty()) {
                        newRuleId = inserted.get(0);
                    } else {
                        List<Long> existing = jdbc.queryForList(
                                "SELECT id FROM alarm_rules WHERE tenant = ? AND name = ?", Long.class,
                                tenant, r.get("name"));
                        if (existing.isEmpty()) {
                            throw new IllegalStateException("rule copy missing after insert");
                        }
                        newRuleId = existing.get(0);
                    }
                    // 事件状态按 rule:<id> 存，规则 id 变了必须一起搬，否则关闭状态会"丢失"
                    rekeyEventStates(tenant, AlarmBootstrap.longOf(r.get("id")), newRuleId);
                } catch (RuntimeException ex) {
                    failed = true;
                    log.warn("平台告警规则复制失败（租户 {}，规则 id {}）：{}", tenant, r.get("id"), ex.getMessage());
                }
            }
        }
        if (failed) {
            // 复制不完整时保留旧记录，下次启动继续迁移，避免静默丢告警
            log.error("平台告警规则复制不完整，已保留旧规则待下次启动重试");
            return;
        }
        jdbc.update("DELETE FROM alarm_rules WHERE tenant = 'all'");
        log.info("平台告警规则迁移完成，共 {} 条", platform.size());
    }

    private void rekeyEventStates(String tenant, long oldRuleId, long newRuleId) {
        if (oldRuleId == newRuleId) {
            return;
        }
        String oldEvent = "rule:" + oldRuleId;
        String newEvent = "rule:" + newRuleId;
        // 读源 → 写目标 → 删源必须同一事务：目标没写成功就不能删源，否则告警关闭状态直接丢
        jdbc.inTransaction(() -> {
            List<Map<String, Object>> moved = jdbc.queryForList("""
                    SELECT status, handler, reason, updated_at
                      FROM alarm_event_states
                     WHERE tenant = ? AND event_id = ?
                    """, tenant, oldEvent);
            if (!moved.isEmpty()) {
                Map<String, Object> row = moved.get(0);
                int written = jdbc.update("""
                        INSERT INTO alarm_event_states (tenant, event_id, status, handler, reason, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant, event_id) DO UPDATE
                            SET status = EXCLUDED.status, handler = EXCLUDED.handler,
                                reason = EXCLUDED.reason, updated_at = EXCLUDED.updated_at
                        """, tenant, newEvent, row.get("status"), row.get("handler"),
                        row.get("reason"), row.get("updated_at"));
                if (written != 1) {
                    throw new IllegalStateException("事件状态迁移目标写入未确认，回滚保留原记录：rule "
                            + oldRuleId + " -> " + newRuleId + "，影响行数 " + written);
                }
            }
            jdbc.update("DELETE FROM alarm_event_states WHERE tenant = ? AND event_id = ?", tenant, oldEvent);
            return null;
        });
    }

    /** 清理早期演示种子：tenant='default' 不属于任何真实租户，且已进模板库。 */
    private void cleanupLegacyDefaultRules() {
        try {
            List<Integer> hasDefault = jdbc.queryForList(
                    "SELECT 1 FROM tenants WHERE code = 'default'", Integer.class);
            if (!hasDefault.isEmpty()) {
                return;
            }
            List<Long> rows = jdbc.queryForList(
                    "DELETE FROM alarm_rules WHERE tenant = 'default' RETURNING id", Long.class);
            if (!rows.isEmpty()) {
                log.info("清理历史默认告警规则 {} 条", rows.size());
            }
        } catch (RuntimeException ex) {
            log.warn("历史默认规则清理跳过：{}", ex.getMessage());
        }
    }

    private static long longOf(Object v) {
        return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
    }

    static List<String> lines(String... values) {
        return new ArrayList<>(List.of(values));
    }
}
