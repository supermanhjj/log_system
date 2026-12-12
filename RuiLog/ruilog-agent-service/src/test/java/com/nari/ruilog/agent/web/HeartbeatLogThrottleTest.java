package com.nari.ruilog.agent.web;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** 心跳日志限流判定：采集端心跳频繁，INFO 只按分钟放行。 */
class HeartbeatLogThrottleTest {

    @Test
    void firstHeartbeatAlwaysLogged() {
        assertTrue(AgentController.hbLogDue(1_000L, 0L, 60_000L));
    }

    @Test
    void withinIntervalSuppressed() {
        long now = 1_000_000L;
        assertFalse(AgentController.hbLogDue(now + 59_000L, now, 60_000L));
    }

    @Test
    void afterIntervalLogged() {
        long now = 1_000_000L;
        assertTrue(AgentController.hbLogDue(now + 60_000L, now, 60_000L));
        assertTrue(AgentController.hbLogDue(now + 61_000L, now, 60_000L));
    }

    @Test
    void zeroIntervalDisablesThrottle() {
        long now = 1_000_000L;
        assertTrue(AgentController.hbLogDue(now, now, 0L));
    }
}
