package com.nari.ruilog.search.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.nari.ruilog.common.web.BizException;

/** 检索分页边界：pageSize 上限、翻页窗口上限、越界给出 400 而不是把 ES 打 400。 */
class SearchLimitsTest {

    @Test
    void pageSizeIsClampedAndDefaulted() {
        assertThat(SearchLimits.pageSize(0)).isEqualTo(20);
        assertThat(SearchLimits.pageSize(-5)).isEqualTo(20);
        assertThat(SearchLimits.pageSize(20)).isEqualTo(20);
        assertThat(SearchLimits.pageSize(SearchLimits.MAX_PAGE_SIZE + 1))
                .isEqualTo(SearchLimits.MAX_PAGE_SIZE);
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
        int lastOkPage = SearchLimits.MAX_WINDOW / size;
        long from = SearchLimits.from(lastOkPage, size);
        assertThat(from + size).isEqualTo(SearchLimits.MAX_WINDOW);
    }

    @Test
    void fromBeyondWindowIsRejected() {
        int size = 20;
        int tooFar = SearchLimits.MAX_WINDOW / size + 1;
        assertThatThrownBy(() -> SearchLimits.from(tooFar, size))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("翻页超出上限");
    }

    @Test
    void hugePageSizeDoesNotEscapeWindowCheck() {
        assertThatThrownBy(() -> SearchLimits.from(2, 100000))
                .isInstanceOf(BizException.class);
    }

    @Test
    void maxPageFollowsEffectivePageSize() {
        assertThat(SearchLimits.maxPage(20)).isEqualTo(SearchLimits.MAX_WINDOW / 20);
        assertThat(SearchLimits.maxPage(50)).isEqualTo(SearchLimits.MAX_WINDOW / 50);
        assertThat(SearchLimits.maxPage(100)).isEqualTo(SearchLimits.MAX_WINDOW / 100);
    }

    @Test
    void errorMessageDoesNotPointToIngestExport() {
        int tooFar = SearchLimits.maxPage(20) + 1;
        assertThatThrownBy(() -> SearchLimits.from(tooFar, 20))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("导出结果")
                .hasMessageNotContaining("/export");
    }
}
