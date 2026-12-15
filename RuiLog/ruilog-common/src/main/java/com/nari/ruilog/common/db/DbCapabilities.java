package com.nari.ruilog.common.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.nari.ruilog.common.config.Config;

/**
 * 数据库能力自检：启动时对着"一台不认识的库"跑几条探针，决定后续走哪条兼容路径。
 *
 * <p>四条硬规矩（第二版复审后收紧）：
 * <ol>
 *   <li>建临时表和所有探针**用同一个物理连接**——不同连接之间临时表不可见；</li>
 *   <li>整段探测在一个事务里，每条探针前设保存点，失败回滚到保存点，结束统一 rollback，
 *       不往库里留任何对象；</li>
 *   <li>权限不足、超时、连不上、看不懂的错误一律判 {@link CapabilityStatus#UNKNOWN}，
 *       绝不推断成"不支持"；</li>
 *   <li>{@code 42P01}（对象不可见）也不是"不支持"——那是连接或 schema 的问题。</li>
 * </ol>
 */
public final class DbCapabilities {

    private static final Logger log = LoggerFactory.getLogger(DbCapabilities.class);

    /** 需要探测且真正被代码使用的能力。 */
    public enum Feature {
        ON_CONFLICT("ON CONFLICT"),
        ON_DUPLICATE_KEY("ON DUPLICATE KEY"),
        JSONB("JSONB"),
        JSON("JSON"),
        INDEX_IF_NOT_EXISTS("CREATE INDEX IF NOT EXISTS"),
        RETURNING("RETURNING");

        private final String label;

