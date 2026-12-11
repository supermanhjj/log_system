package com.nari.ruilog.system.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;

/**
 * 管理面审计：写入失败不影响业务，只记服务日志（与 Python 版 write_audit 口径一致）。
 */
@Component
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    private final JdbcTemplate jdbc;

    public AuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void write(CurrentUser user, String action, String target, String detailJson, String ip) {
        try {
            jdbc.update("""
                    INSERT INTO audit_log (tenant_id, user_id, user_name, account,
                                           action, target, detail, ip, result)
                    VALUES ((SELECT id FROM tenants WHERE code=?), ?, ?, ?, ?, ?, ?::jsonb, ?, 'success')
                    """, user.tenantCode(), user.id(), user.name(), user.account(),
                    action, target, detailJson == null ? "{}" : detailJson, ip == null ? "" : ip);
        } catch (Exception ex) {
            log.warn("审计日志写入失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    public void write(CurrentUser user, String action, String target) {
        write(user, action, target, "{}", "");
    }
}
