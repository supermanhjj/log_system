package com.nari.ruilog.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class LoginAttemptGuardTest {

    private static final LoginSecurityPolicy POLICY = new LoginSecurityPolicy(2, 60, 3, 30);

    @Test
    void accountLocksAfterConsecutiveFailuresAndExpires() {
        LoginAttemptGuard guard = new LoginAttemptGuard();
        long t0 = 1_000_000L;
        assertThat(guard.recordFailure("alice", "10.0.0.1", POLICY, t0)).isZero();
        assertThat(guard.recordFailure("alice", "10.0.0.1", POLICY, t0 + 1_000)).isEqualTo(60);
        assertThat(guard.retryAfterSeconds("alice", "10.0.0.2", POLICY, t0 + 2_000)).isEqualTo(59);

        // 锁定到期后重新允许校验
        assertThat(guard.retryAfterSeconds("alice", "10.0.0.2", POLICY, t0 + 61_000)).isZero();
        assertThat(guard.recordFailure("alice", "10.0.0.2", POLICY, t0 + 61_000)).isZero();
    }

    @Test
    void ipIsBlockedAfterWindowLimitAndResetAfterWindow() {
        LoginAttemptGuard guard = new LoginAttemptGuard();
        long t0 = 1_000_000L;
        guard.recordFailure("u1", "10.0.0.1", POLICY, t0);
        guard.recordFailure("u2", "10.0.0.1", POLICY, t0 + 1_000);
        assertThat(guard.recordFailure("u3", "10.0.0.1", POLICY, t0 + 2_000)).isEqualTo(28);
        assertThat(guard.retryAfterSeconds("u4", "10.0.0.1", POLICY, t0 + 3_000)).isEqualTo(27);
        assertThat(guard.retryAfterSeconds("u5", "10.0.0.1", POLICY, t0 + 31_000)).isZero();
    }

    @Test
    void successClearsAccountButKeepsIpFailureBudget() {
        LoginAttemptGuard guard = new LoginAttemptGuard();
        long t0 = 1_000_000L;
        guard.recordFailure("alice", "10.0.0.1", POLICY, t0);
        guard.recordSuccess("alice", "10.0.0.1");
        assertThat(guard.accountCacheSize()).isZero();
        assertThat(guard.ipCacheSize()).isEqualTo(1);

        // 账号计数已清零，alice 再失败一次不会锁定；但 IP 窗口仍累计为 2 次。
        assertThat(guard.recordFailure("alice", "10.0.0.1", POLICY, t0 + 1_000)).isZero();
        // 同一 IP 第三次失败触发上限（窗口 30 秒，已过 2 秒）。
        assertThat(guard.recordFailure("bob", "10.0.0.1", POLICY, t0 + 2_000)).isEqualTo(28);
    }

    @Test
    void cachesHaveBoundedCapacity() {
        LoginAttemptGuard guard = new LoginAttemptGuard(2, 2);
        long t0 = 1_000_000L;
        for (int i = 0; i < 5; i++) {
            guard.recordFailure("u" + i, "ip" + i, POLICY, t0 + i);
        }
        assertThat(guard.accountCacheSize()).isLessThanOrEqualTo(2);
        assertThat(guard.ipCacheSize()).isLessThanOrEqualTo(2);
    }
}