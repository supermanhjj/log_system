package com.nari.ruilog.ingest.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

class PipelineSourceProtectionTest {

    @Test
    void parserCannotOverwriteCollectorSourceOrApp() {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("source", "i6000-order");
        doc.put("app", "i6000-order");
        doc.put("attrs", new LinkedHashMap<>());

        Map<String, Object> mapped = new LinkedHashMap<>();
        mapped.put("source", "c.s.i.order.service.OrderService");
        mapped.put("app", "parsed-app");
        mapped.put("attrs.logger", "c.s.i.order.service.OrderService");

        Pipeline.applyMappedFields(doc, mapped);

        assertThat(doc.get("source")).isEqualTo("i6000-order");
        assertThat(doc.get("app")).isEqualTo("i6000-order");
        assertThat(((Map<?, ?>) doc.get("attrs")).get("logger"))
                .isEqualTo("c.s.i.order.service.OrderService");
    }

    @Test
    void parserCanFillBlankSource() {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("source", "");
        doc.put("attrs", new LinkedHashMap<>());

        Map<String, Object> mapped = new LinkedHashMap<>();
        mapped.put("source", "program-name");

        Pipeline.applyMappedFields(doc, mapped);

        assertThat(doc.get("source")).isEqualTo("program-name");
    }
}
