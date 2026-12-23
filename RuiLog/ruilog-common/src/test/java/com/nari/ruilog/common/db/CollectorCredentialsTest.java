package com.nari.ruilog.common.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class CollectorCredentialsTest {

    @Test
    void retireAtControlsCredentialValidity() {
        Instant now = Instant.parse("2026-12-22T00:00:00Z");
        Map<String, Object> row = new LinkedHashMap<>();
        assertTrue(CollectorCredentials.isActive(row));

        row.put("retire_at", Timestamp.from(now.plusSeconds(60)));
        assertFalse(CollectorCredentials.isRetired(row, now));

        row.put("retire_at", Timestamp.from(now.minusSeconds(1)));
        assertTrue(CollectorCredentials.isRetired(row, now));
    }

    @Test
    void tenantAllowParsesJsonArray() {
        assertEquals(List.of("ruilog_test", "i6000"),
                CollectorCredentials.tenantAllow("[\"ruilog_test\",\"i6000\"]"));
        assertEquals(List.of("ruilog_test"), CollectorCredentials.tenantAllow(List.of("ruilog_test")));
        assertTrue(CollectorCredentials.tenantAllow(null).isEmpty());
    }
}