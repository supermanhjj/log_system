package com.nari.ruilog.search.web;

import com.nari.ruilog.common.web.BizException;

/**
 * 检索分页边界：单页条数、翻页窗口统一在这里收敛，Controller 只做调用。
 *
 * <p>上限来自 {@link SearchRuntimePolicy}（系统设置 · 检索设置，热读取），
 * 不设置静态常量，避免调整窗口必须重启服务。
 */
final class SearchLimits {

    private SearchLimits() {
    }

    static int pageSize(int raw, SearchRuntimePolicy.Settings cfg) {
        int size = raw <= 0 ? 20 : raw;
        return Math.min(cfg.maxPageSize(), size);
    }

    static int page(int raw) {
        return Math.max(1, raw);
    }

    /** 当前每页条数下允许在线浏览的最大页码（向下取整，最后一页必须完整落在窗口内）。 */
    static int maxPage(int pageSize, SearchRuntimePolicy.Settings cfg) {
        int size = pageSize(pageSize, cfg);
        return Math.max(1, cfg.maxWindow() / size);
    }

    /** 返回 from；超出可翻页窗口时抛 400，提示收窄条件或使用日志导出。 */
    static long from(int page, int pageSize, SearchRuntimePolicy.Settings cfg) {
        int size = pageSize(pageSize, cfg);
        int window = cfg.maxWindow();
        long from = (long) (page(page) - 1) * size;
        if (from + size > window) {
            throw BizException.badRequest("翻页超出上限：最多可在线浏览前 " + window
                    + " 条（当前每页 " + size + " 条，最多 " + maxPage(size, cfg)
                    + " 页）。请收窄时间范围或过滤条件，或使用“导出结果”导出全部命中");
        }
        return from;
    }
}