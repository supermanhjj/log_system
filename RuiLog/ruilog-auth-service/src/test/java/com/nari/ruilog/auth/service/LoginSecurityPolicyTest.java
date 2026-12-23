package com.nari.ruilog.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

class LoginSecurityPolicyTest {

    @Test
    void defaultsWhenSettingsAreMissingOrInvalid() {
        LoginSecurityPolicy p = LoginSecurityPolicy.parse(Map.of(
                LoginSecurityPolicy.KEY_MAX_FAILURES, "abc",
                LoginSecurityPolicy.KEY_LOCK_SECONDS, "10",
                LoginSecurityPolicy.KEY_IP_MAX_FAILURES, "99999",
                LoginSecurityPolicy.KEY_IP_WINDOW_SECONDS, ""));
        assertThat(p.maxFailures()).isEqualTo(5);
        assertThat(p.lockSeconds()).isEqualTo(60);
        assertThat(p.ipMaxFailures()).isEqualTo(1000);
        assertThat(p.ipWindowSeconds()).isEqualTo(60);
    }

    @Test
    void parsesSystemSettingValues() {
        LoginSecurityPolicy p = LoginSecurityPolicy.parse(Map.of(
                LoginSecurityPolicy.KEY_MAX_FAILURES, "3",
                LoginSecurityPolicy.KEY_LOCK_SECONDS, "120",
                LoginSecurityPolicy.KEY_IP_MAX_FAILURES, "20",
                LoginSecurityPolicy.KEY_IP_WINDOW_SECONDS, "30"));
        assertThat(p).isEqualTo(new LoginSecurityPolicy(3, 120, 20, 30));
    }
}