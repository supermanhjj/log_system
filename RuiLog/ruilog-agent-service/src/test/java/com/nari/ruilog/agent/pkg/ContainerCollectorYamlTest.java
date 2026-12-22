package com.nari.ruilog.agent.pkg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** 容器采集端 YAML 生成：多应用展开、更新模式、心跳与命名统一。 */
class ContainerCollectorYamlTest {

    private static ContainerCollectorYaml.Params params() {
        ContainerCollectorYaml.Params p = new ContainerCollectorYaml.Params();
        p.tenant = "ruilog_test";
        p.tenantName = "测试系统";
        p.namespace = "ruilog-test-namespace";
        p.collectorName = "ruilog-test-namespace-collector";
        p.clusterId = "k8s-test";
        p.platformNamespace = "ruilog-managed";
        p.imageRepo = "ruilog-fluent-bit";
        p.imageVersion = "0.2.2";
        p.imageArch = "amd64";
        p.collectorKey = "rk_test_key";
        p.collectorCode = "agent-ruilog-test-namespace-collector-abc123";
        p.generatedAt = "2026-12-21 15:00:00";
        p.apps = new ArrayList<>(List.of(
                new ContainerCollectorYaml.App("app1", "app1", "ruilog-managed"),
                new ContainerCollectorYaml.App("app2", "app2", "none")));
        return p;
    }

    @Test
    void fullYamlCoversK8sObjectsAndMultipleApps() {
        String yaml = ContainerCollectorYaml.renderYaml(params());

        assertTrue(yaml.contains("kind: Secret"));
        assertTrue(yaml.contains("name: ruilog-test-namespace-collector-secret"));
        assertTrue(yaml.contains("collector-key: \"rk_test_key\""));
        assertTrue(yaml.contains("kind: ConfigMap"));
        assertTrue(yaml.contains("name: ruilog-test-namespace-collector-config"));
        assertTrue(yaml.contains("kind: DaemonSet"));
        assertTrue(yaml.contains("name: ruilog-test-namespace-collector\n"));
        assertFalse(yaml.contains("kind: Namespace"));

        // 两个应用各一组 INPUT/record_modifier；multiline 只在开启的应用出现
        assertEquals(2, count(yaml, "[INPUT]") - 1, "2 个 tail INPUT + 1 个 heartbeat INPUT");
        assertEquals(2, count(yaml, "Record            app "));
        assertEquals(1, count(yaml, "Name                  multiline"));
        assertTrue(yaml.contains("/var/log/containers/*_ruilog-test-namespace_app1-*.log"));
        assertTrue(yaml.contains("/var/log/containers/*_ruilog-test-namespace_app2-*.log"));
        assertTrue(yaml.contains("DB                /var/lib/ruilog/ruilog-test-namespace-app1.db"));
        assertTrue(yaml.contains("Tag               kube.ruilog-test-namespace.app2"));
        assertTrue(yaml.contains("multiline.parser      ruilog-managed"));
        assertTrue(yaml.contains("path: /var/lib/ruilog/ruilog-test-namespace"));
        // Fluent Bit 段头必须顶格：YAML 里只允许 ConfigMap block 的 4 空格缩进
        assertTrue(yaml.contains("\n    [SERVICE]\n"));
        assertTrue(yaml.contains("\n        Flush            1\n"));
        assertTrue(yaml.contains("\n        Daemon           off\n"));
        assertTrue(yaml.contains("\n    [INPUT]\n"));
        assertTrue(yaml.contains("\n    [FILTER]\n"));
        assertTrue(yaml.contains("\n    [OUTPUT]\n"));
        assertFalse(yaml.contains("\n        [INPUT]"));
        assertFalse(yaml.contains("ruilog-java"));
        assertFalse(yaml.contains("ruilog-go"));
        assertFalse(yaml.contains("ruilog-python"));
    }

    @Test
    void heartbeatAndAddressesUseRuntimeValues() {
        String yaml = ContainerCollectorYaml.renderYaml(params());

        assertTrue(yaml.contains(
                "Dummy        {\"hostname\":\"${NODE_NAME}\",\"tenant\":\"ruilog_test\","
                        + "\"version\":\"0.2.2\",\"os\":\"linux\",\"status\":\"online\"}"));
        assertTrue(yaml.contains("Host              ingest-service.ruilog-managed.svc.cluster.local"));
        assertTrue(yaml.contains("Host         agent-service.ruilog-managed.svc.cluster.local"));
        assertTrue(yaml.contains("image: \"ruilog-fluent-bit:0.2.2-amd64\""));
        assertTrue(yaml.contains("Record            cluster_id k8s-test"));
        assertTrue(yaml.contains("fieldPath: spec.nodeName"));
        assertTrue(yaml.contains("ruilog.io/credential-code: \"agent-ruilog-test-namespace-collector-abc123\""));
        assertTrue(yaml.contains("ruilog.io/credential-checksum:"));
    }

