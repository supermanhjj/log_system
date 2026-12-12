package com.nari.ruilog.system.monitor;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 自监测里「内置消费端 / 内置计算」的判定单测。
 *
 * <p>拆成两个 Deployment 后最容易错的两件事：把 consumer 的统计仍读接入实例（读成未启用），
 * 以及把解析管线判成「未启用」（其实它一直在接入实例里跑）。
 */
class MonitorItemsTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static JsonNode json(String s) throws Exception {
        return M.readTree(s);
    }

    @Test
    @DisplayName("独立消费实例：绿色并带上批量与回写数据")
    void consumerRunning() throws Exception {
        JsonNode p = json("""
                {"role":"consumer","mqConsumer":{"enabled":true,"consumed":120,"written":120,
                 "queues":0,"failed":0,"batch":500,"flushMs":200,"topic":"ruilog.logs.raw",
                 "group":"ruilog-ingest","lastError":null}}
                """);
        Map<String, Object> it = MonitorService.consumerItem(p, 8, true);
        assertThat(it.get("status")).isEqualTo("ok");
        assertThat((String) it.get("detail")).contains("已消费 120").contains("批量 500")
                .contains("200ms");
        assertThat(it.get("instance")).isEqualTo("ingest-consumer");
    }

    @Test
    @DisplayName("只探到接入实例：提示消费端未独立部署，而不是装作没这个组件")
    void consumerNotDeployed() throws Exception {
        JsonNode p = json("""
                {"role":"ingest","mqConsumer":{"enabled":false,"consumed":0,"written":0}}
                """);
        Map<String, Object> it = MonitorService.consumerItem(p, 5, false);
        assertThat(it.get("status")).isEqualTo("warn");
        assertThat((String) it.get("detail")).contains("ingest-consumer");
        assertThat(it.get("enabled")).isEqualTo(true);
    }

    @Test
    @DisplayName("消费实例在跑但没连上 MQ：给 warn 且说明原因")
    void consumerStartedWithoutMq() throws Exception {
        JsonNode p = json("""
                {"role":"consumer","mqConsumer":{"enabled":false}}
                """);
        Map<String, Object> it = MonitorService.consumerItem(p, 5, true);
        assertThat(it.get("status")).isEqualTo("warn");
        assertThat((String) it.get("detail")).contains("未连上 MQ");
    }

    @Test
    @DisplayName("解析管线在跑：绿色并显示规则与处理量")
    void computeActive() throws Exception {
        JsonNode p = json("""
                {"mode":"active","enabled":true,"rules":6,"processed":10229,"matched":9000,"errors":0}
                """);
        Map<String, Object> it = MonitorService.computeItem(p, 9);
        assertThat(it.get("status")).isEqualTo("ok");
        assertThat((String) it.get("detail")).contains("解析管线 active").contains("规则 6")
                .contains("累计处理 10229");
    }

    @Test
    @DisplayName("解析管线关闭：warn，不置灰隐藏")
    void computeOff() throws Exception {
        JsonNode p = json("""
                {"mode":"off","enabled":false,"rules":0,"processed":0,"errors":0}
                """);
        Map<String, Object> it = MonitorService.computeItem(p, 9);
        assertThat(it.get("status")).isEqualTo("warn");
        assertThat((String) it.get("detail")).contains("解析管线已关闭");
        assertThat(it.get("enabled")).isEqualTo(true);
    }
}
