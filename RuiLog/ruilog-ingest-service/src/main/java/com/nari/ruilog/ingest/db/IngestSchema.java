package com.nari.ruilog.ingest.db;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.db.BootstrapState;
import com.nari.ruilog.common.db.JsonCodec;
import com.nari.ruilog.common.db.JsonColumns;
import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.pipeline.PipelineStore;

/**
 * 建表 + 种子（Python init_db 的移植）：配置层表、主机台账、解析规则与审计表。
 *
 * <p>失败不阻塞启动：数据源列表仍可靠自动发现运行；但必须留完整堆栈，
 * 否则"哪条 SQL 挂了"无从定位（历史上曾因一条 LIKE 的 % 被当占位符，
 * 导致后续解析规则播种静默跳过、页面全空）。
 */
@Component
public class IngestSchema {

    private static final Logger log = LoggerFactory.getLogger(IngestSchema.class);

    private final IngestDb db;
    private final PipelineStore store;

    public IngestSchema(IngestDb db, PipelineStore store) {
        this.db = db;
        this.store = store;
    }

    /**
     * 初始化：建表是硬前置，失败直接抛出去并标记 BootstrapState（就绪探针据此 503）；
     * 种子与迁移失败只记日志，不阻断启动——现场表里可能已有同 code 的定制规则。
     */
    public void init() {
        try {
            createTables();
        } catch (RuntimeException ex) {
            BootstrapState.markFailed("createTables", ex);
            log.error("数据库初始化失败（建表未完成，服务不就绪）：{}", ex.getMessage(), ex);
            throw ex;
        }
        try {
            seedData();
        } catch (RuntimeException ex) {
            // 默认流水线/解析规则缺失会让采集直接不可用，按硬失败处理，就绪探针摘流
            BootstrapState.markFailed("seedData", ex);
            log.error("初始化关键种子失败（默认流水线不可用，服务不就绪）：{}", ex.getMessage(), ex);
            return;
        }
        BootstrapState.markOk();
    }

    /** 建表：全部 IF NOT EXISTS，可重复执行；失败即硬故障。 */
    private void createTables() {
        db.exec("""
                CREATE TABLE IF NOT EXISTS data_sources (
                    id SERIAL PRIMARY KEY,
                    tenant TEXT NOT NULL DEFAULT 'default',
                    source_key TEXT NOT NULL,
                    display_name TEXT,
                    ingest_type TEXT NOT NULL DEFAULT 'Agent',
                    endpoint TEXT,
                    region TEXT,
                    encoding TEXT DEFAULT 'UTF-8',
                    parser_rule TEXT,
                    sample_rate INTEGER DEFAULT 100,
                    target_index TEXT,
                    field_map {{jsonObj}},
                    tags {{jsonArr}},
                    extra {{jsonObj}},
                    status_override TEXT,
                    silence_warn_min INTEGER,
                    silence_offline_min INTEGER,
                    owner TEXT DEFAULT 'system',
                    note TEXT,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    UNIQUE (tenant, source_key)
                )
                """.replace("{{jsonObj}}", JsonCodec.objectColumn()).replace("{{jsonArr}}", JsonCodec.arrayColumn()));
        db.exec("""
                CREATE TABLE IF NOT EXISTS ingest_settings (
                    key TEXT PRIMARY KEY,
                    value {{jsonObj}},
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                )
                """.replace("{{jsonObj}}", JsonCodec.objectColumn()));
        db.exec("""
                CREATE TABLE IF NOT EXISTS hosts (
                    host       TEXT PRIMARY KEY,
                    tenant     TEXT NOT NULL,
                    env        TEXT NOT NULL DEFAULT 'prod',
                    role       TEXT,
                    note       TEXT,
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                )
                """);
        db.exec("""
                CREATE TABLE IF NOT EXISTS namespace_tenant (
                    namespace TEXT PRIMARY KEY,
                    tenant    TEXT NOT NULL DEFAULT '',
                    note      TEXT,
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                )
                """);
        // 审计表必须最先建好：后面任何步骤出问题都要能落审计/排障线索
        db.exec("""
                CREATE TABLE IF NOT EXISTS ingest_security_audit (
                    id             SERIAL PRIMARY KEY,
                    ts             TIMESTAMPTZ NOT NULL DEFAULT now(),
                    collector_code TEXT NOT NULL DEFAULT '',
                    action         TEXT NOT NULL,
                    injected       TEXT NOT NULL DEFAULT '',
                    inferred       TEXT NOT NULL DEFAULT '',
                    final_tenant   TEXT NOT NULL DEFAULT '',
                    host           TEXT NOT NULL DEFAULT '',
                    src_file       TEXT NOT NULL DEFAULT '',
                    sample         TEXT NOT NULL DEFAULT ''
                )
                """);
        store.initTables();
        JsonColumns.verify(db.jdbc(), "data_sources", "field_map", "tags", "extra");
        JsonColumns.verify(db.jdbc(), "ingest_settings", "value");
    }

