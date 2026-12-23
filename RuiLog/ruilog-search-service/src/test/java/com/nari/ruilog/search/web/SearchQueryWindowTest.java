package com.nari.ruilog.search.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.search.es.EsClient;
import com.nari.ruilog.search.security.SearchSecurity;

/** /query 的分页窗口元数据与总数关系：前端据此收住页码与“≥”展示。 */
class SearchQueryWindowTest {

    @Test
    void queryReturnsWindowMetadataForExactTotal() {
        SearchSecurity security = mock(SearchSecurity.class);
        EsClient es = mock(EsClient.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        SearchSecurity.Identity identity = new SearchSecurity.Identity(1, "admin", "管理员",
                "platform_admin", "平台管理员", "t1", "租户一", true);
        when(security.currentIdentity(anyString())).thenReturn(identity);
        when(security.resolveTenant(identity, "t1")).thenReturn("t1");
        when(security.tenantDirectory()).thenReturn(List.of());

        Map<String, Object> hits = new LinkedHashMap<>();
        hits.put("total", Map.of("value", 13412, "relation", "eq"));
        hits.put("hits", List.of());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("took", 3);
        resp.put("hits", hits);
        when(es.search(anyString(), anyMap())).thenReturn(resp);

        SearchController controller = new SearchController(security, es, jdbc,
                SearchRuntimePolicy.fixed(SearchRuntimePolicy.DEFAULTS),
                new JwtService("unit-test-secret-0123456789", "HS256", 1440, true));
        Map<String, Object> out = controller.query(
                Map.of("tenant", "t1", "page", 1, "pageSize", 20), "Bearer t");
        assertThat(out.get("total")).isEqualTo(13412L);
        assertThat(out.get("totalRelation")).isEqualTo("eq");
        SearchRuntimePolicy.Settings cfg = SearchRuntimePolicy.DEFAULTS;
        assertThat(out.get("maxWindow")).isEqualTo(cfg.maxWindow());
        assertThat(out.get("maxPage")).isEqualTo(SearchLimits.maxPage(20, cfg));
        assertThat(out.get("windowExceeded")).isEqualTo(true);
    }

    @Test
    void queryKeepsGteRelationWhenTotalIsCapped() {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("hits", Map.of("total", Map.of("value", 10000, "relation", "gte"), "hits", List.of()));
        assertThat(SearchController.hitTotalRelation(resp)).isEqualTo("gte");
    }
}
