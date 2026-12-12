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

    /** 返回 from；超出可翻页窗口时抛 400，提示收窄条件或走导出。 */
    static long from(int page, int pageSize) {
        long from = (long) (page(page) - 1) * pageSize(pageSize);
        if (from + pageSize > MAX_WINDOW) {
            throw BizException.badRequest("翻页超出上限：最多可浏览前 " + MAX_WINDOW
                    + " 条（当前 from=" + from + "）。请用时间范围或过滤条件收窄结果，导出请用 /export");
        }
        return from;
    }
}
