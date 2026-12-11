package com.nari.ruilog.common.util;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/** 数据库时间统一按东八区格式化，前端与导出直接用，口径与 Python 版 to_cst_str 一致。 */
public final class TimeFmt {

    private static final DateTimeFormatter CST =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

    private TimeFmt() {
    }

    public static String cst(OffsetDateTime value) {
        return value == null ? null : CST.format(value);
    }

    /**
     * 兼容 JDBC 可能返回的多种时间类型：timestamptz 取出来是 OffsetDateTime，
     * timestamp 取出来是 java.sql.Timestamp / LocalDateTime。统一按东八区格式化。
     */
    public static String cst(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof OffsetDateTime offset) {
            return CST.format(offset);
        }
        if (value instanceof java.sql.Timestamp ts) {
            return CST.format(ts.toInstant().atZone(ZoneId.of("Asia/Shanghai")));
        }
        if (value instanceof java.time.LocalDateTime local) {
            return local.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        }
        if (value instanceof java.time.LocalDate date) {
            return date.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
        }
        if (value instanceof java.util.Date date) {
            return CST.format(date.toInstant().atZone(ZoneId.of("Asia/Shanghai")));
        }
        return String.valueOf(value);
    }
}
