package com.nari.ruilog.agent.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 采集端管控建表（Python agent-service init_db 移植）。
 *
 * <p>采集器凭证台账由 ingest-service 持有；这里同样建表并在两边保持 DDL 一致，
 * 让"生成接入包签发凭证"不依赖 ingest-service 先启动。
 */
@Component
public class AgentBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AgentBootstrap.class);

    private final JdbcTemplate jdbc;

    public AgentBootstrap(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS agents (
                        id SERIAL PRIMARY KEY,
                        tenant_id TEXT NOT NULL DEFAULT 'i6000',
                        hostname TEXT NOT NULL,
                        ip TEXT,
                        observed_ip TEXT,
                        version TEXT,
                        region TEXT,
                        os TEXT,
                        status_override TEXT,
                        heartbeat_timeout_sec INTEGER,
                        host_values JSONB NOT NULL DEFAULT '[]'::jsonb,
                        source_keys JSONB NOT NULL DEFAULT '[]'::jsonb,
                        field_map JSONB NOT NULL DEFAULT '{}'::jsonb,
                        config JSONB NOT NULL DEFAULT '{}'::jsonb,
                        tags JSONB NOT NULL DEFAULT '[]'::jsonb,
                        extra JSONB NOT NULL DEFAULT '{}'::jsonb,
                        note TEXT,
                        heartbeat_count BIGINT NOT NULL DEFAULT 0,
                        first_seen TIMESTAMPTZ NOT NULL DEFAULT now(),
                        last_seen TIMESTAMPTZ,
                        created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                    )
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS agent_upgrade_tasks (
                        id SERIAL PRIMARY KEY,
                        tenant_id TEXT NOT NULL DEFAULT 'i6000',
                        target_version TEXT NOT NULL,
                        concurrency INTEGER NOT NULL DEFAULT 1,
                        created_by TEXT DEFAULT 'system',
                        status TEXT NOT NULL DEFAULT 'running',
                        note TEXT,
                        created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        finished_at TIMESTAMPTZ
                    )
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS agent_commands (
                        id SERIAL PRIMARY KEY,
                        tenant_id TEXT NOT NULL DEFAULT 'i6000',
                        hostname TEXT NOT NULL,
                        type TEXT NOT NULL,
                        payload JSONB NOT NULL DEFAULT '{}'::jsonb,
                        status TEXT NOT NULL DEFAULT 'pending',
                        task_id INTEGER,
                        detail TEXT,
                        created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        delivered_at TIMESTAMPTZ,
                        acked_at TIMESTAMPTZ
                    )
                    """);
            // 老库平滑升级：CREATE TABLE IF NOT EXISTS 不会给已存在的表补列
            jdbc.execute("ALTER TABLE agents ADD COLUMN IF NOT EXISTS observed_ip TEXT");
            jdbc.execute("ALTER TABLE agents ADD COLUMN IF NOT EXISTS tenant_id TEXT NOT NULL DEFAULT 'i6000'");
            jdbc.execute("ALTER TABLE agent_commands ADD COLUMN IF NOT EXISTS tenant_id TEXT NOT NULL DEFAULT 'i6000'");
            jdbc.execute("ALTER TABLE agent_upgrade_tasks ADD COLUMN IF NOT EXISTS tenant_id TEXT NOT NULL DEFAULT 'i6000'");
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS log_collectors (
                        id           SERIAL PRIMARY KEY,
                        code         TEXT NOT NULL UNIQUE,
                        name         TEXT NOT NULL DEFAULT '',
                        tenant_allow JSONB NOT NULL DEFAULT '[]'::jsonb,
                        key_hash     TEXT NOT NULL DEFAULT '',
                        last_seen    TIMESTAMPTZ,
                        created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
                    )
                    """);
            // hostname 原来是全局唯一，多租户下必须放开；按约束定义匹配删除，避免硬编码约束名
            jdbc.execute("""
                    DO $$
                    DECLARE c record;
                    BEGIN
                        FOR c IN
                            SELECT conname FROM pg_constraint
                             WHERE conrelid = 'agents'::regclass AND contype = 'u'
                               AND pg_get_constraintdef(oid) = 'UNIQUE (hostname)'
                        LOOP
                            EXECUTE format('ALTER TABLE agents DROP CONSTRAINT %%I', c.conname);
                        END LOOP;
                    END $$;
                    """);
            jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_agents_tenant_hostname ON agents(tenant_id, hostname)");
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_agent_commands_tenant_status "
                    + "ON agent_commands(tenant_id, hostname, status)");
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_agent_upgrade_tasks_tenant "
                    + "ON agent_upgrade_tasks(tenant_id, id DESC)");
        } catch (RuntimeException ex) {
            log.warn("数据库初始化跳过（表可能已存在或数据库暂不可用）：{}: {}",
                    ex.getClass().getSimpleName(), ex.getMessage());
        }
    }
}
