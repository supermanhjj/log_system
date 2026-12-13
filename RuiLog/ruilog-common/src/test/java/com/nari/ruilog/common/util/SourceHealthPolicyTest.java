package com.nari.ruilog.common.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 健康度共享口径单测。
 *
 * <p>锁住三件事：基线用「近 7 天同一小时」而不是全天均值；样本不足时宁可不判也不误报；
 * 静默、量比、无流量指标三类情况的状态标签优先级。
 */
class SourceHealthPolicyTest {

    @Test
    @DisplayName("同时段基线只统计有流量的天，缺数据的日子不把基线摊薄")
    void baselineIgnoresEmptyDays() {
        SourceHealthPolicy.Baseline b = SourceHealthPolicy.Baseline.of(new long[] {0, 0, 34, 62, 12, 3, 0});
        assertThat(b.days()).isEqualTo(4);
        assertThat(b.perHour()).isEqualTo(27.75);
    }

    @Test
    @DisplayName("同时段样本不足 3 天时降级为近 7 天日均，不让整页变成不判定")
    void baselineFallsBackWhenSampleShort() {
        long[] slots = new long[] {0, 0, 0, 0, 0, 133, 0};
        assertThat(SourceHealthPolicy.Baseline.of(slots).days()).isEqualTo(1);
        SourceHealthPolicy.Baseline b = SourceHealthPolicy.estimate(slots, 700);
        assertThat(b.mode()).isEqualTo("all_hours");
        assertThat(b.perHour()).isEqualTo(700 / 24.0);
        // 近 7 天也没有数据时保留同时段结果，健康度无从判断
        assertThat(SourceHealthPolicy.estimate(slots, 0).mode()).isEqualTo("slot");
        assertThat(SourceHealthPolicy.health(0,
                SourceHealthPolicy.estimate(new long[] {0, 0, 0, 0, 0, 0, 0}, 0))).isNull();
    }

    @Test
    @DisplayName("健康度 = 近 1 小时量 / 同时段基线，上限 100%")
    void healthRatio() {
        SourceHealthPolicy.Baseline b = SourceHealthPolicy.estimate(new long[] {20, 20, 20, 0, 0, 0, 0}, 480);
        assertThat(SourceHealthPolicy.health(20, b)).isEqualTo(100);
        assertThat(SourceHealthPolicy.health(10, b)).isEqualTo(50);
        assertThat(SourceHealthPolicy.health(40, b)).isEqualTo(100);
        assertThat(SourceHealthPolicy.health(0, b)).isZero();
    }

    @Test
    @DisplayName("静默优先：超过阈值直接判异常/告警，不再看量比")
    void silenceTakesPrecedence() {
        assertThat(SourceHealthPolicy.status(200, 100, 1_000, 5_000, 15, 120, false))
                .isEqualTo(SourceHealthPolicy.FAULT);
        assertThat(SourceHealthPolicy.status(60, 100, 1_000, 5_000, 15, 120, false))
                .isEqualTo(SourceHealthPolicy.ALARMING);
        assertThat(SourceHealthPolicy.status(5, 100, 1_000, 5_000, 15, 120, false))
                .isEqualTo(SourceHealthPolicy.RUNNING);
    }

    @Test
    @DisplayName("量比告警要满足：高频来源 + 健康度<70 + 近 24 小时持续走低")
    void volumeAlarmNeedsSustainedDrop() {
        // 高频、健康度 30%、近 24 小时远低于日均 → 告警
        assertThat(SourceHealthPolicy.status(1, 30, 1_000, 100, 15, 120, false))
                .isEqualTo(SourceHealthPolicy.ALARMING);
        // 单小时抖动，近 24 小时仍正常 → 不报
        assertThat(SourceHealthPolicy.status(1, 30, 1_000, 1_500, 15, 120, false))
                .isEqualTo(SourceHealthPolicy.RUNNING);
        // 低频来源不做量比
        assertThat(SourceHealthPolicy.status(1, 30, 100, 10, 15, 120, false))
                .isEqualTo(SourceHealthPolicy.RUNNING);
        // 基线不足（health=null）不判异常
        assertThat(SourceHealthPolicy.status(1, null, 1_000, 10, 15, 120, false))
                .isEqualTo(SourceHealthPolicy.RUNNING);
    }

    @Test
    @DisplayName("无流量指标来源只按静默判定，量比一律不报")
    void noTrafficIgnoresVolume() {
        assertThat(SourceHealthPolicy.status(1, null, 1_000, 0, 15, 120, true))
                .isEqualTo(SourceHealthPolicy.RUNNING);
        assertThat(SourceHealthPolicy.status(200, 0, 1_000, 0, 15, 120, true))
                .isEqualTo(SourceHealthPolicy.FAULT);
    }
}
