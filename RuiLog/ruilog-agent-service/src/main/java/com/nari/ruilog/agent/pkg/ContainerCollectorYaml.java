package com.nari.ruilog.agent.pkg;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 集群内容器采集端 YAML 生成器。
 *
 * <p>由平台按租户、命名空间、应用清单一次性渲染完整的 Namespace（可选）/Secret/ConfigMap/
 * DaemonSet，下载后可以直接 kubectl apply。与旧版只输出 fluent-bit.conf/parsers.conf 的
 * 容器接入包不同，这里不包含任何需要现场替换的占位符（凭证未签发时明确使用
 * REPLACE_ME_WITH_COLLECTOR_KEY）。
 *
 * <p>现场约束：
 * 1. 一个命名空间一个采集端，DaemonSet 内按应用展开多组 INPUT/FILTER，共用一套
 *    Secret、OUTPUT 和心跳；
 * 2. 多行解析器统一使用 ruilog-managed，不再暴露实现语言相关名称；
 * 3. 心跳 hostname 使用 ${NODE_NAME}，DaemonSet 每个节点在 Agent 管理里独立显示；
 * 4. DaemonSet Pod 模板写入配置校验注解，新增/修改应用后 apply 会自动滚动重启。
 */
public final class ContainerCollectorYaml {

    public static final String PARSER_NAME = "ruilog-managed";
    public static final String PLACEHOLDER_KEY = "REPLACE_ME_WITH_COLLECTOR_KEY";
    public static final List<String> MULTILINE_OPTIONS = List.of(PARSER_NAME, "none");

