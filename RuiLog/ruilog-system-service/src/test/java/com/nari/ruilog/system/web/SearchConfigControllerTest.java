package com.nari.ruilog.system.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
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

class SearchConfigControllerTest {

    private static final CurrentUser ADMIN = new CurrentUser(
            1L, "admin", "管理员", "platform_admin", "平台管理员",
            "t1", "租户一", true, "", null, 0L);

    @Test
    void saveUpsertsEvenWhenSeedRowIsMissing() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        SystemSecurity security = mock(SystemSecurity.class);
        AuditService audit = mock(AuditService.class);
        when(security.require("Bearer t", "param", "update")).thenReturn(ADMIN);
        SearchConfigController controller = new SearchConfigController(jdbc, security, audit);

        Map<String, Object> out = controller.save(
                new SearchConfigController.SearchConfigIn(Map.of("search_max_concurrent", 16)),
                "Bearer t", null);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture(), eq("search_max_concurrent"), eq("16"));
        assertThat(sql.getValue()).contains("INSERT INTO system_params")
                .contains("ON CONFLICT (pkey) DO UPDATE")
                .contains("EXCLUDED.pvalue");
        assertThat(out.get("ok")).isEqualTo(true);
        assertThat(out.get("saved")).isEqualTo(java.util.List.of("search_max_concurrent"));
    }

    @Test
    void invalidValueDoesNotWriteDatabase() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        SystemSecurity security = mock(SystemSecurity.class);
        AuditService audit = mock(AuditService.class);
        when(security.require("Bearer t", "param", "update")).thenReturn(ADMIN);
        SearchConfigController controller = new SearchConfigController(jdbc, security, audit);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.save(
                        new SearchConfigController.SearchConfigIn(Map.of("search_max_concurrent", -1)),
                        "Bearer t", null))
                .isInstanceOf(com.nari.ruilog.common.web.BizException.class)
                .hasMessageContaining("检索并发上限");
        verify(jdbc, org.mockito.Mockito.never()).update(anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }
}