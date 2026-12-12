package com.nari.ruilog.common.log;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * JSON 日志 encoder 单测：平台自身日志必须单行、字段固定，采集端不做文本解析。
 *
 * <p>历史问题：web 网关把 nginx access 日志逐条写进平台，一天几千条噪声。
 * 这里同时钉住内容口径（WARN → WARNING、MDC 埋点拍平）。
 */
class JsonLogEncoderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Map<String, Object> encode(Level level, String message, Map<String, String> mdc)
            throws Exception {
        LoggerContext ctx = new LoggerContext();
        LoggingEvent event = new LoggingEvent(
                "com.nari.Test", ctx.getLogger("com.nari.Test"), level, message, null, null);
        event.setMDCPropertyMap(new LinkedHashMap<>(mdc));
        JsonLogEncoder encoder = new JsonLogEncoder();
        byte[] bytes = encoder.encode(event);
        String line = new String(bytes, StandardCharsets.UTF_8).trim();
        assertThat(line).doesNotContain("\n");
        return MAPPER.readValue(line, Map.class);
    }

    @Test
    @DisplayName("输出单行 JSON，含 ts/level/service/host/logger/message")
    void baselineFields() throws Exception {
        Map<String, Object> out = encode(Level.INFO, "服务启动", Map.of());
        assertThat(out).containsKeys("ts", "level", "service", "host", "logger", "message");
        assertThat(out.get("message")).isEqualTo("服务启动");
        assertThat(out.get("logger")).isEqualTo("com.nari.Test");
    }

    @Test
    @DisplayName("WARN 归一为 WARNING，与 Python 版口径一致")
    void warnNormalized() throws Exception {
        assertThat(encode(Level.WARN, "w", Map.of()).get("level")).isEqualTo("WARNING");
        assertThat(encode(Level.ERROR, "e", Map.of()).get("level")).isEqualTo("ERROR");
    }

    @Test
    @DisplayName("MDC 埋点拍平到顶层（event/status/tenant_id 等）")
    void mdcFlattened() throws Exception {
        Map<String, Object> out = encode(Level.INFO, "服务心跳", Map.of(
                "event", "app.heartbeat", "status", "running", "tenant_id", "log-system"));
        assertThat(out.get("event")).isEqualTo("app.heartbeat");
        assertThat(out.get("status")).isEqualTo("running");
        assertThat(out.get("tenant_id")).isEqualTo("log-system");
    }
}