        Feature(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** UPSERT 实际走哪条路。MERGE 未实现，不再对外暴露。 */
    public enum UpsertPath {
        /** 原生 INSERT ... ON CONFLICT。 */
        NATIVE,
        /** INSERT ... ON DUPLICATE KEY UPDATE（需人工开启，冲突判定比 ON CONFLICT 宽）。 */
        DUPLICATE,
        /** 事务化两步：UPDATE → INSERT → 唯一冲突后按语义重试。 */
        TWO_STEP
    }

    private static volatile DbCapabilities instance;

    private final Map<Feature, CapabilityStatus> status = new LinkedHashMap<>();
    private final boolean probeEnabled;

    private DbCapabilities(Map<Feature, CapabilityStatus> status, boolean probeEnabled) {
        this.status.putAll(status);
        this.probeEnabled = probeEnabled;
    }

    /** 首次执行 SQL 前调用；失败不抛出，降级为"能力全未知"。 */
    public static void ensure(DataSource ds) {
        if (instance != null) {
            return;
        }
        synchronized (DbCapabilities.class) {
            if (instance == null) {
                instance = probe(ds);
                logSummary(instance);
            }
        }
    }

    public static DbCapabilities get() {
        return instance;
    }

    /** 只给单测用：换数据源或换模式后重新探测。 */
    public static void reset() {
        instance = null;
    }

    public static CapabilityStatus statusOf(Feature feature) {
        DbCapabilities caps = instance;
        if (caps == null) {
            return CapabilityStatus.UNKNOWN;
        }
        return caps.status.getOrDefault(feature, CapabilityStatus.UNKNOWN);
    }

    public boolean probeEnabled() {
        return probeEnabled;
    }

    public Map<Feature, CapabilityStatus> all() {
        return Map.copyOf(status);
    }

    // ------------------------------------------------------------------
    // 路径选择
    // ------------------------------------------------------------------
    public static UpsertPath upsertPath() {
        String mode = Config.get("GAUSSDB_UPSERT_MODE", "auto").toLowerCase(Locale.ROOT);
        if (!DbDialect.isMysql() && DbDialect.dialectType() != DbDialectType.GAUSSDB) {
            // 原生 PG / PolarDB PG：一直走 ON CONFLICT，不参与降级
            return UpsertPath.NATIVE;
        }
        if (DbDialect.isMysql()) {
            return UpsertPath.DUPLICATE;
        }
        switch (mode) {
            case "native":
                return UpsertPath.NATIVE;
            case "duplicate":
                return UpsertPath.DUPLICATE;
            case "fallback":
            case "twostep":
            case "two-step":
                return UpsertPath.TWO_STEP;
            default:
                return autoUpsertPath();
        }
    }

    private static UpsertPath autoUpsertPath() {
        if (statusOf(Feature.ON_CONFLICT) == CapabilityStatus.SUPPORTED) {
            return UpsertPath.NATIVE;
        }
        // 语法确认不支持或能力未知，都走两步法：它只依赖 UPDATE/INSERT，
        // 从 PG 9.2 到 17 都能跑，也不挑兼容模式。
        return UpsertPath.TWO_STEP;
    }

    /**
     * RETURNING 是否可用。
     *
     * <p>GaussDB 上 UNKNOWN 不能按"可用"处理——现场 2.x 内核不确定，一旦下发带 RETURNING 的语句
     * 会直接报错；按回查处理只是多一次查询，不会失败。原生 PG 的 UNKNOWN 仍按可用（PG 8.2 起就有）。
     */
    public static boolean returningUsable() {
        String mode = Config.get("GAUSSDB_RETURNING_MODE", "auto").toLowerCase(Locale.ROOT);
        if ("native".equals(mode)) {
            return true;
        }
        if ("lookup".equals(mode) || "fallback".equals(mode)) {
            return false;
        }
        CapabilityStatus st = statusOf(Feature.RETURNING);
        if (st == CapabilityStatus.SUPPORTED) {
            return true;
        }
        if (st == CapabilityStatus.UNSUPPORTED) {
            return false;
        }
        return DbDialect.dialectType() != DbDialectType.GAUSSDB;
    }

    /**
     * JSON 存储形态三档：jsonb / json / text。
     *
     * <p>jsonb 需要内核真支持（含 ->> 运算符），否则退 json；json 也用不了就退 text（不做类型转换）。
     * 显式配置写错时忽略并回落到自检，避免把不认识的取值当参数传给 SQL。
     */
    public static String jsonMode() {
        String mode = Config.get("GAUSSDB_JSON_MODE", "auto").toLowerCase(Locale.ROOT);
        if ("jsonb".equals(mode) || "json".equals(mode) || "text".equals(mode)) {
            return mode;
        }
        if (!mode.isEmpty() && !"auto".equals(mode)) {
            log.warn("GAUSSDB_JSON_MODE={} 不是 jsonb/json/text，按 auto 自检处理", mode);
        }
        CapabilityStatus jsonb = statusOf(Feature.JSONB);
        if (jsonb == CapabilityStatus.SUPPORTED) {
            return "jsonb";
        }
        CapabilityStatus json = statusOf(Feature.JSON);
        if (json == CapabilityStatus.SUPPORTED) {
            return "json";
        }
        if (json == CapabilityStatus.UNSUPPORTED) {
            return "text";
        }
        // 未知：GaussDB 2.x 未必有 jsonb，退一档用 json；原生 PG 直接 jsonb
        return DbDialect.dialectType() == DbDialectType.GAUSSDB ? "json" : "jsonb";
    }

    public static boolean indexIfNotExistsUsable() {
        String mode = Config.get("GAUSSDB_INDEX_MODE", "auto").toLowerCase(Locale.ROOT);
        if ("native".equals(mode)) {
            return true;
        }
        if ("fallback".equals(mode)) {
            return false;
        }
        return statusOf(Feature.INDEX_IF_NOT_EXISTS) != CapabilityStatus.UNSUPPORTED;
    }

    // ------------------------------------------------------------------
    // 探测实现：单连接 + 保存点 + 整段回滚
    // ------------------------------------------------------------------
    private static DbCapabilities probe(DataSource ds) {
        Map<Feature, CapabilityStatus> out = new LinkedHashMap<>();
        for (Feature f : Feature.values()) {
            out.put(f, CapabilityStatus.UNKNOWN);
        }
        boolean enabled = !"off".equalsIgnoreCase(Config.get("DB_CAPABILITY_PROBE", "auto"));
        if (!enabled || ds == null) {
            return new DbCapabilities(out, enabled && ds != null);
        }
        String table = "ruilog_cap_" + Integer.toHexString(ThreadLocalRandom.current().nextInt(0x100000, 0xFFFFFF));
        try (Connection con = ds.getConnection()) {
            boolean auto = con.getAutoCommit();
            con.setAutoCommit(false);
            try {
                try (Statement st = con.createStatement()) {
                    st.execute("CREATE TEMP TABLE " + table + " (a INT PRIMARY KEY, b TEXT)");
                }
                try (Statement st = con.createStatement()) {
                    st.execute("INSERT INTO " + table + " (a, b) VALUES (1, 'x')");
                }
                if (DbDialect.dialectType() == DbDialectType.GAUSSDB) {
                    // GaussDB 内核不认这两条语法，实测只有两种结果：报 42601（日志多一条 syntax error，
                    // 旧内核还会把事务置为 aborted，后续探针全部失真），或者被兼容层吞掉、误判成 SUPPORTED。
                    // 现场已确认不支持，这里直接给结论，不再下发。
                    out.put(Feature.ON_CONFLICT, CapabilityStatus.UNSUPPORTED);
                    out.put(Feature.ON_DUPLICATE_KEY, CapabilityStatus.UNSUPPORTED);
                } else {
                    out.put(Feature.ON_CONFLICT, probe(con,
                            "INSERT INTO " + table + " (a, b) VALUES (1, 'y') ON CONFLICT (a) DO UPDATE SET b=EXCLUDED.b"));
                    out.put(Feature.ON_DUPLICATE_KEY, probe(con,
                            "INSERT INTO " + table + " (a, b) VALUES (1, 'y') ON DUPLICATE KEY UPDATE b=VALUES(b)"));
                }
                out.put(Feature.JSONB, probeQuery(con, "SELECT '{\"a\":1}'::jsonb ->> 'a'"));
                out.put(Feature.JSON, probeQuery(con, "SELECT '{\"a\":1}'::json ->> 'a'"));
                out.put(Feature.INDEX_IF_NOT_EXISTS, probe(con,
                        "CREATE INDEX IF NOT EXISTS idx_" + table + " ON " + table + " (b)"));
                out.put(Feature.RETURNING, probeReturning(con,
                        "INSERT INTO " + table + " (a, b) VALUES (3, 'r') RETURNING a"));
            } catch (Exception ex) {
                log.warn("数据库能力自检无法建临时表，能力按未知处理（走最保守路径）：{}", ex.getMessage());
                safeRollback(con, null);
            } finally {
                safeRollback(con, null);
                try {
                    con.setAutoCommit(auto);
                } catch (SQLException ignored) {
                    // 归还连接前尽力恢复
                }
            }
        } catch (Exception ex) {
            log.warn("数据库能力自检拿不到连接，能力按未知处理：{}", ex.getMessage());
        }
        return new DbCapabilities(out, true);
    }

    private static CapabilityStatus probe(Connection con, String sql) {
        Savepoint sp = savepoint(con);
        try (Statement st = con.createStatement()) {
            st.execute(sql);
            return CapabilityStatus.SUPPORTED;
        } catch (Exception ex) {
            rollbackTo(con, sp);
            return classify(toSqlException(ex));
        }
    }

    private static CapabilityStatus probeQuery(Connection con, String sql) {
        Savepoint sp = savepoint(con);
        try (Statement st = con.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? CapabilityStatus.SUPPORTED : CapabilityStatus.UNSUPPORTED;
        } catch (Exception ex) {
            rollbackTo(con, sp);
            return classify(toSqlException(ex));
        }
    }

    private static CapabilityStatus probeReturning(Connection con, String sql) {
        Savepoint sp = savepoint(con);
        try (PreparedStatement ps = con.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            return rs.next() ? CapabilityStatus.SUPPORTED : CapabilityStatus.UNSUPPORTED;
        } catch (Exception ex) {
            rollbackTo(con, sp);
            return classify(toSqlException(ex));
        }
    }

    private static Savepoint savepoint(Connection con) {
        try {
            return con.setSavepoint();
        } catch (SQLException ex) {
            log.debug("探针保存点创建失败，后续按整段回滚：{}", ex.getMessage());
            return null;
        }
    }

    private static void rollbackTo(Connection con, Savepoint sp) {
        if (sp == null) {
            return;
        }
        try {
            con.rollback(sp);
        } catch (SQLException ex) {
            log.debug("探针回滚到保存点失败：{}", ex.getMessage());
        }
    }

    private static void safeRollback(Connection con, Savepoint sp) {
        try {
            if (sp != null) {
                con.rollback(sp);
            } else {
                con.rollback();
            }
        } catch (SQLException ignored) {
            // 事务可能已结束
        }
    }

    /**
     * 驱动会把 SQL 错误再包一层 RuntimeException（现场 GaussDB 的 {@code GaussDatabaseException}
     * 就是这样），只 catch SQLException 会让探针异常穿透到 Bean 创建、把启动打断。
     * 这里统一折算回 SQLException，交给 classify 走"看不懂就判 UNKNOWN"的保守路径。
     */
    private static SQLException toSqlException(Exception ex) {
        if (ex instanceof SQLException se) {
            return se;
        }
        return new SQLException(ex.getClass().getSimpleName() + ": " + ex.getMessage(), ex);
    }

    private static CapabilityStatus classify(SQLException ex) {
        String state = ex.getSQLState();
        if (state == null) {
            return CapabilityStatus.UNKNOWN;
        }
        // 权限、事务、连接、对象不可见都不能推断成"数据库不支持"
        if (state.startsWith("425") || state.startsWith("08") || state.startsWith("53")
                || state.startsWith("57") || state.equals("42P01") || state.equals("3F000")) {
            return CapabilityStatus.UNKNOWN;
        }
        if (state.equals("42601") || state.equals("42883") || state.equals("42703")
                || state.equals("42P02") || state.equals("42704") || state.equals("0A000")) {
            return CapabilityStatus.UNSUPPORTED;
        }
        String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
        if (msg.contains("permission denied") || msg.contains("insufficient")) {
            return CapabilityStatus.UNKNOWN;
        }
        if (msg.contains("syntax error") || msg.contains("not supported")
                || msg.contains("does not exist")) {
            return CapabilityStatus.UNSUPPORTED;
        }
        return CapabilityStatus.UNKNOWN;
    }

    private static void logSummary(DbCapabilities caps) {
        StringBuilder sb = new StringBuilder();
        sb.append("数据库能力自检：");
        for (Map.Entry<Feature, CapabilityStatus> e : caps.status.entrySet()) {
            sb.append(e.getKey().label()).append('=').append(e.getValue()).append("  ");
        }
        sb.append("UPSERT 路径=").append(upsertPath().name());
        sb.append("  RETURNING=").append(returningUsable() ? "on" : "lookup");
        sb.append("  索引IF=").append(indexIfNotExistsUsable() ? "native" : "fallback");
        sb.append("  JSON=").append(jsonMode());
        log.info(sb.toString());
    }

    /** 给 /health 用：不含口令，只有判定结果，并且反映实际执行路径。 */
    public static Map<String, Object> describe() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dialect", DbDialect.dialectType().name().toLowerCase(Locale.ROOT));
        out.put("schema", RuiLogDataSourceConfig.schemaName());
        out.put("probe", instance != null && instance.probeEnabled ? "on" : "off");
        Map<String, String> caps = new LinkedHashMap<>();
        DbCapabilities caps0 = instance;
        if (caps0 != null) {
            for (Map.Entry<Feature, CapabilityStatus> e : caps0.status.entrySet()) {
                caps.put(e.getKey().name().toLowerCase(Locale.ROOT), e.getValue().name());
            }
        }
        out.put("capabilities", caps);
        out.put("upsertPath", upsertPath().name());
        out.put("returning", returningUsable() ? "native" : "lookup");
        out.put("indexIfNotExists", indexIfNotExistsUsable() ? "native" : "fallback");
        out.put("jsonMode", jsonMode());
        return out;
    }
}