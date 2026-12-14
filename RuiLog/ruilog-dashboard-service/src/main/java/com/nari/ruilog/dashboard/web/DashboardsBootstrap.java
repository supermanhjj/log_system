package com.nari.ruilog.dashboard.web;

import com.nari.ruilog.common.db.JsonCodec;
import com.nari.ruilog.common.config.Config;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * dashboards 表初始化 + 种子看板（Python init_dashboard_table 移植）。
 *
 * <p>初始化失败只记日志，不阻塞服务启动：库短暂不可用时首页仍应能靠 ES 出数。
 */
@Component
public class DashboardsBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DashboardsBootstrap.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JdbcTemplate jdbc;

    public DashboardsBootstrap(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(org.springframework.boot.ApplicationArguments args) {
        try {
            jdbc.execute(JsonCodec.ddl("""
                    CREATE TABLE IF NOT EXISTS dashboards (
                        id SERIAL PRIMARY KEY,
                        tenant TEXT NOT NULL DEFAULT 'default',
                        name TEXT NOT NULL,
                        owner TEXT NOT NULL DEFAULT '系统',
                        description TEXT NOT NULL DEFAULT '',
                        status TEXT NOT NULL DEFAULT 'running',
                        default_range TEXT NOT NULL DEFAULT '近 24 小时',
                        widgets {{jsonArr}},
                        created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                    )
                    """));
            // 迁移：租户隔离列。存量看板归 default，避免升级后越权可见。
            jdbc.execute("ALTER TABLE dashboards ADD COLUMN IF NOT EXISTS tenant TEXT NOT NULL DEFAULT 'default'");
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_dashboards_tenant ON dashboards (tenant)");
            // 早期版本有 folder 列，现按需求移除；IF EXISTS 保证幂等
            jdbc.execute("ALTER TABLE dashboards DROP COLUMN IF EXISTS folder");

            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM dashboards", Integer.class);
            if (count == null || count == 0) {
                String defaultTenant = env("DEFAULT_TENANT", "i6000");
                for (Map<String, Object> d : seedDashboards()) {
                    jdbc.update("""
                            INSERT INTO dashboards (tenant, name, owner, description, status, default_range, widgets)
                            VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                            """, defaultTenant, d.get("name"), d.get("owner"), d.get("description"),
                            d.get("status"), d.get("defaultRange"), json(d.get("widgets")));
                }
            }
        } catch (RuntimeException ex) {
            log.error("概览看板表初始化失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    private static String env(String name, String fallback) {
        return Config.get(name, fallback);
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("JSON 序列化失败", ex);
        }
    }

    private static Map<String, Object> widget(String id, String type, String title, String dim,
                                              int span, Map<String, Object> filter, int limit) {
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("id", id);
        w.put("type", type);
        w.put("title", title);
        w.put("dimension", dim);
        w.put("span", span);
        w.put("filter", filter);
        w.put("limit", limit);
        return w;
    }

    /** 两条种子：对齐原型「核心业务日志看板」与「网关访问质量」。 */
    private static List<Map<String, Object>> seedDashboards() {
        List<Object> core = List.of(
                widget("w1", "kpi", "日志总量", "none", 1, Map.of(), 10),
                widget("w2", "kpi", "错误日志", "none", 1, Map.of("level", List.of("ERROR", "FATAL")), 10),
                distinctWidget("w3", "影响主机", "distinct_host"),
                distinctWidget("w4", "来源服务", "distinct_source"),
                widget("w5", "line", "日志量趋势", "time", 2, Map.of(), 10),
                widget("w6", "donut", "日志级别分布", "level", 1, Map.of(), 10),
                widget("w7", "hbar", "Top10 来源服务", "source", 1, Map.of(), 10),
                widget("w8", "bar", "Top10 异常主机", "host", 2, Map.of("level", List.of("ERROR", "FATAL")), 10),
                widget("w9", "hbar", "状态码分布", "status", 1, Map.of(), 10),
                widget("w10", "line", "错误级别趋势", "time", 2, Map.of("level", List.of("ERROR", "FATAL")), 10),
                widget("w11", "table", "异常日志明细", "records", 4,
                        Map.of("level", List.of("ERROR", "FATAL", "WARN")), 6),
                widget("w12", "donut", "日志类型分布", "logClass", 1, Map.of(), 10));

        List<Object> gateway = List.of(
                widget("g1", "kpi", "请求日志量", "none", 1, Map.of(), 10),
                widget("g2", "donut", "状态码占比", "status", 1, Map.of(), 10),
                widget("g3", "bar", "来源服务请求量", "source", 2, Map.of(), 10),
                widget("g4", "line", "请求量趋势", "time", 2, Map.of(), 10));

        Map<String, Object> first = new LinkedHashMap<>();
        first.put("name", "核心业务日志看板");
        first.put("owner", "黄金金");
        first.put("description", "订单/支付链路的日志总量、级别分布、异常主机与趋势");
        first.put("status", "running");
        first.put("defaultRange", "近 24 小时");
        first.put("widgets", core);

        Map<String, Object> second = new LinkedHashMap<>();
        second.put("name", "网关访问质量");
        second.put("owner", "黄金金");
        second.put("description", "网关状态码与来源服务分布");
        second.put("status", "running");
        second.put("defaultRange", "近 7 天");
        second.put("widgets", gateway);

        return List.of(first, second);
    }

    private static Map<String, Object> distinctWidget(String id, String title, String metric) {
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("id", id);
        w.put("type", "kpi");
        w.put("title", title);
        w.put("dimension", "none");
        w.put("span", 1);
        w.put("filter", Map.of());
        w.put("metric", metric);
        w.put("limit", 10);
        return w;
    }
}
