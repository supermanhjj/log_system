package com.nari.ruilog.common.db;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * 采集器凭证有效期判断的公共口径。
 *
 * <p>{@code retire_at} 为空表示正常有效；非空表示重签后的旧凭证保留期，
 * 到期前仍允许采集端上报和心跳，到期后统一按无效处理。手动撤销仍然直接删除记录、立即失效。
 */
public final class CollectorCredentials {

    /** 重签凭证后旧凭证的默认过渡时间。 */
    public static final Duration ROTATION_GRACE = Duration.ofHours(24);
    /** 无时区时间统一按现场时区解析，避免容器默认 UTC 造成 8 小时偏差。 */
    private static final ZoneId CST = ZoneId.of("Asia/Shanghai");

    private CollectorCredentials() {
    }

    /** 台账记录是否已过过渡期（或无法解析有效期），过期记录不得再通过认证。 */
    public static boolean isRetired(Map<String, Object> row) {
        return isRetired(row, Instant.now());
    }

    public static boolean isRetired(Map<String, Object> row, Instant now) {
        if (row == null) {
            return true;
        }
        Object raw = row.get("retire_at");
        if (raw == null) {
            return false;
        }
        Instant retireAt = toInstant(raw);
        return retireAt == null || !retireAt.isAfter(now);
    }

    public static boolean isActive(Map<String, Object> row) {
        return !isRetired(row);
    }

    public static List<String> tenantAllow(Object raw) {
        List<String> allow = new ArrayList<>();
        if (raw == null) {
            return allow;
        }
        if (raw instanceof Iterable<?> it) {
            for (Object o : it) {
                if (o != null) {
                    allow.add(String.valueOf(o));
                }
            }
            return allow;
        }
        for (Object o : Jsonb.list(raw)) {
            if (o != null) {
                allow.add(String.valueOf(o));
            }
        }
        return allow;
    }

    private static Instant toInstant(Object value) {
        if (value instanceof Instant i) {
            return i;
        }
        if (value instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (value instanceof OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (value instanceof ZonedDateTime zdt) {
            return zdt.toInstant();
        }
        if (value instanceof LocalDateTime ldt) {
            return ldt.atZone(CST).toInstant();
        }
        if (value instanceof Date d) {
            return d.toInstant();
        }
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(s).toInstant();
        } catch (RuntimeException ignored) {
            // 继续尝试其他格式
        }
        try {
            return Instant.parse(s);
        } catch (RuntimeException ignored) {
            // 继续尝试其他格式
        }
        try {
            // 兼容 SQL/JSON 常见的「yyyy-MM-dd HH:mm:ss」与 ISO 的 T 分隔两种写法。
            return LocalDateTime.parse(s.replace(' ', 'T')).atZone(CST).toInstant();
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}