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
 * 系统设置 · 检索设置：读写 system_params 中的检索运行期参数。
 *
 * <p>搜索服务按 5 秒短缓存热读取，保存后无需改 YAML 或重启。
 */
@RestController
public class SearchConfigController {

    private static final String PREFIX = "search_";
    private static final String KEY_MAX_CONCURRENT = "search_max_concurrent";
    private static final String KEY_SLOW_MS = "search_slow_ms";
    private static final String KEY_MAX_PAGE_SIZE = "search_max_page_size";
    private static final String KEY_MAX_WINDOW = "search_max_window";
    private static final String KEY_TRACK_TOTAL_HITS = "search_track_total_hits";
    private static final String KEY_META_CACHE_SECONDS = "search_meta_cache_seconds";
    private static final String KEY_CURSOR_KEEPALIVE_MINUTES = "search_cursor_keepalive_minutes";
    private static final String KEY_CURSOR_SEEK_BATCH_SIZE = "search_cursor_seek_batch_size";
    private static final String KEY_CURSOR_SEEK_MAX_BATCHES = "search_cursor_seek_max_batches";
    private static final String KEY_CURSOR_SEEK_TIMEOUT_MS = "search_cursor_seek_timeout_ms";

    private record Field(String key, String label, String type, String defaultValue,
                         Integer min, Integer max, String unit, String note) {
    }

    private static final List<Field> FIELDS = List.of(
            new Field(KEY_MAX_CONCURRENT, "检索并发上限", "int", "16", 0, 512, "个",
                    "同时执行的检索请求上限，超出返回 429；0 表示不限制"),
            new Field(KEY_SLOW_MS, "慢查询阈值", "int", "3000", 0, 600000, "ms",
                    "单次检索超过该耗时记录告警日志；0 表示关闭慢查询留证"),
            new Field(KEY_MAX_PAGE_SIZE, "单页条数上限", "int", "200", 20, 1000, "条",
                    "前端单页请求的最大条数，超出按上限截断"),
            new Field(KEY_MAX_WINDOW, "翻页窗口上限", "int", "10000", 100, 100000, "条",
                    "在线翻页最多可浏览的命中条数，超出提示收窄条件或使用导出"),
            new Field(KEY_TRACK_TOTAL_HITS, "精确总数", "bool", "true", null, null, "",
                    "关闭后总数按翻页窗口封顶估算，降低大索引统计开销"),
            new Field(KEY_META_CACHE_SECONDS, "元数据缓存", "int", "30", 0, 3600, "秒",
                    "租户目录、数据源显示名缓存的刷新间隔；0 表示不缓存"),
            new Field(KEY_CURSOR_KEEPALIVE_MINUTES, "游标保活时长", "int", "5", 1, 60, "分钟",
                    "PIT 游标空闲保留时长，每次翻页自动续期"),
            new Field(KEY_CURSOR_SEEK_BATCH_SIZE, "跳页每批条数", "int", "5000", 100, 20000, "条",
                    "跨页跳转时每批 search_after 扫描的条数"),
            new Field(KEY_CURSOR_SEEK_MAX_BATCHES, "跳页最大批次数", "int", "40", 1, 200, "批",
                    "单次跳页最多扫描的批次数，限制远距离跳页对集群的压力"),
            new Field(KEY_CURSOR_SEEK_TIMEOUT_MS, "跳页超时上限", "int", "5000", 500, 60000, "ms",
                    "单次跳页扫描的总耗时上限，超时提示收窄条件或使用导出")
    );

    private final JdbcTemplate jdbc;
    private final SystemSecurity security;
    private final AuditService audit;

    public SearchConfigController(JdbcTemplate jdbc, SystemSecurity security, AuditService audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    public record SearchConfigIn(Map<String, Object> items) {
    }

    @GetMapping("/search-config")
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
        body.put("note", "保存后约 5 秒内生效；并发上限与慢查询阈值配 0 表示关闭对应保护。");
        return body;
    }

    @PutMapping("/search-config")
    public Map<String, Object> save(
            @RequestBody SearchConfigIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {
        CurrentUser user = security.require(authorization, "param", "update");
        if (req.items() == null || req.items().isEmpty()) {
            throw BizException.badRequest("没有需要保存的检索配置");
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
            } else if ("bool".equals(f.type)) {
                String normalized = val.toLowerCase();
                if (!"true".equals(normalized) && !"false".equals(normalized)) {
                    throw BizException.badRequest("「" + f.label + "」必须是 true/false");
                }
                values.put(f.key, normalized);
            }
        }

        int maxPageSize = parseInt(values.get(KEY_MAX_PAGE_SIZE), 200);
        int maxWindow = parseInt(values.get(KEY_MAX_WINDOW), 10000);
        if (maxWindow < maxPageSize) {
            throw BizException.badRequest("「翻页窗口上限」不能小于「单页条数上限」");
        }

        List<String> saved = new ArrayList<>();
        for (String key : req.items().keySet()) {
            jdbc.update("INSERT INTO system_params (pkey, pvalue, updated_at) VALUES (?, ?, now()) "
                            + "ON CONFLICT (pkey) DO UPDATE SET pvalue=EXCLUDED.pvalue, updated_at=now()",
                    key, values.get(key));
            saved.add(key);
        }
        audit.write(user, "修改检索配置", String.join(",", saved), "{}",
                UserController.clientIp(request));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("saved", saved);
        body.put("message", "检索配置已保存");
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