package com.nari.ruilog.common.db;

import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 已建表的 JSON 列类型核对。
 *
 * <p>只核对、不修改：现场表里可能已有数据，改列类型是运维动作，不能由启动逻辑偷偷做。
 * 类型不一致只记 WARN，让现场按部署手册处理；读取侧统一走字符串归一化，不会因此崩。
 */
public final class JsonColumns {

    private static final Logger log = LoggerFactory.getLogger(JsonColumns.class);

    private JsonColumns() {
    }

    /** 核对一张表的若干 JSON 列；表或列不存在（还没建出来）时静默跳过。 */
    public static void verify(JdbcTemplate jdbc, String table, String... columns) {
        String expected = JsonCodec.type();
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT column_name, udt_name FROM information_schema.columns"
                            + " WHERE table_schema = current_schema() AND table_name = ?", table);
            if (rows.isEmpty()) {
                return;
            }
            for (Map<String, Object> row : rows) {
                String name = String.valueOf(row.get("column_name"));
                if (!List.of(columns).contains(name)) {
                    continue;
                }
                String actual = String.valueOf(row.get("udt_name")).toUpperCase(java.util.Locale.ROOT);
                if (!actual.equals(expected)) {
                    log.warn("JSON 列类型与当前模式不一致：{}.{} 实际 {}，期望 {}。"
                                    + "平台不会自动改列类型，请按部署手册确认（GAUSSDB_JSON_MODE）。",
                            table, name, actual, expected);
                }
            }
        } catch (RuntimeException ex) {
            log.debug("JSON 列类型核对跳过（{}）：{}", table, ex.getMessage());
        }
    }
}
