package com.nari.ruilog.ingest.index;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.nari.ruilog.ingest.util.Json;

/** 模板资源自检：避免打包后资源丢失或 mapping 退回动态类型。 */
class IndexManagerTemplateTest {

    @Test
    @DisplayName("模板包含 7/8 通用的 flattened，且时间字段是 date")
    void templateKeepsExpectedMapping() {
        Map<String, Object> body = new IndexManager().templateBody();
        Map<String, Object> template = Json.mapOf(body.get("template"));
        Map<String, Object> mappings = Json.mapOf(template.get("mappings"));
        Map<String, Object> properties = Json.mapOf(mappings.get("properties"));

        assertThat(Json.mapOf(properties.get("attrs"))).containsEntry("type", "flattened");
        assertThat(Json.mapOf(properties.get("@timestamp"))).containsEntry("type", "date");
        assertThat(Json.mapOf(properties.get("message"))).containsEntry("type", "text");
        assertThat(body).containsKey("index_patterns");
        assertThat(body).containsKey("priority");
    }
}
