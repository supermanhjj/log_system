package com.nari.ruilog.search.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

class SearchRuntimePolicyTest {

    @Test
    void missingValuesUseDefaults() {
        SearchRuntimePolicy.Settings s = SearchRuntimePolicy.parse(Map.of());
        assertThat(s.maxConcurrent()).isEqualTo(16);
        assertThat(s.slowMs()).isEqualTo(3000);
        assertThat(s.maxPageSize()).isEqualTo(200);
        assertThat(s.maxWindow()).isEqualTo(10_000);
        assertThat(s.trackTotalHits()).isTrue();
        assertThat(s.cursorKeepalive()).isEqualTo("5m");
        assertThat(s.seekMaxBatches()).isEqualTo(40);
        assertThat(s.seekTimeoutMs()).isEqualTo(5000);
    }

    @Test
    void invalidAndOutOfRangeValuesAreClamped() {
        SearchRuntimePolicy.Settings s = SearchRuntimePolicy.parse(Map.of(
                SearchRuntimePolicy.KEY_MAX_CONCURRENT, "-1",
                SearchRuntimePolicy.KEY_SLOW_MS, "9999999",
                SearchRuntimePolicy.KEY_MAX_PAGE_SIZE, "5",
                SearchRuntimePolicy.KEY_MAX_WINDOW, "50",
                SearchRuntimePolicy.KEY_TRACK_TOTAL_HITS, "false",
                SearchRuntimePolicy.KEY_META_CACHE_SECONDS, "bad",
                SearchRuntimePolicy.KEY_CURSOR_SEEK_MAX_BATCHES, "999",
                SearchRuntimePolicy.KEY_CURSOR_SEEK_TIMEOUT_MS, "1"));
        assertThat(s.maxConcurrent()).isZero();
        assertThat(s.slowMs()).isEqualTo(600_000);
        assertThat(s.maxPageSize()).isEqualTo(20);
        assertThat(s.maxWindow()).isEqualTo(100);
        assertThat(s.trackTotalHits()).isFalse();
        assertThat(s.metaCacheSeconds()).isEqualTo(30);
        assertThat(s.seekMaxBatches()).isEqualTo(200);
        assertThat(s.seekTimeoutMs()).isEqualTo(500);
    }

    @Test
    void windowNeverSmallerThanPageSize() {
        SearchRuntimePolicy.Settings s = SearchRuntimePolicy.parse(Map.of(
                SearchRuntimePolicy.KEY_MAX_PAGE_SIZE, "500",
                SearchRuntimePolicy.KEY_MAX_WINDOW, "100"));
        assertThat(s.maxWindow()).isEqualTo(500);
    }
}