package com.nari.ruilog.search.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.nari.ruilog.common.web.BizException;

/** 检索分页边界：pageSize 上限、翻页窗口上限、越界给出 400 而不是把 ES 打 400。 */
class SearchLimitsTest {

    private static final SearchRuntimePolicy.Settings CFG = SearchRuntimePolicy.DEFAULTS;

    @Test
    void pageSizeIsClampedAndDefaulted() {
        assertThat(SearchLimits.pageSize(0, CFG)).isEqualTo(20);
        assertThat(SearchLimits.pageSize(-5, CFG)).isEqualTo(20);
        assertThat(SearchLimits.pageSize(20, CFG)).isEqualTo(20);
        assertThat(SearchLimits.pageSize(CFG.maxPageSize() + 1, CFG))
                .isEqualTo(CFG.maxPageSize());
    }

    @Test
    void pageStartsAtOne() {
        assertThat(SearchLimits.page(0)).isEqualTo(1);
        assertThat(SearchLimits.page(-3)).isEqualTo(1);
        assertThat(SearchLimits.page(7)).isEqualTo(7);
    }

    @Test
    void fromIsWithinWindowAtBoundary() {
        int size = 20;
        int lastOkPage = CFG.maxWindow() / size;
        long from = SearchLimits.from(lastOkPage, size, CFG);
        assertThat(from + size).isEqualTo(CFG.maxWindow());
    }

    @Test
    void fromBeyondWindowIsRejected() {
        int size = 20;
        int tooFar = CFG.maxWindow() / size + 1;
        assertThatThrownBy(() -> SearchLimits.from(tooFar, size, CFG))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("翻页超出上限");
    }

    @Test
    void hugePageSizeDoesNotEscapeWindowCheck() {
        int tooFarPage = CFG.maxWindow() / CFG.maxPageSize() + 1;
        assertThatThrownBy(() -> SearchLimits.from(tooFarPage, 100000, CFG))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("翻页超出上限");
    }

    @Test
    void maxPageFollowsEffectivePageSize() {
        assertThat(SearchLimits.maxPage(20, CFG)).isEqualTo(CFG.maxWindow() / 20);
        assertThat(SearchLimits.maxPage(50, CFG)).isEqualTo(CFG.maxWindow() / 50);
        assertThat(SearchLimits.maxPage(100, CFG)).isEqualTo(CFG.maxWindow() / 100);
    }

    @Test
    void errorMessageDoesNotPointToIngestExport() {
        int tooFar = SearchLimits.maxPage(20, CFG) + 1;
        assertThatThrownBy(() -> SearchLimits.from(tooFar, 20, CFG))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("导出结果")
                .hasMessageNotContaining("/export");
    }

    @Test
    void runtimeSettingsChangeLimitsWithoutRestart() {
        SearchRuntimePolicy.Settings custom = new SearchRuntimePolicy.Settings(
                8, 1000, 50, 500, false, 10, 2, 100, 5, 1000);
        assertThat(SearchLimits.pageSize(200, custom)).isEqualTo(50);
        assertThat(SearchLimits.maxPage(50, custom)).isEqualTo(10);
        assertThatThrownBy(() -> SearchLimits.from(11, 50, custom))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("最多可在线浏览前 500 条");
    }
}