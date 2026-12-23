package com.nari.ruilog.system.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import com.nari.ruilog.system.audit.AuditService;
import com.nari.ruilog.system.security.SystemSecurity;
import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;

class LoginSecurityConfigControllerTest {

    private static final CurrentUser ADMIN = new CurrentUser(
            1L, "admin", "管理员", "platform_admin", "平台管理员",
            "t1", "租户一", true, "", null, 0L);

    @Test
    void saveUpsertsAndReturnsSavedKeys() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        SystemSecurity security = mock(SystemSecurity.class);
        AuditService audit = mock(AuditService.class);
        when(security.require("Bearer t", "param", "update")).thenReturn(ADMIN);
        LoginSecurityConfigController controller =
                new LoginSecurityConfigController(jdbc, security, audit);

        Map<String, Object> out = controller.save(
                new LoginSecurityConfigController.LoginSecurityConfigIn(
                        Map.of("login_max_failures", 3, "login_ip_max_failures", 20)),
                "Bearer t", null);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture(), eq("login_max_failures"), eq("3"));
        verify(jdbc).update(sql.capture(), eq("login_ip_max_failures"), eq("20"));
        assertThat(sql.getAllValues()).allSatisfy(s ->
                assertThat(s).contains("INSERT INTO system_params")
                        .contains("ON CONFLICT (pkey) DO UPDATE"));
        assertThat(out.get("ok")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        java.util.List<String> saved = (java.util.List<String>) out.get("saved");
        assertThat(saved).containsExactlyInAnyOrder("login_max_failures", "login_ip_max_failures");
    }
}