package com.nari.ruilog.common.db;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 就绪判定：关键步骤失败要摘流，可选步骤失败只降级。 */
class BootstrapStateTest {

    @AfterEach
    void reset() {
        BootstrapState.reset();
    }

    @Test
    @DisplayName("服务自报硬失败 → serviceFailed，就绪探针应返回 503")
    void requiredFailureBlocksReadiness() {
        BootstrapState.markServiceFailed("system-service", "required",
                new IllegalStateException("create table failed"));
        assertThat(BootstrapState.serviceFailed()).isTrue();
        assertThat(BootstrapState.services()).containsKey("system-service");
        assertThat(BootstrapState.describe()).containsKey("services");
    }

    @Test
    @DisplayName("可选步骤失败 → 只记 degraded，不影响就绪")
    void optionalFailureIsDegradedOnly() {
        BootstrapState.markServiceOk("ingest-service");
        BootstrapState.degrade("ingest-service", "seedHosts", new IllegalStateException("demo rows"));
        assertThat(BootstrapState.serviceFailed()).isFalse();
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> row =
                (java.util.Map<String, Object>) BootstrapState.services().get("ingest-service");
        assertThat(row.get("state")).isEqualTo("ok");
        assertThat(String.valueOf(row.get("degraded"))).contains("seedHosts");
    }
}
