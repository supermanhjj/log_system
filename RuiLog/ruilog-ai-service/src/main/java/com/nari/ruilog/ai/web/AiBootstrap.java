package com.nari.ruilog.ai.web;

import com.nari.ruilog.common.db.JsonCodec;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * AI 配置库建表 + 可编辑默认模板（Python ai-service init_db 移植）。
 *
 * <p>种子只给"还没有任何 provider"的默认租户写一次，避免多租户重复灌入；
 * 全部是「可编辑的默认模板」，不是已验证的全量 PPL 语法。
 */
@Component
public class AiBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AiBootstrap.class);

    /** 默认模板：与当前平台真实字段对齐，全部可编辑/可删除。 */
    private static final String[][] DEFAULT_GRAMMAR = {
            {"command", "source", "source=<index>", "默认模板；生成的语句默认不带 source= 段，索引由检索网关按租户补齐"},
            {"command", "where", "where <条件>", "默认模板；条件过滤，仅只读"},
            {"command", "stats", "stats count() by <字段>", "默认模板；聚合统计"},
            {"command", "fields", "fields <字段列表>", "默认模板；输出列裁剪"},
            {"command", "sort", "sort <字段>", "默认模板；排序"},
            {"command", "head", "head 100", "默认模板；结果条数上限"},
            {"field_alias", "级别", "level", "默认模板；可用「同步索引字段」按真实 mapping 覆盖"},
            {"field_alias", "服务", "source", "默认模板"},
            {"field_alias", "主机", "host", "默认模板"},
            {"field_alias", "状态码", "status", "默认模板"},
            {"field_alias", "链路ID", "traceId", "默认模板"},
            {"field_alias", "日志内容", "message", "默认模板"},
            {"field_alias", "原始日志", "raw", "默认模板"},
            {"field_alias", "日志类型", "log_class", "默认模板；取值 system / middleware / database / business"},
            {"field_alias", "来源类型", "source_type", "默认模板；如 syslog、nginx-access、mysql-slow、redis、app"},
            {"field_alias", "应用", "app", "默认模板；中间件/数据库实例所属应用名"},
            {"term_mapping", "系统日志", "log_class = 'system'", "默认模板"},
            {"term_mapping", "中间件日志", "log_class = 'middleware'", "默认模板"},
            {"term_mapping", "数据库日志", "log_class = 'database'", "默认模板"},
            {"term_mapping", "业务日志", "log_class = 'business'", "默认模板"},
            {"term_mapping", "慢查询", "source_type = 'mysql-slow'", "默认模板；对应 MySQL slow query log"},
            {"term_mapping", "登录失败", "source_type = 'auth' and level = 'WARN'", "默认模板；系统认证日志"},
            {"term_mapping", "错误日志", "level = 'ERROR'", "默认模板；按实际问法持续补充"},
            {"term_mapping", "告警日志", "level in ('WARN','WARNING','ERROR','FATAL')", "默认模板；告警=WARN 及以上"},
            {"term_mapping", "告警", "level in ('WARN','WARNING','ERROR','FATAL')", "默认模板；告警=WARN 及以上"},
            {"term_mapping", "5xx", "status >= 500", "默认模板"},
            {"term_mapping", "超时", "message 关键字 timeout", "默认模板；PPL 文本匹配写法需实测后固化"},
            {"time_rule", "最近10分钟", "由后端换算为绝对时间范围，不由模型计算", "确定性规则"},
            {"time_rule", "今天", "东八区自然日 00:00:00 起", "确定性规则"},
            {"example", "查询错误日志", "where level = 'ERROR' | head 100",
                    "默认模板；不含索引前缀，索引由检索网关按租户补齐"},
            {"example", "按级别统计", "stats count() by level | head 100",
                    "默认模板；不含索引前缀，索引由检索网关按租户补齐"},
            {"deny", "写操作关键字", "drop / delete / update / insert / create / alter / grant", "安全闸门"},
            {"deny", "跨索引 source", "仅允许 logs-<tenant> / logs-*", "安全闸门"},
            {"deny", "无 head 全表扫描", "生成语句必须带结果上限", "安全闸门"},
    };

    private static final String[][] CAPABILITY_SEEDS = {
            {"nl2ppl", "智能检索", "自然语言转 PPL 查询语句，生成后经校验闸门回填检索框", "1"},
            {"log_interpret", "智能解读", "多源日志查询与异常日志语义解读", "2"},
            {"assist_decision", "辅助决策", "故障模式匹配、预制规则分析、处置方案生成", "3"},
            {"deep_analysis", "深度分析", "自主规划排查思路、动态智能分析、处置方案生成", "4"},
    };

    /** 某个租户还没有任何语法规则时，按默认模板灌一份（幂等）。 */
    static void ensureDefaultGrammar(JdbcTemplate jdbc, String tenant) {
        if (tenant == null || tenant.isBlank() || "all".equals(tenant)) {
            return;
        }
        List<Integer> exists = jdbc.queryForList(
                "SELECT 1 FROM ai_grammar_rules WHERE tenant_id = ? LIMIT 1", Integer.class, tenant);
        if (!exists.isEmpty()) {
            return;
        }
        for (String[] rule : DEFAULT_GRAMMAR) {
            jdbc.update("""
                    INSERT INTO ai_grammar_rules (tenant_id, category, rule_key, rule_value, note)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (tenant_id, category, rule_key) DO NOTHING
                    """, tenant, rule[0], rule[1], rule[2], rule[3]);
        }
    }

    private final JdbcTemplate jdbc;

    public AiBootstrap(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(org.springframework.boot.ApplicationArguments args) {
        try {
            jdbc.execute(JsonCodec.ddl("""
                    CREATE TABLE IF NOT EXISTS ai_model_providers (
                        id SERIAL PRIMARY KEY,
                        tenant_id TEXT NOT NULL DEFAULT 'i6000',
                        name TEXT NOT NULL,
                        kind TEXT NOT NULL,
                        provider TEXT NOT NULL DEFAULT 'custom',
                        base_url TEXT NOT NULL DEFAULT '',
                        model_name TEXT NOT NULL DEFAULT '',
                        api_key TEXT NOT NULL DEFAULT '',
                        cli_path TEXT NOT NULL DEFAULT '',
                        cli_args TEXT NOT NULL DEFAULT '',
                        work_dir TEXT NOT NULL DEFAULT '',
                        timeout INTEGER NOT NULL DEFAULT 30,
                        enabled BOOLEAN NOT NULL DEFAULT TRUE,
                        is_default BOOLEAN NOT NULL DEFAULT FALSE,
                        note TEXT NOT NULL DEFAULT '',
                        extra {{jsonObj}},
                        created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                    )
                    """));
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ai_grammar_rules (
                        id SERIAL PRIMARY KEY,
                        tenant_id TEXT NOT NULL DEFAULT 'i6000',
                        category TEXT NOT NULL,
                        rule_key TEXT NOT NULL,
                        rule_value TEXT NOT NULL DEFAULT '',
                        priority INTEGER NOT NULL DEFAULT 0,
                        enabled BOOLEAN NOT NULL DEFAULT TRUE,
                        note TEXT NOT NULL DEFAULT '',
                        updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                    )
                    """);
            jdbc.execute(JsonCodec.ddl("""
                    CREATE TABLE IF NOT EXISTS ai_capabilities (
                        tenant_id TEXT NOT NULL DEFAULT 'i6000',
                        cap_key TEXT NOT NULL,
                        name TEXT NOT NULL,
                        description TEXT NOT NULL DEFAULT '',
                        status TEXT NOT NULL DEFAULT 'planned',
                        enabled BOOLEAN NOT NULL DEFAULT FALSE,
                        config {{jsonObj}},
                        note TEXT NOT NULL DEFAULT '',
                        sort_order INTEGER NOT NULL DEFAULT 0,
                        updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                    )
                    """));
            // 老库平滑升级：CREATE TABLE IF NOT EXISTS 不会给已存在的表补列
            jdbc.execute("ALTER TABLE ai_model_providers ADD COLUMN IF NOT EXISTS tenant_id TEXT NOT NULL DEFAULT 'i6000'");
            jdbc.execute("ALTER TABLE ai_grammar_rules ADD COLUMN IF NOT EXISTS tenant_id TEXT NOT NULL DEFAULT 'i6000'");
            jdbc.execute("ALTER TABLE ai_capabilities ADD COLUMN IF NOT EXISTS tenant_id TEXT NOT NULL DEFAULT 'i6000'");

            // 全局唯一约束 → 按租户唯一；按约束定义匹配删除，不硬编码约束名
            jdbc.execute("""
                    DO $$
                    DECLARE c record;
                    BEGIN
                        FOR c IN
                            SELECT conname FROM pg_constraint
                             WHERE conrelid = 'ai_model_providers'::regclass AND contype = 'u'
                               AND pg_get_constraintdef(oid) = 'UNIQUE (name)'
                        LOOP
                            EXECUTE format('ALTER TABLE ai_model_providers DROP CONSTRAINT %%I', c.conname);
                        END LOOP;
                    END $$;
                    """);
            jdbc.execute("""
                    DO $$
                    DECLARE c record;
                    BEGIN
                        FOR c IN
                            SELECT conname FROM pg_constraint
                             WHERE conrelid = 'ai_grammar_rules'::regclass AND contype = 'u'
                               AND pg_get_constraintdef(oid) = 'UNIQUE (category, rule_key)'
                        LOOP
                            EXECUTE format('ALTER TABLE ai_grammar_rules DROP CONSTRAINT %%I', c.conname);
                        END LOOP;
                    END $$;
                    """);
            jdbc.execute("""
                    DO $$
                    DECLARE c record;
                    BEGIN
                        FOR c IN
                            SELECT conname FROM pg_constraint
                             WHERE conrelid = 'ai_capabilities'::regclass AND contype = 'p'
                        LOOP
                            EXECUTE format('ALTER TABLE ai_capabilities DROP CONSTRAINT %%I', c.conname);
                        END LOOP;
                    END $$;
                    """);
            jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_ai_providers_tenant_name "
                    + "ON ai_model_providers(tenant_id, name)");
            jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_ai_grammar_tenant_cat_key "
                    + "ON ai_grammar_rules(tenant_id, category, rule_key)");
            jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_ai_capabilities_tenant_key "
                    + "ON ai_capabilities(tenant_id, cap_key)");

            List<Integer> seeded = jdbc.queryForList(
                    "SELECT 1 FROM ai_model_providers WHERE tenant_id = 'i6000' LIMIT 1", Integer.class);
            if (seeded.isEmpty()) {
                for (String[] cap : CAPABILITY_SEEDS) {
                    jdbc.update("""
                            INSERT INTO ai_capabilities (tenant_id, cap_key, name, description, status, enabled, sort_order)
                            VALUES ('i6000', ?, ?, ?, 'planned', FALSE, ?)
                            ON CONFLICT (tenant_id, cap_key) DO NOTHING
                            """, cap[0], cap[1], cap[2], Integer.parseInt(cap[3]));
                }
                // NL→PPL 运行时已落地：只更新状态，不改动用户已保存的 enabled 开关
                jdbc.update("UPDATE ai_capabilities SET status = 'available' "
                        + "WHERE tenant_id = 'i6000' AND cap_key = 'nl2ppl' AND status <> 'available'");
                for (String[] rule : DEFAULT_GRAMMAR) {
                    jdbc.update("""
                            INSERT INTO ai_grammar_rules (tenant_id, category, rule_key, rule_value, note)
                            VALUES ('i6000', ?, ?, ?, ?)
                            ON CONFLICT (tenant_id, category, rule_key) DO NOTHING
                            """, rule[0], rule[1], rule[2], rule[3]);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("数据库初始化跳过（表可能已存在或数据库暂不可用）：{}: {}",
                    ex.getClass().getSimpleName(), ex.getMessage());
        }
    }
}
