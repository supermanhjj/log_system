package com.nari.ruilog.ingest.mq;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** MQ 模式别名与死信能力的纯函数边界，不启动 broker。 */
class MqRouterDlqModeTest {

    @Test
    @DisplayName("mq 是 kafka 的兼容别名，不能再被当成 dual")
    void mqAliasMapsToOnlyMq() {
        assertThat(MqRouter.normalizeMode("mq")).isEqualTo("kafka");
        assertThat(MqRouter.normalizeMode("KAFKA")).isEqualTo("kafka");
        assertThat(MqRouter.normalizeMode("direct")).isEqualTo("direct");
        assertThat(MqRouter.normalizeMode("dual")).isEqualTo("dual");
        // 未知值按 dual 兜底，至少不会静默只写 ES
        assertThat(MqRouter.normalizeMode("unknown")).isEqualTo("dual");
        assertThat(MqRouter.normalizeMode(null)).isEqualTo("dual");
    }

    @Test
    @DisplayName("Kafka/ActiveMQ/RocketMQ 都有应用级死信能力")
    void allSupportedBackendsHaveDlq() {
        assertThat(MqRouter.dlqSupported("kafka")).isTrue();
        assertThat(MqRouter.dlqSupported("activemq")).isTrue();
        assertThat(MqRouter.dlqSupported("rocketmq")).isTrue();
        assertThat(MqRouter.dlqSupported("unknown")).isFalse();
    }
}