    private static final Pattern DNS_LABEL = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$");
    private static final Pattern TOKEN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
    private static final Pattern IMAGE_REPO = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:/-]{0,191}$");
    private static final Pattern IMAGE_VERSION = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
    private static final Set<String> LEGACY_MULTILINE = Set.of(
            PARSER_NAME, "ruilog-java", "ruilog-go", "ruilog-python");

    private static final String PARSERS_MANAGED = """
            # =============================================================================
            # 瑞行·日志 容器采集 parser 集（由平台随配置下发）
            # CRI 格式：time stream logtag log；多行分帧在 CRI 拆包之后进行。
            # =============================================================================
            [PARSER]
                Name        cri
                Format      regex
                Regex       ^(?<time>[^ ]+) (?<stream>stdout|stderr) (?<logtag>[^ ]*) (?<log>.*)$
                Time_Key    time
                Time_Format %Y-%m-%dT%H:%M:%S.%L%z

            [MULTILINE_PARSER]
                Name          ruilog-managed
                Type          regex
                Key_Content   log
                Flush_Timeout 2000
                Rule          "start_state"  "/^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}/"  "cont"
                Rule          "cont"         "/^\\s+at .*/"        "cont"
                Rule          "cont"         "/^\\s*Caused by:.*/"  "cont"
                Rule          "cont"         "/^\\s*\\.\\.\\. .*/"    "cont"
                Rule          "cont"         "/^[A-Za-z_$].*/"     "cont"
            """;

    private ContainerCollectorYaml() {
    }

    public static final class App {
        public String containerName;
        public String appName;
        public String multiline = PARSER_NAME;

        public App() {
        }

        public App(String containerName, String appName, String multiline) {
            this.containerName = containerName;
            this.appName = appName;
            this.multiline = multiline;
        }
    }

    public static final class Params {
        public String tenant;
        public String tenantName = "";
        public String namespace;
        public String collectorName;
        public String clusterId = "default";
        public String platformNamespace = "ruilog-managed";
        public String imageRepo = "ruilog-fluent-bit";
        public String imageVersion = "0.2.2";
        public String imageArch = "amd64";
        public List<App> apps = new ArrayList<>();
        public String collectorKey = PLACEHOLDER_KEY;
        /** false 时只输出 ConfigMap + DaemonSet，沿用集群里已有的 Secret。 */
        public boolean includeSecret = true;
        public boolean includeNamespace = false;
        public String generatedAt = "";
        public String collectorCode = "";
        public boolean credentialReused = false;
        public List<String> warnings = new ArrayList<>();
    }

    public static String normalizeMultiline(String raw) {
        if (raw == null || raw.isBlank()) {
            return PARSER_NAME;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if ("none".equals(v) || "off".equals(v) || "false".equals(v)) {
            return "none";
        }
        return LEGACY_MULTILINE.contains(v) ? PARSER_NAME : null;
    }

    public static String normalizeArch(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty() || "amd64".equals(v) || "x86_64".equals(v) || "x86-64".equals(v)) {
            return "amd64";
        }
        if ("arm64".equals(v) || "aarch64".equals(v)) {
            return "arm64";
        }
        return null;
    }

    public static boolean isValidDnsLabel(String value) {
        return value != null && value.length() >= 1 && value.length() <= 63
                && DNS_LABEL.matcher(value).matches();
    }

    public static boolean isValidContainerName(String value) {
        return isValidDnsLabel(value);
    }

    public static boolean isValidCollectorName(String value) {
        return value != null && value.length() >= 1 && value.length() <= 50
                && DNS_LABEL.matcher(value).matches();
    }

    public static boolean isValidAppName(String value) {
        return value != null && TOKEN.matcher(value).matches();
    }

    public static boolean isValidClusterId(String value) {
        return value != null && TOKEN.matcher(value).matches();
    }

    public static boolean isValidImageRepo(String value) {
        return value != null && IMAGE_REPO.matcher(value).matches();
    }

    public static boolean isValidImageVersion(String value) {
        return value != null && IMAGE_VERSION.matcher(value).matches();
    }

    /** 默认采集端名称：<namespace>-collector，并截断到 K8s 名称长度上限内。 */
    public static String defaultCollectorName(String namespace) {
        String base = namespace == null ? "ruilog" : namespace.trim().toLowerCase(Locale.ROOT);
        base = base.replaceAll("[^a-z0-9-]", "-").replaceAll("-+", "-");
        base = trimEdges(base, '-');
        if (base.isEmpty()) {
            base = "ruilog";
        }
        int maxBase = 50 - "-collector".length();
        if (base.length() > maxBase) {
            base = trimEdges(base.substring(0, maxBase), '-');
        }
        if (base.isEmpty()) {
            base = "ruilog";
        }
        return base + "-collector";
    }

    public static String safeResourceName(String raw, String fallback) {
        String base = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        base = base.replaceAll("[^a-z0-9-]", "-").replaceAll("-+", "-");
        base = trimEdges(base, '-');
        if (base.length() > 50) {
            base = trimEdges(base.substring(0, 50), '-');
        }
        if (base.isEmpty()) {
            base = fallback;
        }
        return base;
    }

    public static String fileName(Params p) {
        return "ruilog-collector-" + safeFileName(p.collectorName) + ".yaml";
    }

    private static String safeFileName(String value) {
        StringBuilder sb = new StringBuilder();
        for (char c : (value == null ? "" : value).toCharArray()) {
            boolean keep = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_';
            sb.append(keep ? c : '-');
        }
        String out = sb.toString();
        while (!out.isEmpty() && "-._".indexOf(out.charAt(0)) >= 0) {
            out = out.substring(1);
        }
        while (!out.isEmpty() && "-._".indexOf(out.charAt(out.length() - 1)) >= 0) {
            out = out.substring(0, out.length() - 1);
        }
        if (out.length() > 60) {
            out = out.substring(0, 60);
        }
        return out.isEmpty() ? "collector" : out;
    }

    public static String renderYaml(Params p) {
        if (p == null || p.namespace == null || !isValidDnsLabel(p.namespace)) {
            throw new IllegalArgumentException("命名空间格式不正确");
        }
        if (p.collectorName == null || !isValidCollectorName(p.collectorName)) {
            throw new IllegalArgumentException("采集端名称格式不正确");
        }
        if (p.apps == null || p.apps.isEmpty()) {
            throw new IllegalArgumentException("至少需要配置一个应用");
        }
        String fluentConf = renderFluentConf(p);
        String checksum = checksum(fluentConf + "\n" + PARSERS_MANAGED);
        String secretName = p.collectorName + "-secret";
        String configName = p.collectorName + "-config";
        String image = p.imageRepo + ":" + p.imageVersion + "-" + p.imageArch;
        long limitMi = Math.max(512, 256L + p.apps.size() * 16L);

        List<String> lines = new ArrayList<>();
        lines.addAll(header(p, checksum, secretName));
        if (p.includeNamespace) {
            lines.add("apiVersion: v1");
            lines.add("kind: Namespace");
            lines.add("metadata:");
            lines.add("  name: " + p.namespace);
            lines.add("---");
        }
        if (p.includeSecret) {
            lines.add("apiVersion: v1");
            lines.add("kind: Secret");
            lines.add("metadata:");
            lines.add("  name: " + secretName);
            lines.add("  namespace: " + p.namespace);
            lines.add("type: Opaque");
            lines.add("stringData:");
            lines.add("  collector-key: " + yamlQuote(p.collectorKey == null ? "" : p.collectorKey));
            lines.add("---");
        }
        lines.add("apiVersion: v1");
        lines.add("kind: ConfigMap");
        lines.add("metadata:");
        lines.add("  name: " + configName);
        lines.add("  namespace: " + p.namespace);
        lines.add("data:");
        lines.add("  fluent-bit.conf: |");
        lines.addAll(indent(fluentConf, 4));
        lines.add("  parsers.conf: |");
        lines.addAll(indent(PARSERS_MANAGED, 4));
        lines.add("---");
        lines.add("apiVersion: apps/v1");
        lines.add("kind: DaemonSet");
        lines.add("metadata:");
        lines.add("  name: " + p.collectorName);
        lines.add("  namespace: " + p.namespace);
        lines.add("  labels:");
        lines.add("    app: " + p.collectorName);
        lines.add("spec:");
        lines.add("  selector:");
        lines.add("    matchLabels:");
        lines.add("      app: " + p.collectorName);
        lines.add("  template:");
        lines.add("    metadata:");
        lines.add("      labels:");
        lines.add("        app: " + p.collectorName);
        lines.add("      annotations:");
        lines.add("        ruilog.io/config-version: " + yamlQuote(p.imageVersion));
        lines.add("        ruilog.io/config-checksum: " + yamlQuote(checksum));
        if (p.collectorCode != null && !p.collectorCode.isBlank()) {
            lines.add("        ruilog.io/credential-code: " + yamlQuote(p.collectorCode));
        }
        if (p.collectorKey != null && !p.collectorKey.isBlank()
                && !PLACEHOLDER_KEY.equals(p.collectorKey)) {
            // 凭证明文变了也要让 DaemonSet Pod 模板变化，apply 后自动滚动重启读取新 Secret
            lines.add("        ruilog.io/credential-checksum: " + yamlQuote(checksum("key:" + p.collectorKey)));
        }
        lines.add("    spec:");
        lines.add("      terminationGracePeriodSeconds: 30");
        lines.add("      tolerations:");
        lines.add("        - operator: Exists");
        lines.add("      containers:");
        lines.add("        - name: fluent-bit");
        lines.add("          image: " + yamlQuote(image));
        lines.add("          imagePullPolicy: IfNotPresent");
        lines.add("          env:");
        lines.add("            - name: COLLECTOR_KEY");
        lines.add("              valueFrom:");
        lines.add("                secretKeyRef:");
        lines.add("                  name: " + secretName);
        lines.add("                  key: collector-key");
        lines.add("            - name: NODE_NAME");
        lines.add("              valueFrom:");
        lines.add("                fieldRef:");
        lines.add("                  fieldPath: spec.nodeName");
        lines.add("          resources:");
        lines.add("            requests: { cpu: 100m, memory: 128Mi }");
        lines.add("            limits: { cpu: 1000m, memory: " + limitMi + "Mi }");
        lines.add("          volumeMounts:");
        lines.add("            - name: varlog");
        lines.add("              mountPath: /var/log");
        lines.add("              readOnly: true");
        lines.add("            - name: db");
        lines.add("              mountPath: /var/lib/ruilog");
        lines.add("            - name: config");
        lines.add("              mountPath: /fluent-bit/etc");
        lines.add("      volumes:");
        lines.add("        - name: varlog");
        lines.add("          hostPath:");
        lines.add("            path: /var/log");
        lines.add("            type: Directory");
        lines.add("        - name: db");
        lines.add("          hostPath:");
        lines.add("            path: /var/lib/ruilog/" + p.namespace);
        lines.add("            type: DirectoryOrCreate");
        lines.add("        - name: config");
        lines.add("          configMap:");
        lines.add("            name: " + configName);
        return String.join("\n", lines) + "\n";
    }

    private static List<String> header(Params p, String checksum, String secretName) {
        List<String> lines = new ArrayList<>();
        lines.add("# =============================================================================");
        lines.add("# 瑞行·日志 容器采集端部署清单（由平台按配置生成）");
        lines.add("# 租户：" + comment(p.tenant) + (p.tenantName != null && !p.tenantName.isBlank()
                ? "（" + comment(p.tenantName) + "）" : ""));
        lines.add("# 命名空间：" + comment(p.namespace));
        lines.add("# 采集端：" + comment(p.collectorName));
        lines.add("# 集群标识：" + comment(p.clusterId));
        lines.add("# 镜像：" + comment(p.imageRepo + ":" + p.imageVersion + "-" + p.imageArch));
        lines.add("# 配置版本：" + comment(p.imageVersion) + "    配置校验：" + checksum);
        lines.add("# 生成时间：" + comment(p.generatedAt));
        lines.add("# 采集应用：");
        for (App app : p.apps) {
            lines.add("#   - 容器 " + comment(app.containerName)
                    + "  ->  应用 " + comment(app.appName)
                    + "，多行合并 " + comment(app.multiline));
        }
        lines.add("#");
        lines.add("# 使用方式：kubectl apply -f " + comment(fileName(p)));
        lines.add("# 说明：不需要手工修改本文件；调整应用、镜像或凭证请在平台重新生成。");
        if (p.includeSecret) {
            lines.add("# 模式：完整配置（包含 Secret " + comment(secretName)
                    + "，凭证明文随本文件下发，请妥善保管）。");
        } else {
            lines.add("# 模式：更新配置（不包含 Secret，沿用集群内已有 " + comment(secretName) + "）。");
        }
        if (p.collectorCode != null && !p.collectorCode.isBlank()) {
            lines.add("# 凭证编号：" + comment(p.collectorCode));
        }
        if (p.warnings != null) {
            for (String w : p.warnings) {
                lines.add("# 提示：" + comment(w));
            }
        }
        lines.add("# =============================================================================");
        return lines;
    }

    private static String renderFluentConf(Params p) {
        List<String> lines = new ArrayList<>();
        lines.add("[SERVICE]");
        lines.add("        Flush            1");
        lines.add("        Daemon           off");
        lines.add("        Log_Level        info");
        lines.add("        Parsers_File     /fluent-bit/etc/parsers.conf");
        lines.add("        HTTP_Server      On");
        lines.add("        HTTP_Listen      0.0.0.0");
        lines.add("        HTTP_Port        2020");
        lines.add("        storage.path     /var/lib/ruilog/buffer/");
        lines.add("        storage.sync     normal");
        lines.add("        storage.max_chunks_up 128");
        for (App app : p.apps) {
            String tag = "kube." + p.namespace + "." + app.containerName;
            String path = "/var/log/containers/*_" + p.namespace + "_" + app.containerName + "-*.log";
            String db = "/var/lib/ruilog/" + p.namespace + "-" + app.containerName + ".db";
            String appName = app.appName == null || app.appName.isBlank() ? app.containerName : app.appName;
            String multiline = normalizeMultiline(app.multiline);
            if (multiline == null) {
                multiline = PARSER_NAME;
            }
            lines.add("");
            lines.add("    # ---------------------------------------------------------------------");
            lines.add("    # 应用日志：容器 " + app.containerName + "（应用 " + appName + "）");
            lines.add("    # ---------------------------------------------------------------------");
            lines.add("    [INPUT]");
            lines.add("        Name              tail");
            lines.add("        Path              " + path);
            lines.add("        Parser            cri");
            lines.add("        Tag               " + tag);
            lines.add("        Path_Key          src_file");
            lines.add("        DB                " + db);
            lines.add("        Refresh_Interval  5");
            lines.add("        Mem_Buf_Limit     16MB");
            lines.add("        Skip_Long_Lines   On");
            lines.add("        storage.type      filesystem");
            if (!"none".equals(multiline)) {
                lines.add("");
                lines.add("    [FILTER]");
                lines.add("        Name                  multiline");
                lines.add("        Match                 " + tag);
                lines.add("        Buffer                On");
                lines.add("        multiline.key_content log");
                lines.add("        multiline.parser      " + PARSER_NAME);
            }
            lines.add("");
            lines.add("    [FILTER]");
            lines.add("        Name              record_modifier");
            lines.add("        Match             " + tag);
            lines.add("        Record            log_class business");
            lines.add("        Record            source_type app");
            lines.add("        Record            app " + appName);
            lines.add("        Record            host ${NODE_NAME}");
            lines.add("        Record            cluster_id " + p.clusterId);
        }
        lines.add("");
        lines.add("    # ---------------------------------------------------------------------");
        lines.add("    # 统一上报到平台接入网关（同集群跨命名空间，使用 Service 全名）");
        lines.add("    # ---------------------------------------------------------------------");
        lines.add("    [OUTPUT]");
        lines.add("        Name              http");
        lines.add("        Match             kube.*");
        lines.add("        Host              " + serviceHost("ingest-service", p.platformNamespace));
        lines.add("        Port              8000");
        lines.add("        URI               /ingest/collector");
        lines.add("        Format            json");
        lines.add("        Header            Content-Type application/json");
        lines.add("        Header            X-Collector-Key ${COLLECTOR_KEY}");
        lines.add("        Retry_Limit       False");
        lines.add("");
        lines.add("    # ---------------------------------------------------------------------");
        lines.add("    # 采集器心跳：Agent 管理页据此显示在线（30 秒一次）");
        lines.add("    # ---------------------------------------------------------------------");
        lines.add("    [INPUT]");
        lines.add("        Name         dummy");
        lines.add("        Tag          agent.heartbeat");
        lines.add("        Dummy        {\"hostname\":\"${NODE_NAME}\",\"tenant\":\"" + p.tenant
                + "\",\"version\":\"" + p.imageVersion + "\",\"os\":\"linux\",\"status\":\"online\"}");
        lines.add("        Interval_Sec 30");
        lines.add("");
        lines.add("    [OUTPUT]");
        lines.add("        Name         http");
        lines.add("        Match        agent.heartbeat");
        lines.add("        Host         " + serviceHost("agent-service", p.platformNamespace));
        lines.add("        Port         8000");
        lines.add("        URI          /heartbeat");
        lines.add("        Format       json");
        lines.add("        Header       Content-Type application/json");
        lines.add("        Header       X-Collector-Key ${COLLECTOR_KEY}");
        lines.add("        Retry_Limit  False");
        // Fluent Bit 经典配置要求 [SECTION] 段头必须顶格：这里统一去掉 4 个空格，
        // 段头/注释变成 0 缩进、配置项变成 4 空格；YAML block scalar 再整体加 4 空格。
        List<String> normalized = new ArrayList<>();
        for (String line : lines) {
            normalized.add(line.startsWith("    ") ? line.substring(4) : line);
        }
        return String.join("\n", normalized) + "\n";
    }

    private static String serviceHost(String service, String namespace) {
        return service + "." + namespace + ".svc.cluster.local";
    }

    private static String checksum(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private static List<String> indent(String text, int spaces) {
        String pad = " ".repeat(spaces);
        List<String> out = new ArrayList<>();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i == lines.length - 1 && lines[i].isEmpty()) {
                break;
            }
            out.add(lines[i].isEmpty() ? "" : pad + lines[i]);
        }
        return out;
    }

    private static String yamlQuote(String value) {
        String v = value == null ? "" : value;
        return "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "").replace("\n", "\\n") + "\"";
    }

    private static String comment(String value) {
        return value == null ? "" : value.replace("\r", " ").replace("\n", " ");
    }

    private static String trimEdges(String s, char c) {
        int start = 0;
        int end = s.length();
        while (start < end && s.charAt(start) == c) {
            start++;
        }
        while (end > start && s.charAt(end - 1) == c) {
            end--;
        }
        return s.substring(start, end);
    }
}