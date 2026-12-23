package com.nari.ruilog.system.db;

import java.util.List;

import com.nari.ruilog.common.db.JsonCodec;

/**
 * RBAC 六表 + 日志空间三表 + 自监测事件表的 DDL 与种子数据，
 * 与 Python 版 system-service/app/db.py 逐字对齐（幂等，可重复执行）。
 */
public final class SystemSchema {

    private SystemSchema() {
    }

    /**
     * DDL 是方法而不是常量：JSON 列类型要在运行时按 {@code GAUSSDB_JSON_MODE} 与能力自检结果决定，
     * 常量会在类加载时就把 JSONB 写死。
     */
    public static List<String> ddl() {
        return DDL_RAW.stream().map(sql -> sql
                .replace("{{jsonObj}}", JsonCodec.objectColumn())
                .replace("{{jsonArr}}", JsonCodec.arrayColumn())
                .replace("{{jsonEmptyObj}}", JsonCodec.emptyObject())
                .replace("{{jsonEmptyArr}}", JsonCodec.emptyArray())).toList();
    }

    private static final List<String> DDL_RAW = List.of(
            """
            CREATE TABLE IF NOT EXISTS tenants (
                id SERIAL PRIMARY KEY,
                code TEXT NOT NULL UNIQUE,
                name TEXT NOT NULL,
                enabled BOOLEAN NOT NULL DEFAULT TRUE,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS namespace_tenant (
                namespace TEXT PRIMARY KEY,
                tenant TEXT NOT NULL,
                note TEXT NOT NULL DEFAULT '',
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS roles (
                key TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                scope_desc TEXT NOT NULL DEFAULT '',
                is_builtin BOOLEAN NOT NULL DEFAULT TRUE,
                sort_order INTEGER NOT NULL DEFAULT 0,
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS permissions (
                id SERIAL PRIMARY KEY,
                role_key TEXT NOT NULL REFERENCES roles(key) ON DELETE CASCADE,
                resource TEXT NOT NULL,
                action TEXT NOT NULL,
                UNIQUE (role_key, resource, action)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS users (
                id SERIAL PRIMARY KEY,
                tenant_id INTEGER NOT NULL REFERENCES tenants(id),
                account TEXT NOT NULL UNIQUE,
                name TEXT NOT NULL,
                password_hash TEXT NOT NULL,
                role_key TEXT NOT NULL REFERENCES roles(key),
                phone TEXT NOT NULL DEFAULT '',
                email TEXT NOT NULL DEFAULT '',
                enabled BOOLEAN NOT NULL DEFAULT TRUE,
                last_login_at TIMESTAMPTZ,
                last_login_ip TEXT NOT NULL DEFAULT '',
                is_builtin BOOLEAN NOT NULL DEFAULT FALSE,
                token_version BIGINT NOT NULL DEFAULT 0,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """,
            "ALTER TABLE users ADD COLUMN IF NOT EXISTS token_version BIGINT NOT NULL DEFAULT 0",
            "CREATE INDEX IF NOT EXISTS idx_users_tenant ON users(tenant_id)",
            """
            CREATE TABLE IF NOT EXISTS audit_log (
                id BIGSERIAL PRIMARY KEY,
                tenant_id INTEGER,
                user_id INTEGER,
                user_name TEXT NOT NULL DEFAULT '',
                account TEXT NOT NULL DEFAULT '',
                action TEXT NOT NULL,
                target TEXT NOT NULL DEFAULT '',
                detail {{jsonObj}},
                ip TEXT NOT NULL DEFAULT '',
                result TEXT NOT NULL DEFAULT 'success',
                created_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_audit_created ON audit_log(created_at DESC)",
            """
            CREATE TABLE IF NOT EXISTS system_params (
                pkey TEXT PRIMARY KEY,
                pvalue TEXT NOT NULL DEFAULT '',
                ptype TEXT NOT NULL DEFAULT 'string',
                label TEXT NOT NULL DEFAULT '',
                note TEXT NOT NULL DEFAULT '',
                options {{jsonArr}},
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS platform_health_events (
                event_id VARCHAR(128) PRIMARY KEY,
                name TEXT NOT NULL,
                level VARCHAR(16) NOT NULL,
                source VARCHAR(128) NOT NULL,
                component VARCHAR(64) NOT NULL,
                group_name VARCHAR(32) NOT NULL DEFAULT '',
                health_status VARCHAR(16) NOT NULL,
                detail TEXT,
                status VARCHAR(16) NOT NULL,
                first_seen TIMESTAMP NOT NULL,
                last_seen TIMESTAMP NOT NULL,
                recovered_at TIMESTAMP NULL,
                updated_at TIMESTAMP NOT NULL
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS storage_config (
                id SMALLINT PRIMARY KEY DEFAULT 1 CHECK (id = 1),
                retain_days INTEGER NOT NULL DEFAULT 30,
                roll_threshold INTEGER NOT NULL DEFAULT 80,
                hot_cold_strategy TEXT NOT NULL DEFAULT 'hot7d',
                quota_gb INTEGER NOT NULL DEFAULT 0,
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """,
            "ALTER TABLE storage_config ADD COLUMN IF NOT EXISTS aggregate_retain_days INTEGER NOT NULL DEFAULT 90",
            """
            CREATE TABLE IF NOT EXISTS tenant_quotas (
                tenant_code TEXT PRIMARY KEY REFERENCES tenants(code) ON DELETE CASCADE,
                quota_gb INTEGER NOT NULL DEFAULT 0,
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS storage_snapshots (
                snap_date DATE NOT NULL,
                scope TEXT NOT NULL DEFAULT 'all',
                used_bytes BIGINT NOT NULL DEFAULT 0,
                doc_count BIGINT NOT NULL DEFAULT 0,
                index_count INTEGER NOT NULL DEFAULT 0,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                PRIMARY KEY (snap_date, scope)
            )
            """
    );

    public record PermissionDef(String resource, String label, List<String> actions) {
    }

    public static final List<PermissionDef> PERMISSION_TREE = List.of(
            new PermissionDef("overview", "运行总览", List.of("view")),
            new PermissionDef("monitor", "自监测总览", List.of("view", "diagnose")),
            new PermissionDef("search", "日志检索", List.of("view", "export")),
            new PermissionDef("dashboards", "仪表盘", List.of("view", "update")),
            new PermissionDef("alarms", "告警中心", List.of("view", "update")),
            new PermissionDef("data", "数据接入", List.of("view", "update")),
            new PermissionDef("agents", "Agent 管理", List.of("view", "update")),
            new PermissionDef("ai", "智能管理", List.of("view", "update")),
            new PermissionDef("settings", "平台管理", List.of("view")),
            new PermissionDef("user", "用户管理", List.of("view", "create", "update", "delete", "export")),
            new PermissionDef("role", "角色权限", List.of("view", "update")),
            new PermissionDef("tenant", "租户管理", List.of("view", "create", "update", "delete")),
            new PermissionDef("param", "系统参数", List.of("view", "update")),
            new PermissionDef("audit", "审计日志", List.of("view", "export")),
            new PermissionDef("storage", "日志空间", List.of("view", "update", "clean"))
    );

    public static final List<String> ALL_PERMS = PERMISSION_TREE.stream()
            .flatMap(p -> p.actions().stream().map(a -> p.resource() + ":" + a))
            .toList();

    public record RoleSeed(String key, String name, String scopeDesc, List<String> perms, int order) {
    }

    public static final List<RoleSeed> ROLE_SEEDS = List.of(
            new RoleSeed("platform_admin", "平台管理员", "全部菜单 · 全部数据源 · 用户与角色管理",
                    ALL_PERMS, 1),
            new RoleSeed("ops_duty", "运维值班", "检索 · 告警处置 · 仪表盘查看",
                    List.of("overview:view", "monitor:view", "monitor:diagnose", "search:view",
                            "search:export", "dashboards:view", "alarms:view", "alarms:update",
                            "data:view", "agents:view", "ai:view", "storage:view"), 2),
            new RoleSeed("viewer", "只读用户", "检索查看 · 仪表盘查看（只读）",
                    List.of("overview:view", "monitor:view", "search:view", "dashboards:view",
                            "alarms:view", "data:view", "agents:view"), 3),
            new RoleSeed("auditor", "审计员", "审计日志 · 操作记录导出 · 检索查看",
                    List.of("overview:view", "search:view", "audit:view", "audit:export"), 4)
    );

    public record TenantSeed(String code, String name) {
    }

    public static final List<TenantSeed> TENANT_SEEDS = List.of(
            new TenantSeed("i6000", "I6000 系统"),
            new TenantSeed("log-system", "日志平台")
    );

    public static final List<String> RESERVED_TENANT_CODES = List.of("all", "*");

    public static final List<String> RETIRED_TENANT_CODES = List.of("unknown", "default", "acme", "gp");

    public record NamespaceSeed(String namespace, String tenant, String note) {
    }

    public static final List<NamespaceSeed> NAMESPACE_TENANT_SEEDS = List.of(
            new NamespaceSeed("i6000", "i6000", "I6000 系统两个服务共用命名空间"),
            new NamespaceSeed("log-system", "log-system", "日志平台自身组件命名空间（预留）")
    );

    public record UserSeed(String account, String name, String roleKey, String tenant,
                           boolean enabled, String phone, boolean builtin) {
    }

    public static final List<UserSeed> USER_SEEDS = List.of(
            new UserSeed("admin", "系统管理员", "platform_admin", "log-system", true, "", true)
    );

    public static final List<String> LEGACY_DEMO_USER_ACCOUNTS = List.of(
            "ops_chenli", "ops_zhouhang", "ops_gaoyuan", "audit_linjing", "ops_zhaolei");

    public record ParamSeed(String key, String value, String type, String label,
                            String note, List<String> options) {
    }

    public static final List<ParamSeed> PARAM_SEEDS = List.of(
            new ParamSeed("search_limit", "5000", "int", "单次检索上限",
                    "超过上限请缩小时间范围或使用聚合语句", List.of()),
            new ParamSeed("search_p95_target", "800", "int", "检索耗时目标",
                    "单位 ms，运行总览的检索耗时 P95 卡片按此值判定达标 / 超标", List.of()),
            new ParamSeed("timezone", "Asia/Shanghai", "enum", "默认时区",
                    "检索时间与审计时间的展示时区", List.of("Asia/Shanghai", "UTC")),
            new ParamSeed("session_timeout_min", "30", "int", "会话超时",
                    "分钟，超时后需重新登录", List.of()),
            new ParamSeed("audit_enabled", "true", "bool", "操作审计",
                    "记录检索、导出、规则变更等操作，保留 180 天", List.of()),
            // 系统设置 · 日志导出页签（search_export_ 前缀由 ExportConfigController 单独维护）
            new ParamSeed("search_export_max_rows", "50000", "int", "单次导出上限",
                    "单次异步导出最多导出的日志条数，超过后按时间倒序截断并提示", List.of()),
            new ParamSeed("search_export_ttl_hours", "24", "int", "文件保留时长",
                    "导出文件超过保留时长后自动清理", List.of()),
            new ParamSeed("search_export_max_active_per_user", "1", "int", "单账号并发任务",
                    "同一账号同时运行的导出任务上限", List.of()),
            new ParamSeed("search_export_max_active_per_tenant", "2", "int", "单租户并发任务",
                    "同一租户同时运行的导出任务上限，不能小于单账号并发任务", List.of()),
            new ParamSeed("search_export_batch_size", "1000", "int", "每批读取条数",
                    "后台从 ES scroll 读取的批大小，读取完成后逐行写入 CSV", List.of()),
            new ParamSeed("search_export_dir", "/tmp/ruilog-exports", "string", "导出目录",
                    "搜索服务容器内本地目录，仅影响之后发起的任务；多副本部署需使用共享存储", List.of()),
            // 系统设置 · 登录安全页签（login_ 前缀由 LoginSecurityConfigController 单独维护）
            new ParamSeed("login_max_failures", "5", "int", "单账号失败上限",
                    "同一账号连续登录失败达到该次数后锁定", List.of()),
            new ParamSeed("login_lock_seconds", "900", "int", "账号锁定时长",
                    "账号被锁定后禁止登录的时长，到期自动解除", List.of()),
            new ParamSeed("login_ip_max_failures", "30", "int", "单 IP 失败上限",
                    "统计窗口内同一来源 IP 的登录失败上限", List.of()),
            new ParamSeed("login_ip_window_seconds", "60", "int", "IP 统计窗口",
                    "超过窗口内失败上限后，该 IP 在窗口剩余时间禁止登录", List.of())
    );

    public static final List<String> RETIRED_PARAMS = List.of("log_retain_days");
}
