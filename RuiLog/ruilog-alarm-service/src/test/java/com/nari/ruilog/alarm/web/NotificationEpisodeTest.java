package com.nari.ruilog.alarm.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** 站内信去重口径：一次持续告警只推一条，中断超过间隔后再次触发才推新的一条。 */
class NotificationEpisodeTest {

    private static final long GAP = 300_000L;

    @Test
    void continuousAlarmStaysInSameEpisode() {
        long now = 1_000_000L;
        assertThat(NotificationService.sameEpisode(now - 60_000L, now, GAP)).isTrue();
        assertThat(NotificationService.sameEpisode(now - GAP, now, GAP)).isTrue();
    }

    @Test
    void alarmAfterGapStartsNewEpisode() {
        long now = 1_000_000L;
        assertThat(NotificationService.sameEpisode(now - GAP - 1, now, GAP)).isFalse();
        assertThat(NotificationService.sameEpisode(0L, now, GAP)).isFalse();
    }

    @Test
    void missingEpisodeRecordCountsAsNew() {
        assertThat(NotificationService.sameEpisode(null, 1_000_000L, GAP)).isFalse();
    }
}
