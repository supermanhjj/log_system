package com.nari.ruilog.search.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 检索运行期参数：统一从 {@code system_params} 热读取，5 秒短缓存。
 *
 * <p>运行期可调项不再放 YAML / Nacos；修改「系统设置 · 检索设置」后，
 * 搜索服务在下一次请求读取到新值。数据库不可用时沿用上次配置或内置默认值。
 */
@Component
public class SearchRuntimePolicy {

    private static final Logger log = LoggerFactory.getLogger(SearchRuntimePolicy.class);
    private static final long CACHE_MS = 5_000L;

    public static final String KEY_MAX_CONCURRENT = "search_max_concurrent";
    public static final String KEY_SLOW_MS = "search_slow_ms";
    public static final String KEY_MAX_PAGE_SIZE = "search_max_page_size";
    public static final String KEY_MAX_WINDOW = "search_max_window";
    public static final String KEY_TRACK_TOTAL_HITS = "search_track_total_hits";
    public static final String KEY_META_CACHE_SECONDS = "search_meta_cache_seconds";
    public static final String KEY_CURSOR_KEEPALIVE_MINUTES = "search_cursor_keepalive_minutes";
    public static final String KEY_CURSOR_SEEK_BATCH_SIZE = "search_cursor_seek_batch_size";
    public static final String KEY_CURSOR_SEEK_MAX_BATCHES = "search_cursor_seek_max_batches";
    public static final String KEY_CURSOR_SEEK_TIMEOUT_MS = "search_cursor_seek_timeout_ms";

    public static final List<String> KEYS = List.of(
            KEY_MAX_CONCURRENT, KEY_SLOW_MS, KEY_MAX_PAGE_SIZE, KEY_MAX_WINDOW,
            KEY_TRACK_TOTAL_HITS, KEY_META_CACHE_SECONDS, KEY_CURSOR_KEEPALIVE_MINUTES,
            KEY_CURSOR_SEEK_BATCH_SIZE, KEY_CURSOR_SEEK_MAX_BATCHES, KEY_CURSOR_SEEK_TIMEOUT_MS);

    public record Settings(int maxConcurrent, int slowMs, int maxPageSize, int maxWindow,
                           boolean trackTotalHits, int metaCacheSeconds, int cursorKeepaliveMinutes,
                           int seekBatchSize, int seekMaxBatches, int seekTimeoutMs) {
        public String cursorKeepalive() {
            return cursorKeepaliveMinutes + "m";
        }

        public long metaTtlMs() {
            return metaCacheSeconds * 1000L;
        }
    }

    public static final Settings DEFAULTS = new Settings(
            16, 3000, 200, 10_000, true, 30, 5, 5000, 40, 5000);

    private final JdbcTemplate jdbc;
    private final Settings fixed;
    private volatile Settings cached = DEFAULTS;
    private volatile long loadedAt;

    @Autowired
    public SearchRuntimePolicy(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    /** 单测使用固定配置，避免依赖数据库。 */
    public static SearchRuntimePolicy fixed(Settings settings) {
        return new SearchRuntimePolicy(null, settings == null ? DEFAULTS : settings);
    }

    private SearchRuntimePolicy(JdbcTemplate jdbc, Settings fixed) {
        this.jdbc = jdbc;
        this.fixed = fixed;
    }

    public Settings current() {
        if (fixed != null) {
            return fixed;
        }
        long now = System.currentTimeMillis();
        if (loadedAt > 0 && now - loadedAt < CACHE_MS) {
            return cached;
        }
        try {
            String placeholders = String.join(",",
                    java.util.Collections.nCopies(KEYS.size(), "?"));
            Map<String, String> values = new LinkedHashMap<>();
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT pkey, pvalue FROM system_params WHERE pkey IN (" + placeholders + ")",
                    (Object[]) KEYS.toArray(new String[0]))) {
                Object key = row.get("pkey");
                Object val = row.get("pvalue");
                if (key != null && val != null) {
                    values.put(String.valueOf(key), String.valueOf(val));
                }
            }
            cached = parse(values);
        } catch (RuntimeException ex) {
            log.debug("读取检索运行期配置失败，沿用上次配置：{}: {}",
                    ex.getClass().getSimpleName(), ex.getMessage());
        }
        loadedAt = now;
        return cached;
    }

    static Settings parse(Map<String, String> values) {
        Map<String, String> v = values == null ? Map.of() : values;
        int maxPageSize = intValue(v.get(KEY_MAX_PAGE_SIZE), 200, 20, 1000);
        int maxWindow = intValue(v.get(KEY_MAX_WINDOW), 10_000, 100, 100_000);
        if (maxWindow < maxPageSize) {
            maxWindow = maxPageSize;
        }
        return new Settings(
                intValue(v.get(KEY_MAX_CONCURRENT), 16, 0, 512),
                intValue(v.get(KEY_SLOW_MS), 3000, 0, 600_000),
                maxPageSize,
                maxWindow,
                boolValue(v.get(KEY_TRACK_TOTAL_HITS), true),
                intValue(v.get(KEY_META_CACHE_SECONDS), 30, 0, 3600),
                intValue(v.get(KEY_CURSOR_KEEPALIVE_MINUTES), 5, 1, 60),
                intValue(v.get(KEY_CURSOR_SEEK_BATCH_SIZE), 5000, 100, 20_000),
                intValue(v.get(KEY_CURSOR_SEEK_MAX_BATCHES), 40, 1, 200),
                intValue(v.get(KEY_CURSOR_SEEK_TIMEOUT_MS), 5000, 500, 60_000));
    }

    private static int intValue(String raw, int fallback, int min, int max) {
        int n;
        try {
            n = raw == null ? fallback : Integer.parseInt(raw.trim());
        } catch (RuntimeException ex) {
            return Math.max(min, Math.min(max, fallback));
        }
        return Math.max(min, Math.min(max, n));
    }

    private static boolean boolValue(String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String s = raw.trim().toLowerCase();
        if ("0".equals(s) || "false".equals(s) || "no".equals(s) || "off".equals(s)) {
            return false;
        }
        return true;
    }
}