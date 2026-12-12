package com.nari.ruilog.alarm.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 时间口径单测：平台健康事件表存的是 UTC naive，页面必须显示东八区。
 *
 * <p>线上真实故障：13:15 触发的事件在页面显示成 05:15、持续 32 分钟被算成 8 小时 15 分，
 * 根因就是把 timestamp without time zone 里的 UTC 值当成了本地时间。
 */
class AlarmTimeTest {

    @Test
    @DisplayName("UTC naive 的 Timestamp → 东八区显示，并在毫秒上等价于 UTC")
    void timestampUtcNaiveToLocal() {
        // 库里存的 2026-12-12 05:15:26 是 UTC，对应北京时间 13:15:26
        Timestamp ts = Timestamp.valueOf(LocalDateTime.of(2026, 12, 12, 5, 15, 26));
        assertThat(AlarmTime.toLocalUtcNaive(ts)).isEqualTo("2026-12-12 13:15:26");
        assertThat(AlarmTime.toLocalMsUtcNaive(ts))
                .isEqualTo(OffsetDateTime.of(2026, 12, 12, 5, 15, 26, 0, ZoneOffset.UTC).toInstant().toEpochMilli());
    }

    @Test
    @DisplayName("同一毫秒下，告警时长不再是 8 小时 15 分")
    void durationIsNotEightHoursOff() {
        Timestamp first = Timestamp.valueOf(LocalDateTime.of(2026, 12, 12, 5, 15, 26));
        long lastMs = OffsetDateTime.of(2026, 12, 12, 5, 47, 26, 0, ZoneOffset.UTC).toInstant().toEpochMilli();
        long durationSec = (lastMs - AlarmTime.toLocalMsUtcNaive(first)) / 1000;
        assertThat(durationSec).isEqualTo(32 * 60);
    }

    @Test
    @DisplayName("LocalDateTime 分支同样按 UTC 解释")
    void localDateTimeUtc() {
        LocalDateTime ldt = LocalDateTime.of(2026, 12, 12, 5, 15, 26);
        assertThat(AlarmTime.toLocalUtcNaive(ldt)).isEqualTo("2026-12-12 13:15:26");
    }

    @Test
    @DisplayName("带时区的时间（其余表的 now()）仍走原路径，不被二次偏移")
    void offsetDateTimeUnaffected() {
        OffsetDateTime odt = OffsetDateTime.of(2026, 12, 12, 13, 15, 26, 0, ZoneOffset.ofHours(8));
        assertThat(AlarmTime.toLocal(odt)).isEqualTo("2026-12-12 13:15:26");
        assertThat(AlarmTime.toLocalMs(odt))
                .isEqualTo(OffsetDateTime.of(2026, 12, 12, 5, 15, 26, 0, ZoneOffset.UTC).toInstant().toEpochMilli());
    }

    @Test
    @DisplayName("空值与非法字符串不抛异常")
    void nullAndGarbageAreSafe() {
        assertThat(AlarmTime.toLocalUtcNaive(null)).isNull();
        assertThat(AlarmTime.toLocalMsUtcNaive(null)).isNull();
        assertThat(AlarmTime.toLocal("not-a-time")).isEqualTo("not-a-time");
    }
}
