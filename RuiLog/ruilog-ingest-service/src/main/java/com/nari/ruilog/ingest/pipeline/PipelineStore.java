package com.nari.ruilog.ingest.pipeline;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.nari.ruilog.common.db.JsonCodec;
import com.nari.ruilog.common.db.JsonColumns;
import com.nari.ruilog.ingest.db.IngestDb;
import com.nari.ruilog.ingest.util.Json;

/**
 * 解析规则与采集器凭证的持久化（Python pipeline_store.py 移植）。
 *
 * <p>解析规则不再写死在采集端 parsers.conf：改规则只需要改这里，
 * 现场任何一台机器都不用动。CRUD 频率很低，执行侧走 30 秒缓存。
 */
@Component
public class PipelineStore {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(PipelineStore.class);

    private final IngestDb db;

    public PipelineStore(IngestDb db) {
        this.db = db;
    }

    public void initTables() {
        db.exec("""
                CREATE TABLE IF NOT EXISTS log_parsers (
                    id          SERIAL PRIMARY KEY,
                    code        TEXT NOT NULL UNIQUE,
                    name        TEXT NOT NULL,
                    ptype       TEXT NOT NULL,
                    definition  {{jsonObj}},
                    description TEXT NOT NULL DEFAULT '',
                    enabled     BOOLEAN NOT NULL DEFAULT true,
                    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
                    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
                )
                """.replace("{{jsonObj}}", JsonCodec.objectColumn()));
        db.exec("""
                CREATE TABLE IF NOT EXISTS log_pipelines (
                    id          SERIAL PRIMARY KEY,
                    code        TEXT NOT NULL UNIQUE,
                    name        TEXT NOT NULL,
                    priority    INTEGER NOT NULL DEFAULT 100,
                    match       {{jsonObj}},
                    parser_id   INTEGER REFERENCES log_parsers(id) ON DELETE SET NULL,
                    mapping     {{jsonObj}},
                    tenant_code TEXT NOT NULL DEFAULT '',
                    enabled     BOOLEAN NOT NULL DEFAULT true,
                    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
                    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
                )
                """.replace("{{jsonObj}}", JsonCodec.objectColumn()));
        db.exec("""
                CREATE TABLE IF NOT EXISTS log_collectors (
                    id           SERIAL PRIMARY KEY,
                    code         TEXT NOT NULL UNIQUE,
                    name         TEXT NOT NULL DEFAULT '',
                    tenant_allow {{jsonArr}},
                    key_hash     TEXT NOT NULL DEFAULT '',
                    last_seen    TIMESTAMPTZ,
                    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
                )
                """.replace("{{jsonArr}}", JsonCodec.arrayColumn()));
        // 已有表不自动改类型，只核对并提示
        JsonColumns.verify(db.jdbc(), "log_parsers", "definition");
        JsonColumns.verify(db.jdbc(), "log_pipelines", "match", "mapping");
        JsonColumns.verify(db.jdbc(), "log_collectors", "tenant_allow");
    }

    // ---- 解析器 ----
    public List<Map<String, Object>> listParsers(boolean enabledOnly) {
        String sql = "SELECT * FROM log_parsers " + (enabledOnly ? "WHERE enabled " : "") + "ORDER BY id";
        return normalizeRows(db.query(sql));
    }

    public Map<String, Object> upsertParser(String code, String name, String ptype,
                                            Map<String, Object> definition, String description,
                                            boolean enabled) {
        List<Map<String, Object>> rows = normalizeRows(db.query("""
                INSERT INTO log_parsers (code, name, ptype, definition, description, enabled, updated_at)
                VALUES (?, ?, ?, ?::jsonb, ?, ?, now())
                ON CONFLICT (code) DO UPDATE SET
                    name=EXCLUDED.name, ptype=EXCLUDED.ptype, definition=EXCLUDED.definition,
                    description=EXCLUDED.description, enabled=EXCLUDED.enabled, updated_at=now()
                RETURNING id, code, name, ptype, definition, enabled
                """, code, name, ptype, Json.write(definition), description, enabled));
        return rows.isEmpty() ? new LinkedHashMap<>() : rows.get(0);
    }

