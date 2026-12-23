package com.nari.ruilog.search.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.search.es.EsClient;
import com.nari.ruilog.search.security.SearchSecurity;

class SearchQueryCursorTest {

    private static final JwtService JWT = new JwtService("unit-test-secret-0123456789", "HS256", 1440, true);

    private static SearchController controller(SearchSecurity security, EsClient es) {
        return controller(security, es, SearchRuntimePolicy.DEFAULTS);
    }

    private static SearchController controller(SearchSecurity security, EsClient es,
                                               SearchRuntimePolicy.Settings cfg) {
        return new SearchController(security, es, mock(JdbcTemplate.class),
                SearchRuntimePolicy.fixed(cfg), JWT);
    }

    private static SearchSecurity security() {
        SearchSecurity security = mock(SearchSecurity.class);
        SearchSecurity.Identity identity = new SearchSecurity.Identity(1, "admin", "管理员",
                "platform_admin", "平台管理员", "t1", "租户一", true);
        when(security.currentIdentity(anyString())).thenReturn(identity);
        when(security.resolveTenant(identity, "t1")).thenReturn("t1");
        when(security.resolveTenant(identity, "")).thenReturn("t1");
        when(security.tenantDirectory()).thenReturn(List.of());
        return security;
    }

    private static Map<String, Object> hit(Object sort, String message) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("@timestamp", "2026-12-22T01:00:00.000Z");
        source.put("message", message);
        source.put("tenant_id", "t1");
        Map<String, Object> hit = new LinkedHashMap<>();
        hit.put("_id", "id-" + message);
        hit.put("_source", source);
        hit.put("sort", sort);
        return hit;
    }

    private static Map<String, Object> resp(long total, String relation, String pitId, List<Object> hits) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("took", 4);
        if (pitId != null) {
            resp.put("pit_id", pitId);
        }
        resp.put("hits", Map.of("total", Map.of("value", total, "relation", relation), "hits", hits));
        return resp;
    }

    @Test
    void es8UsesPitAndShardDocAndAdvancesSearchAfter() {
        SearchSecurity security = security();
        EsClient es = mock(EsClient.class);
        when(es.version()).thenReturn("8.5.3");
        when(es.openPit(anyString(), anyString())).thenReturn("pit-1");
        Map<String, Object> page1 = resp(13412, "eq", "pit-1", List.of(
                hit(List.of(1000L, 3L), "one"),
                hit(List.of(900L, 2L), "extra")));
        Map<String, Object> page2 = resp(0, "eq", "pit-2", List.of(
                hit(List.of(900L, 2L), "two")));
        when(es.searchPit(anyMap())).thenReturn(page1, page2);

        SearchController controller = controller(security, es);
        Map<String, Object> out1 = controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 1), "Bearer t");
        assertThat(out1.get("cursorMode")).isEqualTo(true);
        assertThat(out1.get("cursorEngine")).isEqualTo("pit");
        assertThat(out1.get("total")).isEqualTo(13412L);
        assertThat(out1.get("hasNext")).isEqualTo(true);
        assertThat(out1.get("nextCursor")).isNotNull();
        assertThat((List<?>) out1.get("hits")).hasSize(1);

        String nextCursor = String.valueOf(out1.get("nextCursor"));
        Map<String, Object> out2 = controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 1, "cursor", nextCursor), "Bearer t");
        assertThat(out2.get("page")).isEqualTo(2);
        assertThat(out2.get("hasNext")).isEqualTo(false);
        assertThat((List<?>) out2.get("hits")).hasSize(1);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(es, times(2)).searchPit(captor.capture());
        Map<String, Object> body1 = captor.getAllValues().get(0);
        Map<String, Object> body2 = captor.getAllValues().get(1);
        assertThat(body1).doesNotContainKey("from");
        assertThat(body1).doesNotContainKey("search_after");
        assertThat(body1.get("size")).isEqualTo(2);
        assertThat(body1.get("track_total_hits")).isEqualTo(true);
        assertThat(body1.get("pit")).isInstanceOf(Map.class);
        assertThat(String.valueOf(body1.get("sort"))).contains("@timestamp").contains("_shard_doc")
                .doesNotContain("_id");
        assertThat(body2).containsKey("search_after");
        assertThat(body2.get("track_total_hits")).isEqualTo(false);
        assertThat(String.valueOf(body2.get("pit"))).contains("pit-1");
        verify(es, times(1)).openPit(anyString(), anyString());
    }

    @Test
    void dedicatedCloseEndpointClosesCurrentPit() {
        SearchSecurity security = security();
        EsClient es = mock(EsClient.class);
        when(es.version()).thenReturn("8.5.3");
        when(es.openPit(anyString(), anyString())).thenReturn("pit-close");
        when(es.searchPit(anyMap())).thenReturn(resp(5, "eq", "pit-close", List.of(
                hit(List.of(1000L, 3L), "one"))));

        SearchController controller = controller(security, es);
        Map<String, Object> out = controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 1), "Bearer t");
        Map<String, Object> closed = controller.closeCursor(
                Map.of("cursor", out.get("cursor")), "Bearer t");

        assertThat(closed.get("ok")).isEqualTo(true);
        verify(es).closePitQuietly("pit-close");
    }

    @Test
    void closeCursorRejectsMismatchedTenantAndAcceptsExplicitSameTenant() {
        SearchSecurity security = security();
        EsClient es = mock(EsClient.class);
        when(es.version()).thenReturn("8.5.3");
        when(es.openPit(anyString(), anyString())).thenReturn("pit-tenant");
        when(es.searchPit(anyMap())).thenReturn(resp(5, "eq", "pit-tenant", List.of(
                hit(List.of(1000L, 3L), "one"))));
        SearchController controller = controller(security, es);
        Map<String, Object> out = controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 1), "Bearer t");

        when(security.resolveTenant(any(), eq("t2"))).thenReturn("t2");
        assertThatThrownBy(() -> controller.closeCursor(
                Map.of("cursor", out.get("cursor"), "tenant", "t2"), "Bearer t"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("租户不一致");
        verify(es, never()).closePitQuietly("pit-tenant");

        Map<String, Object> closed = controller.closeCursor(
                Map.of("cursor", out.get("cursor"), "tenant", "t1"), "Bearer t");
        assertThat(closed.get("ok")).isEqualTo(true);
        verify(es).closePitQuietly("pit-tenant");
    }

    @Test
    void seekUsesRuntimeBatchLimit() {
        SearchSecurity security = security();
        EsClient es = mock(EsClient.class);
        when(es.version()).thenReturn("8.5.3");
        when(es.openPit(anyString(), anyString())).thenReturn("pit-seek");
        when(es.searchPit(anyMap())).thenReturn(resp(5, "eq", "pit-seek", List.of(
                hit(List.of(1000L, 3L), "one"))));
        SearchRuntimePolicy.Settings cfg = new SearchRuntimePolicy.Settings(
                16, 3000, 200, 10_000, true, 30, 5, 1, 1, 5000);
        SearchController controller = controller(security, es, cfg);

        Map<String, Object> first = controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 1), "Bearer t");
        assertThatThrownBy(() -> controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 1,
                "cursor", first.get("cursor"), "page", 3), "Bearer t"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("目标页距离过远");
    }

    @Test
    void es710UsesIdTiebreakerInsidePit() {
        SearchSecurity security = security();
        EsClient es = mock(EsClient.class);
        when(es.version()).thenReturn("7.10.2");
        when(es.openPit(anyString(), anyString())).thenReturn("pit-710");
        when(es.searchPit(anyMap())).thenReturn(resp(5, "eq", "pit-710", List.of(
                hit(List.of(1000L, "id-1"), "one"))));

        SearchController controller = controller(security, es);
        controller.query(Map.of("tenant", "t1", "cursorMode", true, "pageSize", 20), "Bearer t");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(es).searchPit(captor.capture());
        String sort = String.valueOf(captor.getValue().get("sort"));
        assertThat(sort).contains("_id").doesNotContain("_shard_doc");
    }

    @Test
    void es78FallsBackToPlainSearchAfterWithoutPit() {
        SearchSecurity security = security();
        EsClient es = mock(EsClient.class);
        when(es.version()).thenReturn("7.9.3");
        when(es.search(anyString(), anyMap())).thenReturn(resp(5, "eq", null, List.of(
                hit(List.of(1000L, "id-1"), "one"))));

        SearchController controller = controller(security, es);
        Map<String, Object> out = controller.query(
                Map.of("tenant", "t1", "cursorMode", true, "pageSize", 20), "Bearer t");
        assertThat(out.get("cursorEngine")).isEqualTo("search_after");
        verify(es, never()).openPit(anyString(), anyString());
        verify(es, never()).searchPit(anyMap());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(es).search(anyString(), captor.capture());
        assertThat(captor.getValue()).doesNotContainKey("pit");
        assertThat(String.valueOf(captor.getValue().get("sort"))).contains("_id");
    }

    @Test
    void cursorRejectsChangedConditionsAndExpiredPit() {
        SearchSecurity security = security();
        EsClient es = mock(EsClient.class);
        when(es.version()).thenReturn("8.5.3");
        SearchController controller = controller(security, es);

        String badToken = SearchCursor.encode(new SearchCursor.State(
                "t1", "wrong-fingerprint", "pit-1", List.of(), 2, 10, "eq", false, false), JWT);
        assertThatThrownBy(() -> controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 20, "cursor", badToken), "Bearer t"))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getStatus()).isEqualTo(400));
        verify(es, never()).openPit(anyString(), anyString());

        when(es.openPit(anyString(), anyString())).thenReturn("pit-expired");
        when(es.searchPit(anyMap())).thenThrow(
                new EsClient.SearchError("POST /_search -> HTTP 400: search_context_missing_exception", 400));
        assertThatThrownBy(() -> controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 20), "Bearer t"))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getStatus()).isEqualTo(410));
    }

    @Test
    void keywordFallbackIsCarriedIntoFollowingCursorPage() {
        SearchSecurity security = security();
        EsClient es = mock(EsClient.class);
        when(es.version()).thenReturn("8.5.3");
        when(es.openPit(anyString(), anyString())).thenReturn("pit-1");
        Map<String, Object> empty = resp(0, "eq", "pit-1", List.of());
        Map<String, Object> fallback = resp(2, "eq", "pit-1", List.of(
                hit(List.of(1000L, 2L), "one"), hit(List.of(900L, 1L), "extra")));
        when(es.searchPit(anyMap())).thenReturn(empty, fallback);

        SearchController controller = controller(security, es);
        Map<String, Object> out = controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 1,
                "filters", Map.of("keyword", "OnlyInLog")), "Bearer t");
        assertThat(out.get("total")).isEqualTo(2L);
        assertThat(out.get("hasNext")).isEqualTo(true);
        String nextCursor = String.valueOf(out.get("nextCursor"));
        SearchCursor.State state = SearchCursor.decode(nextCursor, JWT);
        assertThat(state.fulltext()).isTrue();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(es, times(2)).searchPit(captor.capture());
        assertThat(String.valueOf(captor.getAllValues().get(1).get("query"))).contains("traceId, log");
    }
    @Test
    void jumpToPageSeeksWithPitAndSearchAfter() {
        SearchSecurity security = security();
        EsClient es = mock(EsClient.class);
        when(es.version()).thenReturn("8.5.3");
        when(es.openPit(anyString(), anyString())).thenReturn("pit-1");
        Map<String, Object> page1 = resp(5, "eq", "pit-1", List.of(
                hit(List.of(1000L, 1L), "one"), hit(List.of(900L, 2L), "extra")));
        Map<String, Object> seek = resp(0, "eq", "pit-2", List.of(
                hit(List.of(900L, 2L), "two"), hit(List.of(800L, 3L), "three")));
        Map<String, Object> page3 = resp(0, "eq", "pit-3", List.of(hit(List.of(700L, 4L), "four")));
        when(es.searchPit(anyMap())).thenReturn(page1, seek, page3);

        SearchController controller = controller(security, es);
        Map<String, Object> first = controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 1), "Bearer t");
        assertThat(first.get("hasNext")).isEqualTo(true);

        // 带当前页游标 + 目标页码：服务端用同一 PIT 从前往后 search_after 跳到第 3 页
        Map<String, Object> jumped = controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 1,
                "cursor", first.get("cursor"), "page", 3), "Bearer t");
        assertThat(jumped.get("page")).isEqualTo(3);
        assertThat(jumped.get("total")).isEqualTo(5L);
        assertThat((List<?>) jumped.get("hits")).hasSize(1);
        assertThat(jumped.get("cursor")).isNotNull();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(es, times(3)).searchPit(captor.capture());
        Map<String, Object> seekBody = captor.getAllValues().get(1);
        Map<String, Object> finalBody = captor.getAllValues().get(2);
        assertThat(seekBody.get("size")).isEqualTo(2);
        assertThat(seekBody.get("_source")).isEqualTo(false);
        assertThat(seekBody.get("track_total_hits")).isEqualTo(false);
        assertThat(seekBody).doesNotContainKey("search_after");
        assertThat(String.valueOf(seekBody.get("pit"))).contains("pit-1");

        assertThat(finalBody.get("size")).isEqualTo(2);
        assertThat(finalBody).containsKey("search_after");
        assertThat(String.valueOf(finalBody.get("search_after"))).contains("800");
        assertThat(String.valueOf(finalBody.get("pit"))).contains("pit-2");

        // 超出总页数直接拒绝，不发起额外扫描
        assertThatThrownBy(() -> controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 1,
                "cursor", first.get("cursor"), "page", 6), "Bearer t"))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getStatus()).isEqualTo(400));
    }
    @Test
    void jumpOnEs78UsesPlainSearchAfterWithIdTiebreaker() {
        SearchSecurity security = security();
        EsClient es = mock(EsClient.class);
        when(es.version()).thenReturn("7.9.3");
        Map<String, Object> page1 = resp(5, "eq", null, List.of(
                hit(List.of(1000L, "id-one"), "one"), hit(List.of(900L, "id-extra"), "extra")));
        Map<String, Object> seek = resp(0, "eq", null, List.of(
                hit(List.of(900L, "id-two"), "two"), hit(List.of(800L, "id-three"), "three")));
        Map<String, Object> page3 = resp(0, "eq", null, List.of(hit(List.of(700L, "id-four"), "four")));
        when(es.search(anyString(), anyMap())).thenReturn(page1, seek, page3);

        SearchController controller = controller(security, es);
        Map<String, Object> first = controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 1), "Bearer t");
        Map<String, Object> jumped = controller.query(Map.of(
                "tenant", "t1", "cursorMode", true, "pageSize", 1,
                "cursor", first.get("cursor"), "page", 3), "Bearer t");
        assertThat(jumped.get("page")).isEqualTo(3);
        assertThat(jumped.get("cursorEngine")).isEqualTo("search_after");
        assertThat((List<?>) jumped.get("hits")).hasSize(1);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(es, times(3)).search(anyString(), captor.capture());
        Map<String, Object> seekBody = captor.getAllValues().get(1);
        assertThat(seekBody).doesNotContainKey("pit");
        assertThat(seekBody.get("_source")).isEqualTo(false);
        assertThat(String.valueOf(seekBody.get("sort"))).contains("_id").doesNotContain("_shard_doc");
        verify(es, never()).searchPit(anyMap());
        verify(es, never()).openPit(anyString(), anyString());
    }
}