    @Test
    void updateModeOmitsSecretAndChecksumChangesWithConfig() {
        ContainerCollectorYaml.Params p = params();
        p.includeSecret = false;
        String update = ContainerCollectorYaml.renderYaml(p);
        assertFalse(update.contains("kind: Secret"));
        assertTrue(update.contains("kind: ConfigMap"));
        assertTrue(update.contains("kind: DaemonSet"));
        assertTrue(update.contains("secretKeyRef:"));
        assertTrue(update.contains("模式：更新配置"));
        assertTrue(update.contains("ruilog.io/config-checksum:"));

        p.collectorKey = ContainerCollectorYaml.PLACEHOLDER_KEY;
        String reused = ContainerCollectorYaml.renderYaml(p);
        assertTrue(reused.contains("ruilog.io/credential-code:"));
        assertFalse(reused.contains("ruilog.io/credential-checksum:"));
        String first = checksumOf(ContainerCollectorYaml.renderYaml(p));
        p.apps.add(new ContainerCollectorYaml.App("app3", "app3", "ruilog-managed"));
        String second = checksumOf(ContainerCollectorYaml.renderYaml(p));
        assertNotEquals(first, second);
    }

    @Test
    void includeNamespaceIsOptionalAndMemoryScalesWithApps() {
        ContainerCollectorYaml.Params p = params();
        p.includeNamespace = true;
        String yaml = ContainerCollectorYaml.renderYaml(p);
        assertTrue(yaml.contains("kind: Namespace"));
        assertTrue(yaml.contains("name: ruilog-test-namespace\n---"));

        for (int i = 0; i < 20; i++) {
            p.apps.add(new ContainerCollectorYaml.App("app" + (i + 3), "app" + (i + 3), "none"));
        }
        String many = ContainerCollectorYaml.renderYaml(p);
        assertTrue(many.contains("limits: { cpu: 1000m, memory: 608Mi }"));
    }

    @Test
    void legacyMultilineValuesNormalizeToManaged() {
        assertEquals("ruilog-managed", ContainerCollectorYaml.normalizeMultiline(null));
        assertEquals("ruilog-managed", ContainerCollectorYaml.normalizeMultiline("ruilog-java"));
        assertEquals("ruilog-managed", ContainerCollectorYaml.normalizeMultiline("ruilog-go"));
        assertEquals("ruilog-managed", ContainerCollectorYaml.normalizeMultiline("ruilog-python"));
        assertEquals("ruilog-managed", ContainerCollectorYaml.normalizeMultiline("ruilog-managed"));
        assertEquals("none", ContainerCollectorYaml.normalizeMultiline("none"));
        assertEquals(null, ContainerCollectorYaml.normalizeMultiline("unknown"));
    }

    @Test
    void nameHelpersValidateK8sConstraints() {
        assertEquals("ruilog-test-namespace-collector",
                ContainerCollectorYaml.defaultCollectorName("ruilog-test-namespace"));
        assertTrue(ContainerCollectorYaml.defaultCollectorName("a".repeat(63)).length() <= 50);
        assertTrue(ContainerCollectorYaml.isValidCollectorName(
                ContainerCollectorYaml.defaultCollectorName("a".repeat(63))));
        assertTrue(ContainerCollectorYaml.isValidContainerName("app1"));
        assertFalse(ContainerCollectorYaml.isValidContainerName("App1"));
        assertFalse(ContainerCollectorYaml.isValidContainerName("app_1"));
        assertFalse(ContainerCollectorYaml.isValidAppName("app name"));
        assertEquals("amd64", ContainerCollectorYaml.normalizeArch("x86_64"));
        assertEquals("arm64", ContainerCollectorYaml.normalizeArch("aarch64"));
        assertEquals(null, ContainerCollectorYaml.normalizeArch("ppc64"));
    }

    @Test
    void invalidParamsRejected() {
        ContainerCollectorYaml.Params p = params();
        p.apps = new ArrayList<>();
        assertThrows(IllegalArgumentException.class, () -> ContainerCollectorYaml.renderYaml(p));
        ContainerCollectorYaml.Params q = params();
        q.namespace = "Bad_NS";
        assertThrows(IllegalArgumentException.class, () -> ContainerCollectorYaml.renderYaml(q));
    }

    private static int count(String text, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static String checksumOf(String yaml) {
        String key = "ruilog.io/config-checksum: \"";
        int idx = yaml.indexOf(key);
        assertTrue(idx >= 0);
        int start = idx + key.length();
        int end = yaml.indexOf('"', start);
        return yaml.substring(start, end);
    }
}