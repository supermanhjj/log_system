package com.nari.ruilog.system.db;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.security.PasswordService;

/**
 * 建表 + 种子数据。服务照常启动，失败原因记进 error，/health 会带出来；
 * 启动期按 1s/2s/4s 重试，运行期 /health 触发 60s 限频自愈（与 Python 版一致）。
 */
@Component
public class DbInitializer {

    private static final Logger log = LoggerFactory.getLogger(DbInitializer.class);
    private static final long REINIT_MIN_INTERVAL_MS = 60_000L;

    private final JdbcTemplate jdbc;
    private final PasswordService passwords;
    private final String seedAdminPassword;

    private volatile String error;
    private volatile boolean ready;
    private volatile long lastAttemptAt;

    public DbInitializer(JdbcTemplate jdbc,
                         PasswordService passwords,
                         @Value("${ruilog.seed-admin-password:${AUTH_SEED_ADMIN_PASSWORD:Admin@123}}")
                         String seedAdminPassword) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.seedAdminPassword = seedAdminPassword;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        for (long delay : new long[] {0, 1000, 2000, 4000}) {
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (init()) {
                return;
            }
        }
    }

    /** /health 调用：失败后 60s 内不重复尝试，避免探针把数据库打满。 */
    public synchronized void ensureReady() {
        if (ready) {
            return;
        }
        long now = System.currentTimeMillis();
        if (error != null && now - lastAttemptAt < REINIT_MIN_INTERVAL_MS) {
            return;
        }
        init();
    }

    public String error() {
        return error;
    }

    private synchronized boolean init() {
        lastAttemptAt = System.currentTimeMillis();
        try {
            // 必需：建表 + 账号租户/角色/管理员/参数。任何一步失败，服务接流量只会 500，必须不就绪
            for (String ddl : SystemSchema.ddl()) {
                jdbc.execute(ddl);
            }
            seedTenants();
            seedRoles();
            seedAdminUser();
            seedParams();
            seedStorageRows();
            com.nari.ruilog.common.db.BootstrapState.markServiceOk("system-service");
        } catch (Exception ex) {
            ready = false;
            error = ex.getClass().getSimpleName() + ": " + ex.getMessage();
            com.nari.ruilog.common.db.BootstrapState.markServiceFailed("system-service", "required", ex);
            log.error("数据库初始化失败（必需步骤未完成，服务不就绪）：{}", error, ex);
            return false;
        }
        // 可选：历史数据清理与列类型核对。失败只降级，不阻断接流
        optional("retireDemoTenants", this::retireDemoTenantsOnce);
        optional("seedNamespaceMappings", this::seedNamespaceMappings);
        optional("removeLegacyDemoUsers", this::removeLegacyDemoUsersOnce);
        optional("verifyJsonColumns", () -> {
            // 已有表不自动改类型，只核对并提示（JSONB / JSON / TEXT 三种模式都可能出现）
            com.nari.ruilog.common.db.JsonColumns.verify(jdbc, "audit_log", "detail");
            com.nari.ruilog.common.db.JsonColumns.verify(jdbc, "system_params", "options");
        });
        ready = true;
        error = null;
        log.info("数据库初始化完成（建表 + 种子数据）");
        return true;
    }

    /** 可选初始化步骤：失败记 WARN 并进就绪输出的 degraded 列表，不影响 ready。 */
    private void optional(String name, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            log.warn("可选初始化步骤 {} 失败（降级继续）：{}", name, ex.getMessage());
            com.nari.ruilog.common.db.BootstrapState.degrade("system-service", name, ex);
        }
    }

    private void seedTenants() {
        for (SystemSchema.TenantSeed t : SystemSchema.TENANT_SEEDS) {
            jdbc.update("INSERT INTO tenants (code, name) VALUES (?, ?) ON CONFLICT (code) DO NOTHING",
                    t.code(), t.name());
        }
    }

    /** 一次性清理历史演示租户：用 system_params 打标记，避免每次启动误删后来新建的同名租户。 */
    private void retireDemoTenantsOnce() {
        String key = "migration.retire_demo_tenants.v1";
        String mark = scalar("SELECT pvalue FROM system_params WHERE pkey = ?", key);
        if (mark != null) {
            return;
        }
        List<String> retired = SystemSchema.RETIRED_TENANT_CODES;
        String placeholders = placeholders(retired.size());
        jdbc.update("UPDATE users SET tenant_id=(SELECT id FROM tenants WHERE code='i6000') "
                + "WHERE tenant_id IN (SELECT id FROM tenants WHERE code IN (" + placeholders + "))",
                retired.toArray());
        jdbc.update("DELETE FROM tenant_quotas WHERE tenant_code IN (" + placeholders + ")",
                retired.toArray());
        jdbc.update("DELETE FROM namespace_tenant WHERE tenant IN (" + placeholders + ")",
                retired.toArray());
        jdbc.update("DELETE FROM tenants WHERE code IN (" + placeholders + ")", retired.toArray());
        jdbc.update("INSERT INTO system_params (pkey, pvalue) VALUES (?, ?) "
                + "ON CONFLICT (pkey) DO UPDATE SET pvalue=EXCLUDED.pvalue, updated_at=now()",
                key, "done");
    }

    private void seedNamespaceMappings() {
        for (SystemSchema.NamespaceSeed n : SystemSchema.NAMESPACE_TENANT_SEEDS) {
            jdbc.update("INSERT INTO namespace_tenant (namespace, tenant, note) VALUES (?, ?, ?) "
                    + "ON CONFLICT (namespace) DO NOTHING", n.namespace(), n.tenant(), n.note());
        }
    }

    private void seedRoles() {
        for (SystemSchema.RoleSeed role : SystemSchema.ROLE_SEEDS) {
            jdbc.update("INSERT INTO roles (key, name, scope_desc, sort_order) VALUES (?, ?, ?, ?) "
                    + "ON CONFLICT (key) DO NOTHING", role.key(), role.name(), role.scopeDesc(), role.order());
            for (String perm : role.perms()) {
                String[] parts = perm.split(":", 2);
                jdbc.update("INSERT INTO permissions (role_key, resource, action) VALUES (?, ?, ?) "
                        + "ON CONFLICT DO NOTHING", role.key(), parts[0], parts[1]);
            }
        }
    }

    private void removeLegacyDemoUsersOnce() {
        String key = "migration.remove_demo_users.v1";
        if (scalar("SELECT pvalue FROM system_params WHERE pkey = ?", key) != null) {
            return;
        }
        List<String> legacy = new ArrayList<>(SystemSchema.LEGACY_DEMO_USER_ACCOUNTS);
        jdbc.update("DELETE FROM users WHERE account IN (" + placeholders(legacy.size()) + ") "
                + "AND account <> 'admin'", legacy.toArray());
        jdbc.update("INSERT INTO system_params (pkey, pvalue) VALUES (?, ?) "
                + "ON CONFLICT (pkey) DO UPDATE SET pvalue=EXCLUDED.pvalue, updated_at=now()",
                key, "done");
    }

    private void seedAdminUser() {
        for (SystemSchema.UserSeed u : SystemSchema.USER_SEEDS) {
            Integer exists = scalarInt("SELECT 1 FROM users WHERE account=?", u.account());
            if (exists != null) {
                continue;
            }
            Integer tenantId = scalarInt("SELECT id FROM tenants WHERE code=?", u.tenant());
            if (tenantId == null) {
                continue;
            }
            jdbc.update("""
                    INSERT INTO users (tenant_id, account, name, password_hash, role_key,
                                       phone, enabled, is_builtin)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, tenantId, u.account(), u.name(), passwords.hash(seedAdminPassword),
                    u.roleKey(), u.phone(), u.enabled(), u.builtin());
        }
    }

    private void seedParams() {
        jdbc.update("DELETE FROM system_params WHERE pkey IN (" 
                + placeholders(SystemSchema.RETIRED_PARAMS.size()) + ")",
                SystemSchema.RETIRED_PARAMS.toArray());
        for (SystemSchema.ParamSeed p : SystemSchema.PARAM_SEEDS) {
            String options = toJsonArray(p.options());
            jdbc.update("""
                    INSERT INTO system_params (pkey, pvalue, ptype, label, note, options)
                    VALUES (?, ?, ?, ?, ?, ?::jsonb) ON CONFLICT (pkey) DO NOTHING
                    """, p.key(), p.value(), p.type(), p.label(), p.note(), options);
        }
    }

    private void seedStorageRows() {
        jdbc.update("INSERT INTO storage_config (id) VALUES (1) ON CONFLICT (id) DO NOTHING");
        List<String> codes = jdbc.queryForList("SELECT code FROM tenants ORDER BY id", String.class);
        for (String code : codes) {
            jdbc.update("INSERT INTO tenant_quotas (tenant_code) VALUES (?) "
                    + "ON CONFLICT (tenant_code) DO NOTHING", code);
        }
    }

    private String scalar(String sql, Object... args) {
        try {
            List<String> rows = jdbc.queryForList(sql, String.class, args);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (DataAccessException ex) {
            return null;
        }
    }

    private Integer scalarInt(String sql, Object... args) {
        try {
            List<Integer> rows = jdbc.queryForList(sql, Integer.class, args);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (DataAccessException ex) {
            return null;
        }
    }

    private static String placeholders(int n) {
        return String.join(",", java.util.Collections.nCopies(n, "?"));
    }

    private static String toJsonArray(List<String> values) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(values.get(i).replace("\"", "\\\"")).append('"');
        }
        return sb.append(']').toString();
    }
}
