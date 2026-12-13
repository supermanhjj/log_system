package com.nari.ruilog.ingest.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.nari.ruilog.common.config.RuntimeConfig;
import com.nari.ruilog.common.web.BizException;

/**
 * 接入背压单测：过载必须显式 429，而不是先回 200 再把延迟拖长。
 *
 * <p>阈值是静态配置，必须在类初始化前塞进 RuntimeConfig，所以用 @BeforeAll 先写快照。
 */
class BackpressureTest {

    @BeforeAll
    static void config() {
        // 并发 1、每秒 3 条：小到能在单测里稳定触发两个闸门
        RuntimeConfig.putAll(Map.of("INGEST_MAX_INFLIGHT", "1", "INGEST_MAX_EPS", "3"));
    }

    @Test
    @DisplayName("并发名额用尽后拒收 429，并给出 Retry-After")
    void rejectsWhenInflightExhausted() {
        Backpressure bp = new Backpressure();
        try (Backpressure.Permit ignored = bp.acquire(1)) {
            assertThatThrownBy(() -> bp.acquire(1))
                    .isInstanceOf(BizException.class)
                    .satisfies(ex -> {
                        BizException biz = (BizException) ex;
                        assertThat(biz.getStatus()).isEqualTo(429);
                        assertThat(biz.getRetryAfterSeconds()).isEqualTo(1);
                        assertThat(biz.getMessage()).contains("并发");
                    });
        }
        // 释放后应能继续受理
        try (Backpressure.Permit ignored = bp.acquire(1)) {
            assertThat(bp.health()).containsEntry("inflight", 1);
        }
        assertThat(bp.health()).containsEntry("inflight", 0);
        assertThat(((Number) bp.health().get("rejected")).intValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("1 秒窗口内超过条数上限后拒收，未超限时放行")
    void rejectsWhenRateExceeded() {
        // 固定时钟：避免测试执行跨过 1 秒窗口边界时重置计数，导致偶发不报错
        AtomicLong now = new AtomicLong(1_000_000L);
        Backpressure bp = new Backpressure(now::get);
        bp.acquire(2).close();
        bp.acquire(2).close();
        assertThatThrownBy(() -> bp.acquire(1))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getMessage()).contains("速率"));
    }

    @Test
    @DisplayName("健康快照暴露阈值与受理量，便于现场核对是否真在限流")
    void healthExposesLimits() {
        Backpressure bp = new Backpressure();
        bp.acquire(1).close();
        Map<String, Object> h = bp.health();
        assertThat(h).containsEntry("maxInflight", 1).containsEntry("maxEps", 3);
        assertThat(((Number) h.get("acceptedDocs")).intValue()).isEqualTo(1);
    }
}
