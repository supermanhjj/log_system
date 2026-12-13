package com.nari.ruilog.ingest.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** Java 堆栈续行合并：采集端给栈帧补了兜底 INFO，也不能被拆成独立事件。 */
class LogSchemaContinuationTest {

    private static Map<String, Object> rec(String message, String level, String ts) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("src_file", "/var/log/containers/auth-service-abc_ruilog-java_auth.log");
        r.put("service", "auth-service");
        r.put("source", "auth-service");
        r.put("host", "auth-service-abc");
        r.put("tenant", "log-system");
        r.put("level", level);
        r.put("message", message);
        r.put("log", message);
        r.put("@timestamp", ts);
        return r;
    }

    @Test
    void stackFramesMergeIntoExceptionHead() {
        List<Map<String, Object>> records = new ArrayList<>();
        records.add(rec("java.lang.IllegalStateException: Nacos 配置读取失败", "INFO", "2026-12-13T13:01:09Z"));
        records.add(rec("\tat com.nari.ruilog.common.config.NacosConfigLoader.load(NacosConfigLoader.java:87)",
                "INFO", "2026-12-13T13:01:09Z"));
        records.add(rec("\tat java.base/java.net.http.HttpClientImpl.send(Unknown Source)",
                "INFO", "2026-12-13T13:01:09Z"));
        records.add(rec("Caused by: java.net.ConnectException: null", "INFO", "2026-12-13T13:01:09Z"));
        records.add(rec("... 26 common frames omitted", "INFO", "2026-12-13T13:01:09Z"));

        List<Map<String, Object>> merged = LogSchema.mergeContinuations(records);

        assertThat(merged).hasSize(1);
        Map<String, Object> doc = merged.get(0);
        assertThat(doc.get("level")).isEqualTo("ERROR");
        String text = String.valueOf(doc.get("message"));
        assertThat(text).contains("Nacos 配置读取失败").contains("NacosConfigLoader.load").contains("Caused by");
        assertThat(doc.get("continuation_merged")).isEqualTo(4);
    }

    @Test
    void ordinaryJsonLogsStaySeparate() {
        List<Map<String, Object>> records = new ArrayList<>();
        records.add(rec("{\"level\":\"INFO\",\"message\":\"配置已加载\"}", "INFO", "2026-12-13T13:01:09Z"));
        records.add(rec("{\"level\":\"INFO\",\"message\":\"开始处理请求\"}", "INFO", "2026-12-13T13:01:09Z"));

        assertThat(LogSchema.mergeContinuations(records)).hasSize(2);
    }
}