    public void deleteParser(String code) {
        db.exec("DELETE FROM log_parsers WHERE code=?", code);
    }

    // ---- 管线规则 ----
    public List<Map<String, Object>> listPipelines(boolean enabledOnly) {
        String sql = """
                SELECT p.*, r.code AS parser_code, r.ptype AS parser_type
                  FROM log_pipelines p LEFT JOIN log_parsers r ON r.id = p.parser_id
                """ + (enabledOnly ? " WHERE p.enabled" : "") + " ORDER BY p.priority, p.id";
        return normalizeRows(db.query(sql));
    }

    public Map<String, Object> upsertPipeline(String code, String name, int priority,
                                              Map<String, Object> match, String parserCode,
                                              Map<String, Object> mapping, String tenantCode,
                                              boolean enabled) {
        // 不用 INSERT…SELECT：GaussDB 2.x 解析器不认这种写法，冲突处理也没法落到两步法
        Long parserId = parserId(parserCode);
        if (parserId == null) {
            throw new IllegalArgumentException("解析器不存在：" + parserCode);
        }
        List<Map<String, Object>> rows = normalizeRows(db.query("""
                INSERT INTO log_pipelines
                    (code, name, priority, match, parser_id, mapping, tenant_code, enabled, updated_at)
                VALUES (?, ?, ?, ?::jsonb, ?, ?::jsonb, ?, ?, now())
                ON CONFLICT (code) DO UPDATE SET
                    name=EXCLUDED.name, priority=EXCLUDED.priority, match=EXCLUDED.match,
                    parser_id=EXCLUDED.parser_id, mapping=EXCLUDED.mapping,
                    tenant_code=EXCLUDED.tenant_code, enabled=EXCLUDED.enabled, updated_at=now()
                RETURNING id, code, name, priority, match, parser_id, mapping, tenant_code, enabled
                """, code, name, priority, Json.write(match), parserId,
                Json.write(mapping), tenantCode, enabled));
        if (rows.isEmpty()) {
            throw new IllegalStateException("流水线写入未生效：" + code);
        }
        return rows.get(0);
    }

    /** 解析器主键；不存在返回 null（调用方自己决定报错还是跳过）。 */
    private Long parserId(String parserCode) {
        List<Long> ids = db.jdbc().queryForList(
                "SELECT id FROM log_parsers WHERE code=?", Long.class, parserCode);
        return ids.isEmpty() ? null : ids.get(0);
    }

    public void deletePipeline(String code) {
        db.exec("DELETE FROM log_pipelines WHERE code=?", code);
    }

    // ---- 采集器凭证 ----
    public List<Map<String, Object>> listCollectors() {
        return normalizeRows(db.query("SELECT * FROM log_collectors ORDER BY id"));
    }

    public Map<String, Object> upsertCollector(String code, String name, List<String> tenantAllow,
                                               String keyHash) {
        List<Map<String, Object>> rows = normalizeRows(db.query("""
                INSERT INTO log_collectors (code, name, tenant_allow, key_hash)
                VALUES (?, ?, ?::jsonb, ?)
                ON CONFLICT (code) DO UPDATE SET
                    name=EXCLUDED.name, tenant_allow=EXCLUDED.tenant_allow,
                    key_hash=CASE WHEN EXCLUDED.key_hash='' THEN log_collectors.key_hash
                                  ELSE EXCLUDED.key_hash END
                RETURNING id, code, name, tenant_allow, key_hash
                """, code, name, Json.write(tenantAllow == null ? List.of() : tenantAllow), keyHash));
        return rows.isEmpty() ? new LinkedHashMap<>() : rows.get(0);
    }