    /** 种子与迁移：单步失败只记日志，后续步骤继续执行。 */
    private void seedData() {
        for (String[] seed : new String[][] {
                {"web", "log-system", "dev", "web", "平台前端/API 网关 nginx"},
                {"redis", "log-system", "dev", "cache", "平台缓存/会话 redis"},
                {"postgres", "log-system", "dev", "db", "平台元数据库 PostgreSQL"},
                {"kafka", "log-system", "dev", "mq", "日志主干 Kafka broker"}}) {
            step("seedHosts:" + seed[0], () -> db.exec("""
                    INSERT INTO hosts (host, tenant, env, role, note)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (host) DO NOTHING
                    """, seed[0], seed[1], seed[2], seed[3], seed[4]));
        }
        // K8s namespace → 租户映射：容器日志最可靠的归属来源（部署元数据，非正文）
        for (String host : List.of("web", "redis", "postgres", "kafka")) {
            step("tenantOf:" + host, () -> db.exec("UPDATE hosts SET tenant=? WHERE host=?", "log-system", host));
        }
        step("cleanupSimHosts", () -> db.exec("DELETE FROM hosts WHERE host LIKE ?", "%-sim"));
        // 默认解析规则与流水线：初始化必须幂等，失败要能定位到具体哪一步；
        // 这一步缺失等于采集不可用，必须向上抛而不是吞掉
        mustStep("seedParsers", store::seedDefaults);
    }

    /** 关键步骤：失败直接抛出，由 init() 标记为不就绪。 */
    private void mustStep(String name, Runnable action) {
        long t0 = System.currentTimeMillis();
        try {
            action.run();
            log.debug("初始化关键步骤 {} 完成（{}ms）", name, System.currentTimeMillis() - t0);
        } catch (RuntimeException ex) {
            log.error("初始化关键步骤 {} 失败：{}", name, ex.getMessage());
            throw new IllegalStateException("初始化关键步骤失败：" + name, ex);
        }
    }

    private void step(String name, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            log.warn("初始化步骤 {} 失败（继续后续步骤）：{}", name, ex.getMessage());
            BootstrapState.degrade("ingest-service", name, ex);
        }
    }

    /** 平台内置服务的数据源登记：只补缺失，不覆盖现场人工配置。 */
    public void seedBuiltinSources() {
        String tenant = Env.get("PLATFORM_TENANT", "log-system");
        for (String[] item : new String[][] {
                {"agent-service", "Agent管理服务"},
                {"ai-service", "智能管理服务"},
                {"alarm-service", "告警管理服务"},
                {"auth-service", "鉴权管理服务"},
                {"dashboard-service", "看板服务"},
                {"ingest-service", "内置计算服务"},
                {"ingest-consumer", "内置消费服务"},
                {"search-service", "检索服务"},
                {"system-service", "平台管理服务"},
                {"web", "平台网关"}}) {
            String key = item[0];
            String name = item[1];
            Integer warn = null;
            Integer offline = null;
            String note = "平台内置数据源，启动时自动登记";
            if ("web".equals(key)) {
                // 网关只记 error 级日志，空闲期无输出属正常，静默阈值按天级
                warn = 1440;
                offline = 2880;
                note = "Nginx 网关仅记录 error 级日志，空闲无日志属正常，静默阈值按天级设置";
            }
            try {
                db.exec("""
                        INSERT INTO data_sources
                               (tenant, source_key, display_name, ingest_type,
                                silence_warn_min, silence_offline_min, owner, note)
                           VALUES (?, ?, ?, 'Agent', ?, ?, '平台', ?)
                           ON CONFLICT (tenant, source_key) DO NOTHING
                        """, tenant, key, name, warn, offline, note);
            } catch (Exception ex) {
                log.warn("内置数据源登记失败（{}）：{}", key, ex.getMessage());
            }
        }
    }
}
