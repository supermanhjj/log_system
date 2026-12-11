package com.nari.ruilog.common.web;

import java.util.List;

/**
 * 分页返回：字段与 Python 版保持一致（items / total），前端表格与分页组件直接可用。
 */
public record PageResult<T>(List<T> items, long total) {

    public static <T> PageResult<T> of(List<T> items, long total) {
        return new PageResult<>(items, total);
    }
}