    // ---- 种子规则 ----
    public void seedDefaults() {
        db.exec("""
                INSERT INTO log_parsers (code, name, ptype, definition, description)
                VALUES (?, ?, ?, ?::jsonb, ?)
                ON CONFLICT (code) DO NOTHING
                """, "java-logback", "Java logback 标准格式", "grok",
                Json.write(Map.of("type", "grok", "pattern",
                        "%{TIMESTAMP_ISO8601:ts}\\s+\\[%{JAVATHREAD:thread}\\]\\s+"
                                + "%{LOGLEVEL:level}\\s+%{JAVACLASS:logger}\\s+-\\s+"
                                + "%{GREEDYDATA:message}")),
                "SG-I6000 等 SpringBoot 应用的默认 logback 输出；异常栈需采集端 java 多行分帧");

        seedPipeline("java-logback-business", "业务应用 logback（示例）", 100,
                Map.of("log_class", "business", "source_type", "app"),
                orderedMap("level", "level", "attrs.logger", "logger", "attrs.thread", "thread",
                        "attrs.body_ts", "ts", "message", "message"),
                "", "java-logback");

        db.exec("""
                INSERT INTO log_parsers (code, name, ptype, definition, description)
                VALUES (?, ?, ?, ?::jsonb, ?)
                ON CONFLICT (code) DO NOTHING
                """, "java-logback-http-status", "Java logback + HTTP 状态码", "grok",
                Json.write(Map.of("type", "grok", "pattern",
                        "%{TIMESTAMP_ISO8601:ts}\\s+\\[%{JAVATHREAD:thread}\\]\\s+"
                                + "%{LOGLEVEL:level}\\s+%{JAVACLASS:logger}\\s+-\\s+"
                                + "%{GREEDYDATA:message}\\s+status=%{INT:status}")),
                "SpringBoot logback 行尾带 status=<HTTP 状态码>，用于 I6000 业务日志的状态码统计");

        seedPipeline("java-logback-i6000-status", "I6000 业务日志（含状态码）", 90,
                Map.of("log_class", "business", "source_type", "app",
                        "path_glob", "*i6000-order*"),
                orderedMap("level", "level", "attrs.logger", "logger", "status", "status:int",
                        "attrs.thread", "thread", "attrs.body_ts", "ts", "message", "message"),
                "i6000", "java-logback-http-status");

        db.exec("""
                INSERT INTO log_parsers (code, name, ptype, definition, description)
                VALUES (?, ?, ?, ?::jsonb, ?)
                ON CONFLICT (code) DO NOTHING
                """, "syslog-rfc3164", "RFC3164 系统日志", "grok",
                Json.write(Map.of("type", "grok", "pattern",
                        "%{SYSLOGTIMESTAMP:body_ts}\\s+%{HOSTNAME:host}\\s+"
                                + "%{WORD:facility}\\.%{WORD:severity_name}\\s+"
                                + "(?P<source>[^\\s:]+):?\\s+%{GREEDYDATA:message}")),
                "syslogd/rsyslog 标准输出；level 由 facility.severity 归一（authpriv.warn → WARN）");

        seedPipeline("syslog-system", "系统日志 RFC3164", 100,
                Map.of("log_class", "system", "source_type", "syslog"),
                orderedMap("level", "severity_name", "source", "source", "host", "host",
                        "attrs.facility", "facility", "attrs.severity_name", "severity_name",
                        "attrs.body_ts", "body_ts", "message", "message"),
                "", "syslog-rfc3164");

        // 定点迁移：早期种子把 @timestamp 映射到正文时间（正文时间无时区，会把正确时间改错）
        migrateTimestampMapping("java-logback-business", orderedMap(
                "level", "level", "attrs.logger", "logger", "attrs.thread", "thread",
                "attrs.body_ts", "ts", "message", "message"));
        // 定点迁移：logger 是日志正文里的类名，不能覆盖采集端确定的 source（数据源身份）
        migrateLoggerSourceMapping("java-logback-business");
        migrateLoggerSourceMapping("java-logback-i6000-status");
    }


