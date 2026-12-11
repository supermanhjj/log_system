package com.nari.ruilog.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class NacosConfigLoaderTest {

    private static final String YAML = """
            common:
              DB_FLAVOR: gaussdb
              GAUSSDB_HOST: 10.74.122.16
              GAUSSDB_PORT: 8000
              SEARCH_SHARDS: 3
              SEARCH_INSECURE: false
              SEARCH_PASSWORD: ""
              MQ_TYPE: activemq
              ACTIVEMQ_PORT: "61613"
              INGEST_STORAGE_MODE: kafka
            services:
              ingest-service:
                INGEST_MAX_BATCH: 1000
              search-service:
                SEARCH_TIMEOUT: 30
              web:
                NGINX_RESOLVER: ""
            """;

    @Test
    void 合并时服务段覆盖公共段且值统一转成字符串() {
        Map<String, String> merged = NacosConfigLoader.merge(NacosConfigLoader.parseYaml(YAML), "ingest-service");

        assertThat(merged).containsEntry("GAUSSDB_HOST", "10.74.122.16");
        assertThat(merged).containsEntry("GAUSSDB_PORT", "8000");
        assertThat(merged).containsEntry("SEARCH_SHARDS", "3");
        // 布尔按 Python 版口径转小写字符串
        assertThat(merged).containsEntry("SEARCH_INSECURE", "false");
        // 空值保留空串，由读取方按缺省处理
        assertThat(merged).containsEntry("SEARCH_PASSWORD", "");
        // 服务段键追加进来
        assertThat(merged).containsEntry("INGEST_MAX_BATCH", "1000");
        // 别的服务的键不应混进来
        assertThat(merged).doesNotContainKey("SEARCH_TIMEOUT");
    }

    @Test
    void 服务段同名键覆盖公共段() {
        String yaml = """
                common:
                  INGEST_MAX_BATCH: 500
                services:
                  ingest-service:
                    INGEST_MAX_BATCH: 2000
                """;
        Map<String, String> merged = NacosConfigLoader.merge(NacosConfigLoader.parseYaml(yaml), "ingest-service");
        assertThat(merged).containsEntry("INGEST_MAX_BATCH", "2000");
    }

    @Test
    void 连接参数不允许被配置中心覆盖() {
        String yaml = """
                common:
                  NACOS_SERVER_ADDR: http://evil:8848
                  SERVICE_NAME: hijack
                  JWT_SECRET: from-nacos
                services:
                  auth-service: {}
                """;
        Map<String, String> merged = NacosConfigLoader.merge(NacosConfigLoader.parseYaml(yaml), "auth-service");
        assertThat(merged).doesNotContainKeys("NACOS_SERVER_ADDR", "SERVICE_NAME");
        assertThat(merged).containsEntry("JWT_SECRET", "from-nacos");
    }

    @Test
    void 缺common或services时给出可定位的报错() {
        assertThatThrownBy(() -> NacosConfigLoader.merge(NacosConfigLoader.parseYaml("common: {A: 1}"), "auth-service"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("common 和 services");

        assertThatThrownBy(() -> NacosConfigLoader.merge(
                NacosConfigLoader.parseYaml("common: {}\nservices:\n  auth-service:\n    DEEP: {a: 1}"), "auth-service"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("必须是标量");
    }

    @Test
    void 地址补协议与nacos上下文并支持多地址() {
        List<String> bases = NacosConfigLoader.bases("nacos-1:8848, https://nacos.example.com/nacos/,10.0.0.9:8848/nacos");
        assertThat(bases).containsExactly(
                "http://nacos-1:8848/nacos",
                "https://nacos.example.com/nacos",
                "http://10.0.0.9:8848/nacos");
    }

    @Test
    void 地址留空直接报错不静默降级() {
        assertThatThrownBy(() -> NacosConfigLoader.bases(" "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("NACOS_SERVER_ADDR");
    }
}
