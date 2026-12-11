package com.nari.ruilog.ingest.util;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Date;

/**
 * 时间归一化：与 Python 版 to_iso_utc / to_local 逐条对齐。
 *
 * <p>接入侧要兼容各种来源的时间表达：ISO8601（Z / ±08:00 / ±0800）、
 * "YYYY-MM-DD HH:MM:SS"、epoch 秒 / 毫秒，统一归一成 ES date 能吃的 UTC ISO 毫秒。
 */
public final class Times {

    public static final ZoneId CST = ZoneId.of("Asia/Shanghai");

    private static final DateTimeFormatter ISO_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter LOCAL_SECONDS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final DateTimeFormatter[] OFFSET_FORMATS = {
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXX"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXX"),
    };
    private static final DateTimeFormatter[] NAIVE_FORMATS = {
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"),
    };

    private Times() {
    }

    public static long nowMs() {
        return System.currentTimeMillis();
    }

    /** 当前时刻的 UTC ISO 毫秒串（ES date 直接可用）。 */
    public static String isoUtcNow() {
        return ISO_MILLIS.format(Instant.now());
    }

    public static String isoUtc(Instant instant) {
        return ISO_MILLIS.format(instant);
    }

    /**
     * 来源时间 → UTC ISO8601；无法识别返回 null（调用方用采集时刻兜底）。
     *
     * <p>epoch 启发式与 Python 一致：&gt;1e12 视为毫秒，&gt;1e9 视为秒，小于 1e9 不认。
     */
    public static String toIsoUtc(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean) {
            return null;
        }
        if (value instanceof Number number) {
            double num = number.doubleValue();
            if (num > 1e12) {
                num /= 1000.0;
            }
            if (num > 1e9) {
                return isoUtc(Instant.ofEpochMilli((long) (num * 1000.0)));
            }
            return null;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return null;
        }
        if (isNumeric(text)) {
            try {
                return toIsoUtc(Double.parseDouble(text));
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        String normalized = text.endsWith("Z") ? text.substring(0, text.length() - 1) + "+0000" : text;
        for (DateTimeFormatter fmt : OFFSET_FORMATS) {
            try {
                return isoUtc(OffsetDateTime.parse(normalized, fmt).toInstant());
            } catch (DateTimeParseException ignored) {
                // 继续尝试下一种
            }
        }
        for (DateTimeFormatter fmt : NAIVE_FORMATS) {
            try {
                // 无时区信息按接入侧本地时区解释（部署在 Asia/Shanghai，与来源主机一致）
                LocalDateTime dt = LocalDateTime.parse(normalized, fmt);
                return isoUtc(dt.atZone(CST).toInstant());
            } catch (DateTimeParseException ignored) {
                // 继续尝试下一种
            }
        }
        try {
            return isoUtc(OffsetDateTime.parse(text).toInstant());
        } catch (DateTimeParseException ignored) {
            // 最后兜底：带空格的 ISO（2026-12-11 08:00:00+08:00）
        }
        try {
            return isoUtc(ZonedDateTime.parse(text).toInstant());
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    /** UTC / epoch-ms → 东八区 "YYYY-MM-DD HH:MM:SS"，用于接口展示。 */
    public static String toLocal(Object ts) {
        if (ts == null) {
            return null;
        }
        if (ts instanceof Number number) {
            return LOCAL_SECONDS.format(Instant.ofEpochMilli(number.longValue()).atZone(CST));
        }
        if (ts instanceof Instant instant) {
            return LOCAL_SECONDS.format(instant.atZone(CST));
        }
        if (ts instanceof OffsetDateTime odt) {
            return LOCAL_SECONDS.format(odt.atZoneSameInstant(CST));
        }
        if (ts instanceof java.sql.Timestamp stamp) {
            return LOCAL_SECONDS.format(stamp.toInstant().atZone(CST));
        }
        if (ts instanceof Date date) {
            return LOCAL_SECONDS.format(date.toInstant().atZone(CST));
        }
        if (ts instanceof LocalDateTime local) {
            return LOCAL_SECONDS.format(local.atZone(ZoneOffset.UTC));
        }
        String text = String.valueOf(ts);
        try {
            return LOCAL_SECONDS.format(OffsetDateTime.parse(text).atZoneSameInstant(CST));
        } catch (DateTimeParseException ignored) {
            // 不是带偏移的 ISO，继续尝试 naive
        }
        try {
            return LOCAL_SECONDS.format(LocalDateTime.parse(text, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    .atZone(ZoneOffset.UTC));
        } catch (DateTimeParseException ignored) {
            return text;
        }
    }

    /** 东八区当天零点（epoch 毫秒）。 */
    public static long todayStartMs() {
        return LocalDate.now(CST).atStartOfDay(CST).toInstant().toEpochMilli();
    }

    /** epoch 毫秒 → 东八区 LocalDateTime（入库用，不带时区）。 */
    public static LocalDateTime cstDateTime(long epochMs) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), CST);
    }

    public static boolean isNumeric(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        int dots = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '.') {
                dots++;
                if (dots > 1) {
                    return false;
                }
            } else if (!Character.isDigit(c)) {
                return false;
            }
        }
        return true;
    }
}
