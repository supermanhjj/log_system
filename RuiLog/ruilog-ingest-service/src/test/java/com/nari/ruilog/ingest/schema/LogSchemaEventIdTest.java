package com.nari.ruilog.ingest.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

class LogSchemaEventIdTest {

    private static Map<String, Object> doc(String message) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("source", "app");
        d.put("host", "node-1");
        d.put("@timestamp", "2026-12-13T10:00:00Z");
        d.put("message", message);
        d.put("raw", message);
        return d;
    }

    @Test
    void sameDocumentProducesSameId() {
        assertThat(LogSchema.eventId(doc("boom"), "i6000"))
                .isEqualTo(LogSchema.eventId(doc("boom"), "i6000"))
                .startsWith("evt-")
                .hasSize(44);
    }

    @Test
    void tenantAndMessageAffectId() {
        String base = LogSchema.eventId(doc("boom"), "i6000");
        assertThat(LogSchema.eventId(doc("boom"), "log-system")).isNotEqualTo(base);
        assertThat(LogSchema.eventId(doc("other"), "i6000")).isNotEqualTo(base);
    }
}
