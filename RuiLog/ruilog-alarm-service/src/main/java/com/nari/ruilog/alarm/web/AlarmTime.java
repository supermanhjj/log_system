package com.nari.ruilog.alarm.web;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/**
 * 时间口径统一：库里存 UTC，接口一律输出东八区墙钟时间。
 *
 * <p>前端"持续时长"要靠 firstSeenTs 自己算，所以这里同时提供字符串与 epoch 毫秒两种形态。
 */
final class AlarmTime {

    static final ZoneId CST = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private AlarmTime() {
    }

    static Instant toInstant(Object ts) {
        if (ts == null) {
            return null;
        }
        if (ts instanceof Timestamp ts2) {
            return ts2.toInstant();
        }
        if (ts instanceof java.util.Date d) {
            return d.toInstant();
        }
        if (ts instanceof OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (ts instanceof LocalDateTime ldt) {
            return ldt.atZone(CST).toInstant();
        }
        if (ts instanceof Number n) {
            return Instant.ofEpochMilli(n.longValue());
        }
        String s = String.valueOf(ts).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(s.replace("Z", "+00:00")).toInstant();
        } catch (DateTimeParseException ex) {
            try {
                return Timestamp.valueOf(s).toInstant();
            } catch (IllegalArgumentException ex2) {
                return null;
            }
        }
    }

    /** 东八区 'YYYY-MM-DD HH:MM:SS'；无法解析时原样返回，避免把时间字段变成 null。 */
    static Object toLocal(Object ts) {
        Instant instant = toInstant(ts);
        if (instant == null) {
            return ts;
        }
        return LOCAL.format(instant.atZone(CST));
    }

    static Long toLocalMs(Object ts) {
        Instant instant = toInstant(ts);
        return instant == null ? null : instant.toEpochMilli();
    }

    static String localOfEpoch(long ms) {
        return LOCAL.format(Instant.ofEpochMilli(ms).atZone(CST));
    }

    /** 关联检索 PPL 的时间字面量：带 +08:00 偏移，页面看到的钟点与时间范围一致。 */
    static String isoLocal(long ms) {
        return OffsetDateTime.ofInstant(Instant.ofEpochMilli(ms), CST)
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx"));
    }
}