    /** 种子流水线：解析器先解析成 id，冲突就跳过（默认流水线初始化必须幂等且不报错）。 */
    private void seedPipeline(String code, String name, int priority, Map<String, Object> match,
                              Map<String, Object> mapping, String tenantCode, String parserCode) {
        Long parserId = parserId(parserCode);
        if (parserId == null) {
            throw new IllegalStateException("种子流水线依赖的解析器缺失：" + parserCode);
        }
        db.exec("""
                INSERT INTO log_pipelines
                    (code, name, priority, match, parser_id, mapping, tenant_code)
                VALUES (?, ?, ?, ?::jsonb, ?, ?::jsonb, ?)
                ON CONFLICT (code) DO NOTHING
                """, code, name, priority, Json.write(match), parserId, Json.write(mapping), tenantCode);
    }

    /**
     * 定点迁移：早期种子把 @timestamp 映射到正文时间（正文时间无时区，会把正确时间改错）。
     * 判断放在 Java 侧，JSONB / JSON / TEXT 三种列类型都能跑，不依赖 ->>。
     */
    private void migrateTimestampMapping(String code, Map<String, Object> conversion) {
        Map<String, Object> row = db.one("SELECT mapping FROM log_pipelines WHERE code=?", code);
        if (row.isEmpty() || row.get("mapping") == null) {
            return;
        }
        Object raw = normalizeRow(row).get("mapping");
        Map<String, Object> current = raw instanceof Map<?, ?> m ? castMap(m) : null;
        if (current == null || !"ts".equals(String.valueOf(current.get("@timestamp")))) {
            return;
        }
        db.exec("UPDATE log_pipelines SET mapping = ?::jsonb WHERE code = ?",
                Json.write(conversion), code);
        log.info("已修正流水线 {} 的 @timestamp 映射", code);
    }

    /**
     * 定点迁移：把映射里 {@code source <- logger} 改成 {@code attrs.logger <- logger}，
     * 保留采集端/归一化得到的 source，避免数据源身份被日志正文覆盖。
     */
    private void migrateLoggerSourceMapping(String code) {
        Map<String, Object> row = db.one("SELECT mapping FROM log_pipelines WHERE code=?", code);
        if (row.isEmpty() || row.get("mapping") == null) {
            return;
        }
        Object raw = normalizeRow(row).get("mapping");
        if (!(raw instanceof Map<?, ?> m)) {
            return;
        }
        Map<String, Object> current = castMap(m);
        if (!"logger".equals(String.valueOf(current.get("source")))) {
            return;
        }
        current.remove("source");
        if (current.get("attrs.logger") == null || String.valueOf(current.get("attrs.logger")).isBlank()) {
            current.put("attrs.logger", "logger");
        }
        db.exec("UPDATE log_pipelines SET mapping = ?::jsonb, updated_at = now() WHERE code = ?",
                Json.write(current), code);
        log.info("已修正流水线 {} 的 source 映射为 attrs.logger", code);
    }

    private static Map<String, Object> castMap(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        raw.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static Map<String, Object> orderedMap(String... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.put(kv[i], kv[i + 1]);
        }
        return out;
    }

    /** JSONB 列（PGobject / 字符串）统一转成 Map/List，避免响应里出现 "{\"a\":1}" 字符串。 */
    public static List<Map<String, Object>> normalizeRows(List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            out.add(normalizeRow(row));
        }
        return out;
    }

    public static Map<String, Object> normalizeRow(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : row.entrySet()) {
            Object value = e.getValue();
            if (value != null && "org.postgresql.util.PGobject".equals(value.getClass().getName())) {
                // 不直接引用 PGobject：两个驱动（pgjdbc / gsjdbc4）都在运行时挂载，编译期不绑死
                String text = String.valueOf(value);
                if (text != null && !text.isBlank()) {
                    String trimmed = text.trim();
                    value = trimmed.startsWith("{") || trimmed.startsWith("[")
                            ? Json.readAny(trimmed) : text;
                } else {
                    value = null;
                }
            }
            out.put(e.getKey(), value);
        }
        return out;
    }
}
