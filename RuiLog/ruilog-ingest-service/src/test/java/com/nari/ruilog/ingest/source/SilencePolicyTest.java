package com.nari.ruilog.ingest.source;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 静默阈值口径单测。
 *
 * <p>覆盖现场真实遇到的两种误报：按需打日志的服务空转（十几分钟零日志）和
 * 低频来源按 15 分钟硬阈值判定。同时守住上限，避免把阈值放大到报警失去意义。
 */
class SilencePolicyTest {

    @Test
    @DisplayName("高频来源按配置下限判定：15 / 120 分钟")
    void highFrequencyKeepsFloor() {
        int[] t = SilencePolicy.thresholds(5_000, 15, 120);
        assertThat(t[0]).isEqualTo(15);
        assertThat(t[1]).isEqualTo(120);
    }

    @Test
    @DisplayName("50 条/天以下算低频，阈值按自身节奏放大")
    void lowFrequencyWidensWarn() {
        // 24 条/天 → 期望间隔 60 分钟 → 告警 180 分钟
        int[] t = SilencePolicy.thresholds(24, 15, 120);
        assertThat(SilencePolicy.lowFrequency(24)).isTrue();
        assertThat(t[0]).isEqualTo(180);
        assertThat(t[1]).isEqualTo(720);
    }

    @Test
    @DisplayName("极低频来源的告警阈值封顶 1440 分钟，异常封顶 4320 分钟")
    void capsForVeryLowVolume() {
        int[] t = SilencePolicy.thresholds(1, 15, 120);
        assertThat(t[0]).isEqualTo(1440);
        assertThat(t[1]).isEqualTo(4320);
    }

    @Test
    @DisplayName("异常阈值恒大于等于告警阈值的三倍")
    void offlineAlwaysThreeTimesWarn() {
        for (double daily : new double[] {0, 1, 5, 24, 49, 50, 300, 5000}) {
            int[] t = SilencePolicy.thresholds(daily, 15, 120);
            assertThat(t[1]).isGreaterThanOrEqualTo(t[0] * 3);
        }
    }

    @Test
    @DisplayName("日量为 0 或负数时不出现除零 / 负阈值")
    void zeroVolumeIsSafe() {
        int[] t = SilencePolicy.thresholds(0, 15, 120);
        assertThat(t[0]).isPositive();
        assertThat(t[1]).isGreaterThanOrEqualTo(t[0] * 3);
        int[] neg = SilencePolicy.thresholds(-10, 15, 120);
        assertThat(neg[0]).isEqualTo(t[0]);
    }
}
