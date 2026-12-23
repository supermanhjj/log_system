package com.nari.ruilog.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

class JwtServiceTest {

    @Test
    void defaultSecretIsRejected() {
        assertThatThrownBy(() -> new JwtService("dev-only-not-secret", "HS256", 60, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET");
    }

    @Test
    void blankSecretIsRejected() {
        assertThatThrownBy(() -> new JwtService("  ", "HS256", 60, false))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void explicitDevSecretIsAllowedForLocalDemo() {
        JwtService jwt = new JwtService("dev-only-not-secret", "HS256", 60, true);
        assertThat(jwt.expireMinutes()).isEqualTo(60);
    }

    @Test
    void configuredSecretSignsAndParses() {
        JwtService jwt = new JwtService("unit-test-secret-please-change", "HS256", 60, false);
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("id", 7);
        user.put("account", "huangjinjin");
        user.put("name", "黄金金");
        user.put("role_key", "platform_admin");
        user.put("tenant_code", "i6000");
        user.put("token_version", 3L);

        Map<String, Object> claims = jwt.parse(String.valueOf(jwt.createToken(user).get("token")));
        assertThat(claims).containsEntry("sub", "7")
                .containsEntry("account", "huangjinjin")
                .containsEntry("tenant", "i6000")
                .containsEntry("ver", 3);
    }

    @Test
    void tokenWithoutVersionDefaultsToZero() {
        JwtService jwt = new JwtService("unit-test-secret-please-change", "HS256", 60, false);
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("id", 9);
        user.put("account", "legacy");
        user.put("name", "Legacy");
        user.put("role_key", "viewer");
        user.put("tenant_code", "i6000");

        Map<String, Object> claims = jwt.parse(String.valueOf(jwt.createToken(user).get("token")));
        assertThat(claims).containsEntry("ver", 0);
    }
}
