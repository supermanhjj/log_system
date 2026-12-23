package com.nari.ruilog.search.web;

import com.nari.ruilog.common.config.Config;
import com.nari.ruilog.common.web.BizException;

/**
 * 检索分页边界：单页条数、翻页窗口统一在这里收敛，Controller 只做调用。
 *
 * <p>ES 默认 {@code from + size <= 10000}，超过直接 400；不设上限时一个大 pageSize
 * 就能把检索集群打满，因此把限制放在入口而不是交给 ES 报错。
 */
final class SearchLimits {

    static final int MAX_PAGE_SIZE = Math.max(1, Config.getInt("SEARCH_MAX_PAGE_SIZE", 200));
    static final int MAX_WINDOW = Math.max(MAX_PAGE_SIZE, Config.getInt("SEARCH_MAX_WINDOW", 10000));

    private SearchLimits() {
    }

    static int pageSize(int raw) {
        int size = raw <= 0 ? 20 : raw;
        return Math.min(MAX_PAGE_SIZE, size);
    }

    static int page(int raw) {
        return Math.max(1, raw);
    }

    /** 当前每页条数下允许在线浏览的最大页码（向下取整，最后一页必须完整落在窗口内）。 */
    static int maxPage(int pageSize) {
        int size = pageSize(pageSize);
        return Math.max(1, MAX_WINDOW / size);
    }

    /** 返回 from；超出可翻页窗口时抛 400，提示收窄条件或使用日志导出。 */
    static long from(int page, int pageSize) {
        long from = (long) (page(page) - 1) * pageSize(pageSize);
        if (from + pageSize > MAX_WINDOW) {
            throw BizException.badRequest("翻页超出上限：最多可在线浏览前 " + MAX_WINDOW
                    + " 条（当前每页 " + pageSize(pageSize) + " 条，最多 " + maxPage(pageSize)
                    + " 页）。请收窄时间范围或过滤条件，或使用“导出结果”导出全部命中");
        }
        return from;
    }
}
