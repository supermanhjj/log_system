package com.nari.ruilog.search.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.nari.ruilog.common.web.BizException;

class SearchCursorTest {

    @Test
    void capabilitiesFollowElasticsearchVersion() {
        assertThat(SearchCursor.capabilities("8.5.3")).isEqualTo(new SearchCursor.Capabilities(true, true));
        assertThat(SearchCursor.capabilities("7.17.24")).isEqualTo(new SearchCursor.Capabilities(true, true));
        assertThat(SearchCursor.capabilities("7.12.0")).isEqualTo(new SearchCursor.Capabilities(true, true));
        assertThat(SearchCursor.capabilities("7.10.2")).isEqualTo(new SearchCursor.Capabilities(true, false));
        assertThat(SearchCursor.capabilities("7.11.2")).isEqualTo(new SearchCursor.Capabilities(true, false));
        assertThat(SearchCursor.capabilities("7.9.3")).isEqualTo(new SearchCursor.Capabilities(false, false));
        assertThat(SearchCursor.capabilities("")).isEqualTo(new SearchCursor.Capabilities(true, true));
    }

    @Test
    void fingerprintIsStableAcrossMapOrderAndSensitiveToConditions() {
        Map<String, Object> filtersA = new LinkedHashMap<>();
        filtersA.put("level", "ERROR");
        filtersA.put("app", "order");
        Map<String, Object> filtersB = new LinkedHashMap<>();
        filtersB.put("app", "order");
        filtersB.put("level", "ERROR");
        String a = SearchCursor.fingerprint("t1", Map.of("from", "a"), filtersA, Map.of(), 20);
        String b = SearchCursor.fingerprint("t1", Map.of("from", "a"), filtersB, Map.of(), 20);
        String changed = SearchCursor.fingerprint("t1", Map.of("from", "b"), filtersB, Map.of(), 20);
        assertThat(a).isEqualTo(b);
        assertThat(a).isNotEqualTo(changed);
    }

    @Test
    void stateRoundTripsThroughToken() {
        SearchCursor.State state = new SearchCursor.State(
                "t1", "fp", "pit-1", List.of(12345L, 7), 3, 13412L, "eq", true, false);
        String token = SearchCursor.encode(state);
        SearchCursor.State decoded = SearchCursor.decode(token);
        assertThat(decoded.tenant()).isEqualTo("t1");
        assertThat(decoded.fingerprint()).isEqualTo("fp");
        assertThat(decoded.pitId()).isEqualTo("pit-1");
        assertThat(decoded.page()).isEqualTo(3);
        assertThat(decoded.total()).isEqualTo(13412L);
        assertThat(decoded.totalRelation()).isEqualTo("eq");
        assertThat(decoded.fulltext()).isTrue();
        assertThat(decoded.legacy()).isFalse();
        assertThat(decoded.after()).hasSize(2);
        assertThat(String.valueOf(decoded.after().get(0))).isEqualTo("12345");
        assertThat(String.valueOf(decoded.after().get(1))).isEqualTo("7");

        assertThatThrownBy(() -> SearchCursor.decode("not-a-valid-token"))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getStatus()).isEqualTo(400));
    }
}