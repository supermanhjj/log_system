package com.nari.ruilog.ingest.mq;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 消费端新增日志的触发边界：积压判定与慢写判定。 */
class MqConsumerSignalsTest {

    @Test
    @DisplayName("积压：连续满批达到阈值才提示，回到普通批次即清零")
    void lagThreshold() {
        assertThat(MqConsumer.lagSuspected(9)).isFalse();
        assertThat(MqConsumer.lagSuspected(10)).isTrue();
        assertThat(MqConsumer.lagSuspected(0)).isFalse();
    }

    @Test
    @DisplayName("慢写：耗时达到阈值才打日志，正常批量不刷屏")
    void slowWriteThreshold() {
        assertThat(MqConsumer.slowWrite(999)).isFalse();
        assertThat(MqConsumer.slowWrite(1000)).isTrue();
        assertThat(MqConsumer.slowWrite(50)).isFalse();
    }
}
