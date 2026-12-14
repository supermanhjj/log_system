package com.nari.ruilog.system.monitor;

import com.nari.ruilog.common.config.Config;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nari.ruilog.common.util.TimeFmt;
import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.system.db.DbInitializer;
import com.nari.ruilog.system.search.EsClient;
import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;

/**
 * 自监测总览：组件健康、采集链路诊断、全链路拓扑。
 * 数据全部来自真实探活、PG 台账与 ES 聚合，不做前端假状态。
 */
@Service
public class MonitorService {

    private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
    public static final Map<String, String> STATUS_LABEL = Map.of(
            "ok", "正常", "warn", "警告", "fail", "异常", "unknown", "未知");

    private record ServiceDef(String key, String name, String group, String url,
                              String kind, boolean required) {
    }

    private static final List<ServiceDef> SERVICES = List.of(
            new ServiceDef("web", "Web 网关", "接入层", "http://web:80/", "nginx", true),
            new ServiceDef("auth", "认证服务", "接入层", "http://auth-service:8000/health", "service", true),
            new ServiceDef("system", "平台管理", "接入层", "http://system-service:8000/health", "service", true),
            new ServiceDef("ingest", "接入网关", "接入层", "http://ingest-service:8000/health", "service", true),
            new ServiceDef("agent", "Agent 管控", "接入层", "http://agent-service:8000/health", "service", true),
            new ServiceDef("search", "检索服务", "查询层", "http://search-service:8000/health", "service", true),
            new ServiceDef("dashboard", "看板服务", "查询层", "http://dashboard-service:8000/health", "service", true),
            new ServiceDef("alarm", "告警服务", "查询层", "http://alarm-service:8000/health", "service", true),
            new ServiceDef("ai", "智能服务", "查询层", "http://ai-service:8000/health", "service", false));

    private final JdbcTemplate jdbc;
    private final EsClient es;
    private final DbInitializer db;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    // 配置口径
    private final String mqType = envLower("MQ_TYPE");
    private final String rocketmqNamesrv = env("ROCKETMQ_NAMESRV", "");
    private final String kafkaBroker = env("KAFKA_BROKER", "kafka:9092");
    private final String activemqHost = env("ACTIVEMQ_HOST", "activemq");
    private final int activemqPort = Integer.parseInt(env("ACTIVEMQ_PORT", "61613"));
    private final String ingestMode = envDefault("INGEST_STORAGE_MODE", "direct").toLowerCase();
    private final String aggEngine = envDefault("AGG_ENGINE", "os").toLowerCase();
    private final String clickhouseHttpUrl = env("CLICKHOUSE_HTTP_URL", "http://clickhouse:8123");
    private final boolean chActive = "ch".equals(aggEngine) && !clickhouseHttpUrl.isEmpty();
    private final String redisHost = env("REDIS_HOST", "redis");
    private final int redisPort = Integer.parseInt(env("REDIS_PORT", "6379"));
    private final String flinkJobmanager = env("FLINK_JOBMANAGER", "");
    /** 消费端独立部署后的探活地址；老形态没有该 Service 时会回退问接入实例。 */
    private final String consumerUrl = env("INGEST_CONSUMER_URL", "http://ingest-consumer:8000");
    private final String dbFlavor = resolveDbFlavor();
    private final String dbLabel = labelForFlavor();

    public MonitorService(JdbcTemplate jdbc, EsClient es, DbInitializer db) {
        this.jdbc = jdbc;
        this.es = es;
        this.db = db;
    }

    // ------------------------------------------------------------------ 配置工具

    private static String env(String name, String def) {
        return Config.get(name, def);
    }

    private static String envLower(String name) {
        return env(name, "").toLowerCase();
    }

    private static String envDefault(String name, String def) {
        return Config.get(name, def);
    }

    private static String resolveDbFlavor() {
        String v = env("DB_DIALECT", "");
        if (v.isEmpty()) {
            v = env("DB_FLAVOR", "");
        }
        if (v.isEmpty()) {
            if (!env("MYSQL_HOST", "").isEmpty() || !env("POLARDB_MYSQL_HOST", "").isEmpty()) {
                v = "mysql";
            } else if (!env("POLARDB_HOST", "").isEmpty()) {
                v = "polardb";
            } else {
                v = "postgres";
            }
        }
        v = v.toLowerCase();
        if (v.equals("mariadb") || v.equals("polardb_mysql") || v.equals("polardb-mysql")) {
            return "mysql";
        }
        return v;
    }

    private String labelForFlavor() {
        if ("mysql".equals(dbFlavor)) {
            String vendor = env("DB_VENDOR", "").toLowerCase();
            return (vendor.equals("polardb") || vendor.equals("polardb_mysql")
                    || vendor.equals("polardb-mysql")) ? "PolarDB MySQL" : "MySQL";
        }
        return switch (dbFlavor) {
            case "polardb" -> "PolarDB";
            case "gaussdb" -> "GaussDB";
            case "postgres" -> "PostgreSQL";
            default -> "关系库";
        };
    }

    private String mqLabel() {
        return switch (mqType) {
            case "rocketmq" -> "RocketMQ";
            case "kafka" -> "Kafka";
            case "activemq" -> "ActiveMQ";
            default -> "消息队列";
        };
    }

    private boolean mqOnPath() {
        return ingestMode.equals("kafka") || ingestMode.equals("dual") || ingestMode.equals("mq");
    }

    // ------------------------------------------------------------------ 探活原子

    private Map<String, Object> httpJson(String url, Duration timeout) {
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(timeout).GET();
            String auth = es.authHeader();
            if (auth != null) {
                builder.header("Authorization", auth);
            }
            HttpResponse<String> resp = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            double latency = Math.round((System.nanoTime() - t0) / 1e5) / 10.0;
            Object payload;
            try {
                payload = mapper.readTree(resp.body());
            } catch (Exception ex) {
                payload = EsClient.truncate(resp.body(), 120);
            }
            out.put("ok", resp.statusCode() < 500);
            out.put("code", resp.statusCode());
            out.put("latencyMs", latency);
            out.put("payload", payload);
            out.put("error", null);
        } catch (Exception ex) {
            double latency = Math.round((System.nanoTime() - t0) / 1e5) / 10.0;
            out.put("ok", false);
            out.put("code", null);
            out.put("latencyMs", latency);
            out.put("payload", null);
            out.put("error", EsClient.truncate(ex.getClass().getSimpleName() + ": " + ex.getMessage(), 180));
        }
        return out;
    }

    private Map<String, Object> tcpCheck(String host, int port) {
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 2000);
            out.put("ok", true);
            out.put("latencyMs", Math.round((System.nanoTime() - t0) / 1e5) / 10.0);
            out.put("error", null);
        } catch (Exception ex) {
            out.put("ok", false);
            out.put("latencyMs", Math.round((System.nanoTime() - t0) / 1e5) / 10.0);
            out.put("error", EsClient.truncate(ex.getClass().getSimpleName() + ": " + ex.getMessage(), 180));
        }
        return out;
    }

    private static Map<String, Object> item(String key, String name, String group, String status,
                                           String detail, Object latency, String kind) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", key);
        m.put("name", name);
        m.put("group", group);
        m.put("status", status);
        m.put("statusText", STATUS_LABEL.getOrDefault(status, status));
        m.put("detail", detail);
        m.put("latencyMs", latency);
        m.put("kind", kind);
        m.put("reason", ("warn".equals(status) || "fail".equals(status)) ? detail : "");
        return m;
    }

    private static Map<String, Object> dataItem(String key, String name, String group, String status,
                                               String detail, Object latency, Map<String, Object> extra) {
        Map<String, Object> m = item(key, name, group, status, detail, latency, "data");
        if (extra != null) {
            m.putAll(extra);
            Object reason = extra.get("reason");
            if (reason != null) {
                m.put("reason", reason);
            }
        }
        return m;
    }

    // ------------------------------------------------------------------ 各类探针

    private Map<String, Object> serviceItem(ServiceDef def) {
        if ("system".equals(def.key())) {
            String err = db.error();
            return err != null
                    ? item(def.key(), def.name(), def.group(), "fail", "数据库初始化失败：" + err, 0, def.kind())
                    : item(def.key(), def.name(), def.group(), "ok", "平台管理服务运行中", 0, def.kind());
        }
        Map<String, Object> res = httpJson(def.url(), Duration.ofSeconds(2));
        String status;
        String detail;
        if (!Boolean.TRUE.equals(res.get("ok"))) {
            status = def.required() ? "fail" : "warn";
            detail = "探活失败：" + (res.get("error") != null ? res.get("error") : "HTTP " + res.get("code"));
        } else if (!Integer.valueOf(200).equals(res.get("code"))) {
            status = "warn";
            detail = "HTTP " + res.get("code");
        } else {
            JsonNode payload = res.get("payload") instanceof JsonNode n ? n : mapper.createObjectNode();
            status = "degraded".equals(payload.path("status").asText()) ? "warn" : "ok";
            detail = payload.hasNonNull("status") ? payload.path("status").asText() : "服务运行中";
            if (payload.hasNonNull("storageMode")) {
                detail += "；写入模式 " + payload.path("storageMode").asText();
            }
        }
        return item(def.key(), def.name(), def.group(), status, detail, res.get("latencyMs"), def.kind());
    }

    private Map<String, Object> checkPg() {
        long t0 = System.nanoTime();
        try {
            jdbc.queryForObject("SELECT 1", Integer.class);
            return dataItem("pg", dbLabel, "数据层", "ok", dbLabel + " 连接正常",
                    Math.round((System.nanoTime() - t0) / 1e5) / 10.0, Map.of("flavor", dbFlavor));
        } catch (Exception ex) {
            return dataItem("pg", dbLabel, "数据层", "fail",
                    "连接失败：" + EsClient.truncate(ex.getMessage(), 160),
                    Math.round((System.nanoTime() - t0) / 1e5) / 10.0, Map.of("flavor", dbFlavor));
        }
    }

    private Map<String, Object> checkEs() {
        Map<String, Object> res = httpJson(es.baseUrl() + "/_cluster/health", Duration.ofMillis(2500));
        if (!Boolean.TRUE.equals(res.get("ok"))) {
            String detail = "集群探活失败：" + (res.get("error") != null ? res.get("error") : res.get("code"));
            return dataItem("es", "Elasticsearch", "数据层", "fail", detail, res.get("latencyMs"),
                    Map.of("reason", detail));
        }
        JsonNode payload = res.get("payload") instanceof JsonNode n ? n : mapper.createObjectNode();
        String color = payload.path("status").asText("").toLowerCase();
        String status = switch (color) {
            case "green" -> "ok";
            case "red" -> "fail";
            default -> "warn";
        };
        int nodes = payload.path("number_of_nodes").asInt(0);
        int primaries = payload.path("active_primary_shards").asInt(0);
        int unassigned = payload.path("unassigned_shards").asInt(0);
        String reason = "";
        String detail;
        if ("warn".equals(status)) {
            Map<String, Object> shards = httpJson(es.baseUrl()
                    + "/_cat/shards?format=json&h=index,prirep,state,unassigned.reason",
                    Duration.ofMillis(2500));
            List<String> explain = new ArrayList<>();
            if (Boolean.TRUE.equals(shards.get("ok")) && shards.get("payload") instanceof JsonNode arr
                    && arr.isArray()) {
                Map<String, String> mapping = Map.of(
                        "CLUSTER_RECOVERED", "集群恢复后副本待重新分配",
                        "REPLICA_NOT_ASSIGNED", "副本没有可用节点承载",
                        "ALLOCATION_FAILED", "分片分配失败",
                        "NODE_LEFT", "节点离开导致副本待分配");
                for (JsonNode x : arr) {
                    if ("UNASSIGNED".equalsIgnoreCase(x.path("state").asText())
                            && x.hasNonNull("unassigned.reason")) {
                        String key = x.path("unassigned.reason").asText();
                        explain.add(mapping.getOrDefault(key, key));
                    }
                }
            }
            reason = unassigned > 0 ? unassigned + " 个副本分片未分配" : "存在副本分片未分配";
            if (!explain.isEmpty()) {
                reason += "（" + String.join("；", explain) + "）";
            }
            reason += "；当前仅 " + nodes + " 个节点，没有额外节点承载副本，主分片 " + primaries + " 个正常";
            detail = "集群 yellow，主分片 " + primaries + " 个正常，读写不受影响";
        } else if ("fail".equals(status)) {
            reason = "存在未分配的主分片，部分索引数据不完整";
            detail = "集群 red，节点 " + nodes + "，主分片 " + primaries + "，未分配分片 " + unassigned;
        } else {
            detail = "集群 green，节点 " + nodes + "，主分片 " + primaries;
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("reason", reason);
        extra.put("clusterStatus", color);
        extra.put("engine", "elasticsearch");
        return dataItem("es", "Elasticsearch", "数据层", status, detail, res.get("latencyMs"), extra);
    }

    private Map<String, Object> checkMq() {
        String label = mqLabel();
        if (!mqOnPath()) {
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("enabled", false);
            extra.put("standby", true);
            extra.put("deployed", false);
            extra.put("optional", true);
            extra.put("statusText", "未启用（直写）");
            Map<String, Object> m = dataItem("mq", label, "数据层", "unknown",
                    "未启用（当前直写不经 MQ）；可切换 " + label + " 缓冲", 0, extra);
            m.put("reason", "");
            return m;
        }
        switch (mqType) {
            case "rocketmq" -> {
                String[] parts = splitHostPort(rocketmqNamesrv, 9876);
                if (parts[0].isEmpty()) {
                    return dataItem("mq", "RocketMQ", "数据层", "warn",
                            "已选 RocketMQ，但未配置 ROCKETMQ_NAMESRV", 0, Map.of("enabled", false));
                }
                Map<String, Object> res = tcpCheck(parts[0], Integer.parseInt(parts[1]));
                return dataItem("mq", "RocketMQ", "数据层",
                        Boolean.TRUE.equals(res.get("ok")) ? "ok" : "fail",
                        rocketmqNamesrv + (Boolean.TRUE.equals(res.get("ok")) ? " 可达" : " 不可达"),
                        res.get("latencyMs"), Map.of("enabled", true));
            }
            case "kafka" -> {
                String[] parts = splitHostPort(kafkaBroker, 9092);
                Map<String, Object> res = tcpCheck(parts[0].isEmpty() ? "kafka" : parts[0],
                        Integer.parseInt(parts[1]));
                return dataItem("mq", "Kafka", "数据层",
                        Boolean.TRUE.equals(res.get("ok")) ? "ok" : "fail",
                        kafkaBroker + (Boolean.TRUE.equals(res.get("ok")) ? " 可达" : " 不可达"),
                        res.get("latencyMs"), Map.of("enabled", true));
            }
            case "activemq" -> {
                Map<String, Object> res = tcpCheck(activemqHost, activemqPort);
                String addr = activemqHost + ":" + activemqPort;
                return dataItem("mq", "ActiveMQ", "数据层",
                        Boolean.TRUE.equals(res.get("ok")) ? "ok" : "fail",
                        addr + "（STOMP） " + (Boolean.TRUE.equals(res.get("ok")) ? "可达" : "不可达"),
                        res.get("latencyMs"), Map.of("enabled", true));
            }
            default -> {
                return dataItem("mq", "消息队列", "数据层", "ok", "未启用（直写形态不经 MQ）", 0,
                        Map.of("enabled", false));
            }
        }
    }

    private static String[] splitHostPort(String address, int defaultPort) {
        if (address == null || address.isEmpty()) {
            return new String[]{"", String.valueOf(defaultPort)};
        }
        int idx = address.indexOf(':');
        if (idx < 0) {
            return new String[]{address, String.valueOf(defaultPort)};
        }
        return new String[]{address.substring(0, idx), address.substring(idx + 1)};
    }

    private Map<String, Object> checkCh() {
        Map<String, Object> res = httpJson(clickhouseHttpUrl + "/ping", Duration.ofSeconds(2));
        if (!chActive) {
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("enabled", false);
            extra.put("standby", true);
            extra.put("optional", true);
            if (!Boolean.TRUE.equals(res.get("ok"))) {
                extra.put("deployed", false);
                extra.put("statusText", "未部署（未启用）");
                Map<String, Object> m = dataItem("ch", "ClickHouse", "数据层", "unknown",
                        "未部署（AGG_ENGINE=" + aggEngine + "，聚合走 ES）", res.get("latencyMs"), extra);
                m.put("reason", "");
                return m;
            }
            extra.put("deployed", true);
            extra.put("statusText", "未启用（待机）");
            Map<String, Object> m = dataItem("ch", "ClickHouse", "数据层", "unknown",
                    "已部署，待机（AGG_ENGINE=" + aggEngine + "，聚合走 ES）", res.get("latencyMs"), extra);
            m.put("reason", "");
            return m;
        }
        if (!Boolean.TRUE.equals(res.get("ok"))) {
            return dataItem("ch", "ClickHouse", "数据层", "fail",
                    "探活失败：" + (res.get("error") != null ? res.get("error") : res.get("code")),
                    res.get("latencyMs"), null);
        }
        String body = String.valueOf(res.get("payload")).trim().toLowerCase();
        boolean ok = body.contains("ok") || Integer.valueOf(200).equals(res.get("code"));
        return dataItem("ch", "ClickHouse", "数据层", ok ? "ok" : "warn",
                ok ? "HTTP 探活正常" : "返回 " + res.get("payload"), res.get("latencyMs"), null);
    }

    private Map<String, Object> checkRedis() {
        Map<String, Object> res = tcpCheck(redisHost, redisPort);
        return dataItem("redis", "Redis", "数据层",
                Boolean.TRUE.equals(res.get("ok")) ? "ok" : "fail",
                redisHost + ":" + redisPort + (Boolean.TRUE.equals(res.get("ok")) ? " 可达" : " 不可达"),
                res.get("latencyMs"), null);
    }

    private Map<String, Object> checkFlink() {
        if (flinkJobmanager.isEmpty()) {
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("enabled", false);
            extra.put("standby", true);
            extra.put("deployed", false);
            extra.put("optional", true);
            extra.put("statusText", "未部署（未启用）");
            Map<String, Object> m = dataItem("flink", "Flink 解析", "计算层", "unknown",
                    "未部署（未启用）；当前走内置消费端，配置 FLINK_JOBMANAGER 后可切换 Flink 计算", 0, extra);
            m.put("reason", "");
            return m;
        }
        Map<String, Object> res = httpJson("http://" + flinkJobmanager + "/overview", Duration.ofMillis(2500));
        if (!Boolean.TRUE.equals(res.get("ok"))) {
            return dataItem("flink", "Flink JobManager", "计算层", "warn",
                    "探活失败：" + (res.get("error") != null ? res.get("error") : res.get("code")),
                    res.get("latencyMs"), null);
        }
        JsonNode payload = res.get("payload") instanceof JsonNode n ? n : mapper.createObjectNode();
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("deployed", true);
        extra.put("active", true);
        extra.put("optional", true);
        return dataItem("flink", "Flink JobManager", "计算层", "ok",
                "运行作业 " + payload.path("jobs-running").asText("—")
                        + "，可用 slot " + payload.path("slots-available").asText("—"),
                res.get("latencyMs"), extra);
    }

    private Map<String, Object> checkConsumer() {
        if (!mqOnPath()) {
            return dataItem("consumer", "内置消费端", "计算层", "ok", "未启用（直写形态不经 MQ）", 0,
                    Map.of("enabled", false));
        }
        // 消费端已拆成独立实例：优先问 ingest-consumer；老形态（接入实例自己消费）回退问 ingest-service
        boolean fromConsumerSvc = true;
        Map<String, Object> res = httpJson(consumerUrl + "/health", Duration.ofSeconds(3));
        if (!Boolean.TRUE.equals(res.get("ok"))) {
            fromConsumerSvc = false;
            res = httpJson("http://ingest-service:8000/health", Duration.ofSeconds(3));
        }
        if (!Boolean.TRUE.equals(res.get("ok"))) {
            return dataItem("consumer", "内置消费端", "计算层", "warn",
                    "健康读取失败：" + (res.get("error") != null ? res.get("error") : res.get("code")),
                    res.get("latencyMs"), null);
        }
        JsonNode payload = res.get("payload") instanceof JsonNode n ? n : mapper.createObjectNode();
        Map<String, Object> item = consumerItem(payload, res.get("latencyMs"), fromConsumerSvc);
        item.put("group", "计算层");
        return item;
    }

    /**
     * 消费端状态判定：接入实例（role=ingest）不再消费，此时必须指向独立的 ingest-consumer，
     * 不能再笼统写成「由 Flink 消费」，否则界面上会误判成没这个组件。
     */
    static Map<String, Object> consumerItem(JsonNode payload, Object latency, boolean fromConsumerSvc) {
        JsonNode mc = payload.path("mqConsumer");
        String role = payload.path("role").asText("");
        boolean enabled = mc.path("enabled").asBoolean(false);
        if (!enabled) {
            String detail = "consumer".equals(role)
                    ? "消费实例已启动但未连上 MQ（role=consumer）"
                    : "未发现独立消费实例：接入实例只受理不消费（role="
                    + (role.isEmpty() ? "ingest" : role) + "），请检查 ingest-consumer 部署与 Service";
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("enabled", true);
            extra.put("role", role);
            extra.put("reason", detail);
            return dataItem("consumer", "内置消费端", "计算层", "warn", detail, latency, extra);
        }
        long failed = mc.path("failed").asLong(0);
        String lastErr = mc.path("lastError").isNull() ? null : mc.path("lastError").asText(null);
        long errTs = mc.path("lastErrTs").asLong(0);
        long okTs = mc.path("lastOkTs").asLong(0);
        boolean activeErr = lastErr != null && !lastErr.isEmpty() && (okTs == 0 || errTs >= okTs);
        String status = activeErr ? "warn" : "ok";
        StringBuilder detail = new StringBuilder("已消费 ")
                .append(mc.path("consumed").asText("0"))
                .append(" / 回写 ").append(mc.path("written").asText("0"))
                .append("，队列 ").append(mc.path("queues").asText("0"));
        long batch = mc.path("batch").asLong(0);
        if (batch > 0) {
            detail.append("，批量 ").append(batch).append(" 条");
            long flushMs = mc.path("flushMs").asLong(0);
            if (flushMs > 0) {
                detail.append("/ ").append(flushMs).append("ms");
            }
        }
        if (failed > 0 && !activeErr) {
            detail.append("；历史失败 ").append(failed).append(" 次已自愈");
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("enabled", true);
        extra.put("role", role);
        extra.put("instance", fromConsumerSvc ? "ingest-consumer" : "ingest-service");
        extra.put("topic", mc.path("topic").asText(""));
        extra.put("consumerGroup", mc.path("group").asText(""));
        extra.put("reason", activeErr ? EsClient.truncate(lastErr, 160) : "");
        return dataItem("consumer", "内置消费端", "计算层", status, detail.toString(), latency, extra);
    }

    private Map<String, Object> checkCompute() {
        if (!flinkJobmanager.isEmpty()) {
            return dataItem("compute", "内置计算", "计算层", "ok", "未启用（由 Flink 承担）", 0,
                    Map.of("enabled", false));
        }
        // 解析管线在接入实例里执行（无论是否走 MQ 都由生产者侧解析），所以固定看 ingest-service
        Map<String, Object> res = httpJson("http://ingest-service:8000/health", Duration.ofSeconds(3));
        if (!Boolean.TRUE.equals(res.get("ok"))) {
            return dataItem("compute", "内置计算", "计算层", "warn",
                    "健康读取失败：" + (res.get("error") != null ? res.get("error") : res.get("code")),
                    res.get("latencyMs"), null);
        }
        JsonNode payload = res.get("payload") instanceof JsonNode n ? n : mapper.createObjectNode();
        return computeItem(payload.path("pipeline"), res.get("latencyMs"));
    }

    /** 解析管线状态：mode=off 视为告警（只做字段归一），有解析错误也告警。 */
    static Map<String, Object> computeItem(JsonNode p, Object latency) {
        String mode = p.path("mode").asText("未知").toLowerCase();
        if ("off".equals(mode)) {
            return dataItem("compute", "内置计算", "计算层", "warn",
                    "解析管线已关闭（仅做字段归一）", latency,
                    Map.of("enabled", true, "mode", mode));
        }
        long errors = p.path("errors").asLong(0);
        StringBuilder detail = new StringBuilder("解析管线 ").append(mode);
        if (!p.path("rules").isMissingNode()) {
            detail.append("，规则 ").append(p.path("rules").asText()).append(" 条");
        }
        if (!p.path("processed").isMissingNode()) {
            detail.append("，累计处理 ").append(p.path("processed").asText()).append(" 条");
        }
        if (!p.path("matched").isMissingNode()) {
            detail.append("，命中 ").append(p.path("matched").asText()).append(" 条");
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("enabled", true);
        extra.put("mode", mode);
        extra.put("rules", p.path("rules").isMissingNode() ? null : p.path("rules").asLong());
        extra.put("processed", p.path("processed").isMissingNode() ? null : p.path("processed").asLong());
        extra.put("matched", p.path("matched").isMissingNode() ? null : p.path("matched").asLong());
        extra.put("errors", errors);
        return dataItem("compute", "内置计算", "计算层", errors > 0 ? "warn" : "ok",
                detail.toString(), latency, extra);
    }

    // ------------------------------------------------------------------ 健康汇总

    public Map<String, Object> collectHealth() {
        List<CompletableFuture<Map<String, Object>>> futures = new ArrayList<>();
        for (ServiceDef def : SERVICES) {
            futures.add(CompletableFuture.supplyAsync(() -> serviceItem(def), pool));
        }
        futures.add(CompletableFuture.supplyAsync(this::checkPg, pool));
        futures.add(CompletableFuture.supplyAsync(this::checkEs, pool));
        futures.add(CompletableFuture.supplyAsync(this::checkMq, pool));
        futures.add(CompletableFuture.supplyAsync(this::checkCh, pool));
        futures.add(CompletableFuture.supplyAsync(this::checkRedis, pool));
        futures.add(CompletableFuture.supplyAsync(this::checkFlink, pool));
        futures.add(CompletableFuture.supplyAsync(this::checkConsumer, pool));
        futures.add(CompletableFuture.supplyAsync(this::checkCompute, pool));

        List<Map<String, Object>> checks = new ArrayList<>();
        for (CompletableFuture<Map<String, Object>> f : futures) {
            try {
                checks.add(f.join());
            } catch (Exception ex) {
                checks.add(dataItem("unknown", "未知组件", "未知", "unknown",
                        EsClient.truncate(String.valueOf(ex.getMessage()), 160), 0, null));
            }
        }
        checks.removeIf(c -> Boolean.FALSE.equals(c.get("enabled")) && !Boolean.TRUE.equals(c.get("standby")));

        Map<String, Integer> order = Map.of("接入层", 1, "数据层", 2, "计算层", 3, "查询层", 4);
        checks.sort(Comparator
                .comparingInt((Map<String, Object> c) -> order.getOrDefault(String.valueOf(c.get("group")), 9))
                .thenComparing(c -> String.valueOf(c.get("name"))));

        int ok = 0;
        int warn = 0;
        int fail = 0;
        int unknown = 0;
        for (Map<String, Object> c : checks) {
            switch (String.valueOf(c.get("status"))) {
                case "ok" -> ok++;
                case "warn" -> warn++;
                case "fail" -> fail++;
                default -> unknown++;
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", checks.size());
        summary.put("ok", ok);
        summary.put("warn", warn);
        summary.put("fail", fail);
        summary.put("unknown", unknown);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", checks);
        body.put("summary", summary);
        body.put("status", fail > 0 ? "fail" : ((warn > 0 || unknown > 0) ? "warn" : "ok"));
        body.put("updatedAt", TimeFmt.cst(OffsetDateTime.now(CST)));
        return body;
    }

    // ------------------------------------------------------------------ 采集器与租户

    public List<Map<String, Object>> agents(String tenant) {
        List<Map<String, Object>> rows;
        try {
            rows = "all".equals(tenant)
                    ? jdbc.queryForList("SELECT hostname, tenant_id, version, last_seen, status_override"
                            + " FROM agents ORDER BY tenant_id, hostname")
                    : jdbc.queryForList("SELECT hostname, tenant_id, version, last_seen, status_override"
                            + " FROM agents WHERE tenant_id=? ORDER BY hostname", tenant);
        } catch (Exception ex) {
            return List.of();
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            OffsetDateTime lastSeen = r.get("last_seen") instanceof java.sql.Timestamp ts
                    ? ts.toInstant().atOffset(ZoneOffset.UTC)
                    : (OffsetDateTime) r.get("last_seen");
            Double gap = null;
            if (lastSeen != null) {
                gap = Math.max(0.0, java.time.Duration.between(lastSeen, now).getSeconds());
                gap = (double) Math.round(gap);
            }
            String override = r.get("status_override") == null ? null : String.valueOf(r.get("status_override"));
            String status;
            String reason;
            if (override != null && !override.isEmpty()) {
                status = "warn";
                reason = "人工置为「" + override + "」";
            } else if (gap == null) {
                status = "fail";
                reason = "从未收到心跳";
            } else if (gap > 300) {
                status = "fail";
                reason = "已 " + Math.round(gap / 6.0) / 10.0 + " 分钟无心跳";
            } else if (gap > 120) {
                status = "warn";
                reason = Math.round(gap) + " 秒前收到心跳";
            } else {
                status = "ok";
                reason = Math.round(gap) + " 秒前收到心跳";
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("hostname", r.get("hostname"));
            m.put("tenant", r.get("tenant_id"));
            m.put("version", r.get("version") == null ? "—" : r.get("version"));
            m.put("lastSeen", TimeFmt.cst(lastSeen));
            m.put("gapSec", gap);
            m.put("status", status);
            m.put("reason", reason);
            out.add(m);
        }
        return out;
    }

    private List<Map<String, Object>> enabledTenants(String tenant) {
        return "all".equals(tenant)
                ? jdbc.queryForList("SELECT code, name FROM tenants WHERE enabled ORDER BY id")
                : jdbc.queryForList("SELECT code, name FROM tenants WHERE enabled AND code=?", tenant);
    }

    private Map<String, Object> recentCounts(String index) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        String gte = now.minusMinutes(15).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"));
        String lte = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"));
        Map<String, Object> body = Map.of(
                "size", 0,
                "query", Map.of("range", Map.of("@timestamp", Map.of("gte", gte, "lte", lte))),
                "aggs", Map.of(
                        "hosts", Map.of("terms", Map.of("field", "host", "size", 200)),
                        "tenants", Map.of("terms", Map.of("field", "tenant_id", "size", 100))));
        long total = 0;
        Map<String, Long> hosts = new LinkedHashMap<>();
        Map<String, Long> tenants = new LinkedHashMap<>();
        String error = null;
        try {
            JsonNode data = es.post("/" + index + "/_search", body, null);
            total = data.path("hits").path("total").path("value").asLong(0);
            for (JsonNode b : data.path("aggregations").path("hosts").path("buckets")) {
                hosts.put(b.path("key").asText(), b.path("doc_count").asLong());
            }
            for (JsonNode b : data.path("aggregations").path("tenants").path("buckets")) {
                tenants.put(b.path("key").asText(), b.path("doc_count").asLong());
            }
        } catch (Exception ex) {
            error = EsClient.truncate(String.valueOf(ex.getMessage()), 160);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("hosts", hosts);
        out.put("tenants", tenants);
        out.put("windowMinutes", 15);
        if (error != null) {
            out.put("error", error);
        }
        return out;
    }

    private Map<String, JsonNode> indexRows(String tenant) {
        if ("all".equals(tenant)) {
            return Map.of();
        }
        Map<String, JsonNode> out = new LinkedHashMap<>();
        try {
            JsonNode rows = es.get("/_cat/indices/logs-" + tenant,
                    EsClient.params("format", "json", "h", "index,docs.count,store.size,health,status"));
            for (JsonNode r : rows) {
                out.put(r.path("index").asText(), r);
            }
        } catch (EsClient.SearchError ex) {
            // 404 视为索引不存在
        }
        return out;
    }

    private String scope(String tenant, CurrentUser user, boolean allowAll) {
        String current = user.tenantCode();
        if (tenant == null || tenant.isEmpty()) {
            return current;
        }
        if ("all".equals(tenant)) {
            if (!allowAll || !"platform_admin".equals(user.roleKey())) {
                throw BizException.forbidden("只有平台管理员可以查看全部租户");
            }
            return "all";
        }
        if (!"platform_admin".equals(user.roleKey()) && !tenant.equals(current)) {
            throw BizException.forbidden("无权查看其他租户");
        }
        return tenant;
    }

    // ------------------------------------------------------------------ 拓扑

    public Map<String, Object> topology(String tenant, CurrentUser user) {
        String effective = scope(tenant, user, true);
        Map<String, Object> health = collectHealth();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> healthItems = (List<Map<String, Object>>) health.get("items");
        Map<String, Map<String, Object>> healthMap = new LinkedHashMap<>();
        for (Map<String, Object> h : healthItems) {
            healthMap.put(String.valueOf(h.get("id")), h);
        }
        List<Map<String, Object>> agents = agents(effective);
        List<Map<String, Object>> tenants = enabledTenants(effective);
        Map<String, Object> recent = recentCounts("all".equals(effective) ? "logs-*" : "logs-" + effective);
        Map<String, Map<String, JsonNode>> indexMap = new LinkedHashMap<>();
        for (Map<String, Object> t : tenants) {
            indexMap.put(String.valueOf(t.get("code")), indexRows(String.valueOf(t.get("code"))));
        }

        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();

        for (Map<String, Object> a : agents) {
            String id = "collector:" + a.get("tenant") + ":" + a.get("hostname");
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("tenant", a.get("tenant"));
            meta.put("version", a.get("version"));
            meta.put("lastSeen", a.get("lastSeen"));
            meta.put("recent15m", hostCount(recent, String.valueOf(a.get("hostname"))));
            nodes.add(node(id, String.valueOf(a.get("hostname")), "collector", "采集器",
                    String.valueOf(a.get("status")), String.valueOf(a.get("reason")), meta));
        }

        String[][] fixed = {
                {"agent", "Agent 管控", "control", "管控"},
                {"ingest", "接入网关", "gateway", "接入"},
                {"mq", mqLabel(), "buffer", "缓冲"},
                {"redis", "Redis 心跳缓存", "storage", "缓存"},
                {"flink", "Flink 解析", "compute", "计算"},
                {"es", "Elasticsearch", "storage", "存储"},
                {"ch", "ClickHouse", "storage", "存储"},
                {"pg", dbLabel, "storage", "存储"},
                {"search", "检索服务", "query", "查询"},
                {"dashboard", "看板服务", "query", "查询"},
                {"alarm", "告警服务", "query", "查询"},
                {"ai", "智能服务", "query", "查询"},
                {"system", "平台管理", "platform", "平台"},
                {"auth", "认证服务", "platform", "平台"},
                {"web", "Web 展示", "web", "展示"}};

        for (String[] f : fixed) {
            String sid = f[0];
            String label = f[1];
            String layer = f[2];
            String cat = f[3];
            Map<String, Object> h = healthMap.get(sid);
            if ("flink".equals(sid) && flinkJobmanager.isEmpty()) {
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("detail", h == null ? "未部署（未启用）；当前走内置消费端，后续可切换 Flink 计算"
                        : h.get("detail"));
                meta.put("active", false);
                meta.put("deployed", false);
                meta.put("optional", true);
                nodes.add(node("flink", "Flink（未部署）", "compute", "计算",
                        h == null ? "unknown" : String.valueOf(h.get("status")),
                        h == null ? "未部署（未启用）" : String.valueOf(h.get("statusText")), meta));
                continue;
            }
            if ("mq".equals(sid) && !mqOnPath()) {
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("detail", h == null ? "当前直写形态不经 " + label + "；可切换 MQ 缓冲" : h.get("detail"));
                meta.put("active", false);
                meta.put("deployed", false);
                meta.put("optional", true);
                nodes.add(node("mq", label + "（未启用）", "buffer", "缓冲",
                        h == null ? "unknown" : String.valueOf(h.get("status")),
                        h == null ? "未启用（直写）" : String.valueOf(h.get("statusText")), meta));
                continue;
            }
            if ("ch".equals(sid) && !chActive && !(h != null && Boolean.TRUE.equals(h.get("standby")))) {
                continue;
            }
            if (h != null && Boolean.FALSE.equals(h.get("enabled")) && !Boolean.TRUE.equals(h.get("standby"))) {
                continue;
            }
            if ("ch".equals(sid) && h != null && Boolean.TRUE.equals(h.get("standby"))) {
                boolean deployed = Boolean.TRUE.equals(h.get("deployed"));
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("detail", h.get("detail"));
                meta.put("reason", h.get("reason"));
                meta.put("active", false);
                meta.put("deployed", deployed);
                meta.put("optional", true);
                nodes.add(node("ch", deployed ? "ClickHouse（待机）" : "ClickHouse（未部署）",
                        layer, cat, String.valueOf(h.get("status")),
                        String.valueOf(h.get("statusText")), meta));
                continue;
            }
            if (h != null) {
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("detail", h.get("detail"));
                meta.put("reason", h.get("reason"));
                nodes.add(node(sid, String.valueOf(h.get("name")), layer, cat,
                        String.valueOf(h.get("status")), String.valueOf(h.get("statusText")), meta));
            } else {
                nodes.add(node(sid, label, layer, cat, "unknown", "未探活", Map.of()));
            }
        }

        for (Map<String, Object> t : tenants) {
            String code = String.valueOf(t.get("code"));
            Map<String, JsonNode> idx = indexMap.getOrDefault(code, Map.of());
            JsonNode row = idx.get("logs-" + code);
            if (row == null && !idx.isEmpty()) {
                row = idx.values().iterator().next();
            }
            long docs = row == null ? 0 : row.path("docs.count").asLong(0);
            String idxStatus = row == null ? "fail" : "ok";
            String idxHealth = row == null ? "" : row.path("health").asText("").toLowerCase();
            if ("yellow".equals(idxHealth)) {
                idxStatus = "warn";
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("tenant", code);
            meta.put("index", "logs-" + code);
            meta.put("docs", docs);
            meta.put("recent15m", tenantCount(recent, code));
            nodes.add(node("tenant:" + code, String.valueOf(t.get("name")), "tenant", "租户",
                    idxStatus, row == null ? "索引不存在" : docs + " 条文档", meta));
            nodes.add(node("index:" + code, "logs-" + code, "index", "索引", idxStatus,
                    row == null ? "未创建" : row.path("health").asText("—"), Map.of("docs", docs)));
        }

        for (Map<String, Object> a : agents) {
            String cid = "collector:" + a.get("tenant") + ":" + a.get("hostname");
            edges.add(edge(cid, "ingest", "日志上报", String.valueOf(a.get("status")),
                    "近15分钟 " + hostCount(recent, String.valueOf(a.get("hostname"))) + " 条"));
            edges.add(edge(cid, "agent", "心跳", String.valueOf(a.get("status")),
                    String.valueOf(a.get("reason"))));
        }

        boolean mqOn = mqOnPath();
        boolean flinkOn = !flinkJobmanager.isEmpty();
        Map<String, Object> chHealth = healthMap.get("ch");
        boolean chOn = chActive && (chHealth == null || !Boolean.FALSE.equals(chHealth.get("enabled")));

        if (mqOn && !flinkOn) {
            Map<String, Object> hc = healthMap.get("consumer");
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("detail", hc == null ? "" : hc.get("detail"));
            meta.put("reason", hc == null ? "" : hc.get("reason"));
            meta.put("instance", hc == null ? "" : hc.get("instance"));
            nodes.add(node("consumer", "内置消费端", "compute", "计算",
                    hc == null ? "unknown" : String.valueOf(hc.get("status")),
                    hc == null ? "MQ 消费 → ES/CH" : String.valueOf(hc.get("detail")), meta));
        }
        // 解析管线始终在接入实例里跑（生产者侧解析，消费端只做 bulk 回写），所以固定挂一个计算节点
        boolean computeOn = !flinkOn;
        if (computeOn) {
            Map<String, Object> hc = healthMap.get("compute");
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("detail", hc == null ? "" : hc.get("detail"));
            meta.put("mode", hc == null ? "" : hc.get("mode"));
            meta.put("rules", hc == null ? null : hc.get("rules"));
            meta.put("processed", hc == null ? null : hc.get("processed"));
            meta.put("matched", hc == null ? null : hc.get("matched"));
            nodes.add(node("compute", "内置计算", "compute", "计算",
                    hc == null ? "unknown" : String.valueOf(hc.get("status")),
                    hc == null ? "解析管线运行中" : String.valueOf(
                            hc.get("statusText") != null ? hc.get("statusText") : hc.get("detail")), meta));
        }

        List<String> nodeIds = nodes.stream().map(n -> String.valueOf(n.get("id"))).toList();
        long recentTotal = ((Number) recent.get("total")).longValue();

        for (String[] e : new String[][]{
                {"agent", "redis", "心跳写入", "采集器在线状态/最近心跳"},
                {"redis", "agent", "心跳回读", "Agent 列表/详情的在线判定"},
                {"ingest", "pg", "台账/审计", ""},
                {"agent", "pg", "采集器台账", ""},
                {"es", "search", "索引查询", ""},
                {"es", "dashboard", "聚合查询", ""},
                {"es", "alarm", "规则判定", ""},
                {"pg", "system", "元数据", ""},
                {"pg", "auth", "账号数据", ""},
                {"search", "web", "API", ""},
                {"dashboard", "web", "API", ""},
                {"alarm", "web", "API", ""},
                {"ai", "web", "API", ""},
                {"system", "web", "API", ""},
                {"auth", "web", "API", ""},
                {"agent", "web", "API", ""},
                {"ingest", "web", "API", ""}}) {
            addEdgeIfPresent(edges, nodeIds, healthMap, e[0], e[1], e[2], e[3]);
        }
        if (chOn) {
            addEdgeIfPresent(edges, nodeIds, healthMap, "ch", "dashboard", "聚合读取", "");
        }
        if (mqOn) {
            if (nodeIds.contains("compute")) {
                addEdgeIfPresent(edges, nodeIds, healthMap, "ingest", "compute", "解析/归一",
                        "近15分钟 " + recentTotal + " 条");
                addEdgeIfPresent(edges, nodeIds, healthMap, "compute", "mq", "写入缓冲",
                        "近15分钟 " + recentTotal + " 条");
            } else {
                addEdgeIfPresent(edges, nodeIds, healthMap, "ingest", "mq", "写入缓冲",
                        "近15分钟 " + recentTotal + " 条");
            }
            if (flinkOn) {
                addEdgeIfPresent(edges, nodeIds, healthMap, "mq", "flink", "流式解析", "");
                addEdgeIfPresent(edges, nodeIds, healthMap, "flink", "es", "写入索引",
                        "近15分钟 " + recentTotal + " 条");
                if (chOn) {
                    addEdgeIfPresent(edges, nodeIds, healthMap, "flink", "ch", "聚合写入",
                            "近15分钟 " + recentTotal + " 条");
                }
            } else {
                Map<String, Object> consumer = healthMap.get("consumer");
                addEdgeIfPresent(edges, nodeIds, healthMap, "mq", "consumer", "拉取/批量回写",
                        consumer == null ? "" : String.valueOf(consumer.get("detail")));
                addEdgeIfPresent(edges, nodeIds, healthMap, "consumer", "es", "明细回写",
                        "近15分钟 " + recentTotal + " 条");
                if (chOn) {
                    addEdgeIfPresent(edges, nodeIds, healthMap, "consumer", "ch", "聚合回写",
                            "近15分钟 " + recentTotal + " 条");
                }
            }
        }
        if (!mqOn || "dual".equals(ingestMode)) {
            if (nodeIds.contains("compute")) {
                addEdgeIfPresent(edges, nodeIds, healthMap, "ingest", "compute", "解析/归一",
                        "近15分钟 " + recentTotal + " 条");
                addEdgeIfPresent(edges, nodeIds, healthMap, "compute", "es", "明细直写",
                        "近15分钟 " + recentTotal + " 条");
                if (chOn) {
                    addEdgeIfPresent(edges, nodeIds, healthMap, "compute", "ch", "聚合直写",
                            "近15分钟 " + recentTotal + " 条");
                }
            } else {
                addEdgeIfPresent(edges, nodeIds, healthMap, "ingest", "es", "明细直写",
                        "近15分钟 " + recentTotal + " 条");
                if (chOn) {
                    addEdgeIfPresent(edges, nodeIds, healthMap, "ingest", "ch", "聚合直写",
                            "近15分钟 " + recentTotal + " 条");
                }
            }
        }

        for (Map<String, Object> t : tenants) {
            String code = String.valueOf(t.get("code"));
            for (Map<String, Object> a : agents) {
                if (code.equals(String.valueOf(a.get("tenant")))) {
                    edges.add(edge("collector:" + code + ":" + a.get("hostname"), "tenant:" + code,
                            "归属", String.valueOf(a.get("status")), "心跳租户"));
                }
            }
            String esStatus = healthMap.containsKey("es")
                    ? String.valueOf(healthMap.get("es").get("status")) : "unknown";
            edges.add(edge("tenant:" + code, "index:" + code, "写入索引", esStatus,
                    "近15分钟 " + tenantCount(recent, code) + " 条"));
            edges.add(edge("es", "index:" + code, "存储", esStatus, ""));
        }

        int online = (int) agents.stream().filter(a -> "ok".equals(a.get("status"))).count();
        int offline = (int) agents.stream().filter(a -> "fail".equals(a.get("status"))).count();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("collectors", agents.size());
        summary.put("online", online);
        summary.put("offline", offline);
        summary.put("tenants", tenants.size());
        summary.put("recent15m", recentTotal);
        summary.put("nodes", nodes.size());
        summary.put("edges", edges.size());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("nodes", nodes);
        body.put("edges", edges);
        body.put("summary", summary);
        body.put("health", health.get("summary"));
        body.put("tenant", effective);
        body.put("updatedAt", TimeFmt.cst(OffsetDateTime.now(CST)));
        return body;
    }

    private static long hostCount(Map<String, Object> recent, String host) {
        Object hosts = recent.get("hosts");
        if (hosts instanceof Map<?, ?> m) {
            Object v = m.get(host);
            return v == null ? 0 : ((Number) v).longValue();
        }
        return 0;
    }

    private static long tenantCount(Map<String, Object> recent, String tenant) {
        Object tenants = recent.get("tenants");
        if (tenants instanceof Map<?, ?> m) {
            Object v = m.get(tenant);
            return v == null ? 0 : ((Number) v).longValue();
        }
        return 0;
    }

    private static Map<String, Object> node(String id, String label, String layer, String category,
                                           String status, String statusText, Map<String, Object> meta) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("label", label);
        m.put("layer", layer);
        m.put("category", category);
        m.put("status", status);
        m.put("statusText", statusText);
        m.put("meta", meta == null ? Map.of() : meta);
        return m;
    }

    private static Map<String, Object> edge(String source, String target, String label,
                                           String status, String metric) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("source", source);
        m.put("target", target);
        m.put("label", label);
        m.put("status", status);
        m.put("metric", metric);
        return m;
    }

    private static void addEdgeIfPresent(List<Map<String, Object>> edges, List<String> nodeIds,
                                        Map<String, Map<String, Object>> healthMap,
                                        String source, String target, String label, String metric) {
        if (!nodeIds.contains(source) || !nodeIds.contains(target)) {
            return;
        }
        boolean warn = false;
        boolean fail = false;
        for (String x : new String[]{source, target}) {
            Map<String, Object> h = healthMap.get(x);
            String st = h == null ? "" : String.valueOf(h.get("status"));
            if ("fail".equals(st)) {
                fail = true;
            } else if ("warn".equals(st) || "unknown".equals(st)) {
                warn = true;
            }
        }
        edges.add(edge(source, target, label, fail ? "fail" : (warn ? "warn" : "ok"), metric));
    }

    // ------------------------------------------------------------------ 诊断

    public Map<String, Object> diagnose(String tenant, String hostname, CurrentUser user,
                                        String authorization) {
        String effective = scope(tenant, user, false);
        long started = System.nanoTime();
        Map<String, Object> health = collectHealth();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) health.get("items");
        Map<String, Map<String, Object>> healthMap = new LinkedHashMap<>();
        for (Map<String, Object> h : items) {
            healthMap.put(String.valueOf(h.get("id")), h);
        }

        List<Map<String, Object>> agents = agents(effective);
        Map<String, Object> selected = hostname != null && !hostname.isBlank()
                ? agents.stream().filter(a -> hostname.equals(a.get("hostname"))).findFirst().orElse(null)
                : (agents.isEmpty() ? null : agents.get(0));

        List<Map<String, Object>> checks = new ArrayList<>();
        if (agents.isEmpty()) {
            checks.add(check("collector_registered", "采集器注册", "fail",
                    "当前租户没有任何采集器心跳记录", Map.of("tenant", effective),
                    "先部署采集器/主机 Agent，并确认心跳地址可达"));
        } else {
            checks.add(check("collector_registered", "采集器注册", "ok",
                    "发现 " + agents.size() + " 个采集器心跳",
                    Map.of("collectors", agents.stream().map(a -> a.get("hostname")).toList()), ""));
        }
        if (selected != null) {
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("lastSeen", selected.get("lastSeen"));
            evidence.put("version", selected.get("version"));
            evidence.put("gapSec", selected.get("gapSec"));
            checks.add(check("collector_heartbeat", "采集器心跳", String.valueOf(selected.get("status")),
                    selected.get("hostname") + "：" + selected.get("reason"), evidence,
                    "检查采集器 Pod/进程与到 agent-service 的网络"));
        } else {
            checks.add(check("collector_heartbeat", "采集器心跳", "skip",
                    "没有可用的采集器，跳过心跳检查", Map.of(), ""));
        }

        Integer credCount;
        try {
            // 不用 JSONB 的 @> 包含运算：json/text 列上没有这个运算符。
            // 租户白名单是小数组，取回来在 Java 侧判断，三种列类型都能跑
            List<String> allows = jdbc.queryForList("SELECT tenant_allow FROM log_collectors", String.class);
            String needle = "\"" + effective + "\"";
            credCount = (int) allows.stream()
                    .filter(a -> a != null && a.replace(" ", "").contains(needle))
                    .count();
        } catch (Exception ex) {
            credCount = null;
        }
        checks.add(check("collector_credential", "采集凭证",
                (credCount != null && credCount > 0) ? "ok" : "warn",
                "租户可用凭证 " + (credCount == null ? "查询失败" : credCount) + " 个",
                Map.of("tenantAllow", effective), "在 Agent 管理中重新签发接入包"));

        List<String> namespaces = jdbc.queryForList(
                "SELECT namespace FROM namespace_tenant WHERE tenant=? ORDER BY namespace",
                String.class, effective);
        checks.add(check("namespace_mapping", "Namespace 归属映射",
                namespaces.isEmpty() ? "warn" : "ok",
                namespaces.isEmpty() ? "未配置 Namespace 映射；容器日志会被拒收，主机日志不受影响"
                        : "已映射：" + String.join("、", namespaces),
                Map.of("namespaces", namespaces), "平台管理 → 租户管理 → Namespace 映射"));

        Integer hostCount;
        try {
            hostCount = jdbc.queryForObject("SELECT COUNT(*) FROM hosts WHERE tenant=?",
                    Integer.class, effective);
        } catch (Exception ex) {
            hostCount = null;
        }
        checks.add(check("host_ledger", "主机台账", (hostCount != null && hostCount > 0) ? "ok" : "warn",
                "台账主机 " + (hostCount == null ? 0 : hostCount) + " 台",
                Map.of("tenant", effective), "数据接入 → 主机台账（host-agent 场景必须登记）"));

        Map<String, Object> ingest = healthMap.getOrDefault("ingest", Map.of());
        checks.add(check("ingest_gateway", "接入网关",
                String.valueOf(ingest.getOrDefault("status", "unknown")),
                String.valueOf(ingest.getOrDefault("detail", "无探活结果")),
                Map.of("latencyMs", ingest.get("latencyMs") == null ? 0 : ingest.get("latencyMs")),
                "检查 ingest-service 与 /ingest/collector"));

        Map<String, Object> esHealth = healthMap.getOrDefault("es", Map.of());
        Map<String, Object> chHealth = healthMap.getOrDefault("ch", Map.of());
        boolean modeMq = mqOnPath();
        boolean chOk = !chActive || "ok".equals(chHealth.get("status"));
        String chDetail = chActive ? "；聚合 " + chHealth.getOrDefault("detail", "无探活结果") : "";
        if (modeMq) {
            Map<String, Object> consumer = healthMap.containsKey("consumer")
                    ? healthMap.get("consumer") : healthMap.getOrDefault("flink", Map.of());
            String detail = "明细 " + esHealth.getOrDefault("detail", "无探活结果") + chDetail;
            if (!consumer.isEmpty()) {
                detail = consumer.get("name") + "：" + consumer.get("detail") + "；" + detail;
            }
            boolean bothOk = "ok".equals(esHealth.get("status")) && chOk
                    && (consumer.get("status") == null || "ok".equals(consumer.get("status")));
            String advice = "检查 MQ 消费端与 Elasticsearch/CSS 回写链路"
                    + (chActive ? "、ClickHouse 回写链路" : "");
            if (String.valueOf(esHealth.get("detail")).contains("yellow")) {
                advice = "ES 集群 yellow：单节点没有副本分片可分配，读写不受影响；"
                        + "将索引副本数设为 0 或扩容节点即可消警，不是写入失败";
            }
            checks.add(check("write_buffer", "存储回写", bothOk ? "ok" : "warn", detail,
                    Map.of("storageMode", ingestMode, "aggEngine", aggEngine), advice));
        } else {
            String detail = "明细 " + esHealth.getOrDefault("detail", "无探活结果") + chDetail;
            boolean bothOk = "ok".equals(esHealth.get("status")) && chOk;
            checks.add(check("write_buffer", "直写存储", bothOk ? "ok" : "warn", detail,
                    Map.of("storageMode", "direct", "aggEngine", aggEngine),
                    "检查 Elasticsearch/CSS 写入链路" + (chActive ? "与 ClickHouse 聚合写入链路" : "")));
        }

        Map<String, JsonNode> idx = indexRows(effective);
        checks.add(check("index_exists", "目标索引", idx.isEmpty() ? "fail" : "ok",
                idx.isEmpty() ? "logs-" + effective + " 不存在或不可读"
                        : "logs-" + effective + " 已创建",
                Map.of("rows", idx.values()), "确认租户已初始化索引，或首条日志已成功写入"));

        Map<String, Object> recent = recentCounts("logs-" + effective);
        String recentStatus;
        String recentDetail;
        if (recent.get("error") != null) {
            recentStatus = "warn";
            recentDetail = "检索集群聚合失败：" + recent.get("error");
        } else if (((Number) recent.get("total")).longValue() > 0) {
            recentStatus = "ok";
            recentDetail = "近 15 分钟写入 " + recent.get("total") + " 条";
        } else {
            recentStatus = "fail";
            recentDetail = "近 15 分钟没有新日志写入";
        }
        checks.add(check("recent_write", "最近写入", recentStatus, recentDetail,
                Map.of("total", recent.get("total"), "hosts", recent.get("hosts")),
                "检查采集器输入路径、namespace/host 归属与 ingest 拒收审计"));

        boolean searchOk = false;
        String searchDetail = "检索服务不可达";
        Map<String, Object> searchEvidence = new LinkedHashMap<>();
        if (authorization != null && !authorization.isBlank()) {
            try {
                OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
                Map<String, Object> payload = Map.of(
                        "tenant", effective, "page", 1, "pageSize", 1,
                        "timeRange", Map.of(
                                "from", now.minusMinutes(15).format(
                                        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")),
                                "to", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"))));
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://search-service:8000/query"))
                        .timeout(Duration.ofSeconds(4))
                        .header("Content-Type", "application/json")
                        .header("Authorization", authorization)
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload),
                                StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 200) {
                    JsonNode data = mapper.readTree(resp.body());
                    searchOk = true;
                    searchDetail = "检索回读正常，命中 " + data.path("total").asLong(0) + " 条";
                    searchEvidence.put("total", data.path("total").asLong(0));
                    searchEvidence.put("index", data.path("index").asText(""));
                } else {
                    searchDetail = "检索接口 HTTP " + resp.statusCode();
                }
            } catch (Exception ex) {
                searchDetail = "检索接口异常：" + EsClient.truncate(String.valueOf(ex.getMessage()), 120);
            }
        }
        checks.add(check("query_readback", "检索回读", searchOk ? "ok" : "warn", searchDetail,
                searchEvidence, "检查 search-service 与索引权限"));

        Map<String, Object> web = healthMap.getOrDefault("web", Map.of());
        checks.add(check("web_access", "Web 展示", String.valueOf(web.getOrDefault("status", "unknown")),
                String.valueOf(web.getOrDefault("detail", "无探活结果")),
                Map.of("latencyMs", web.get("latencyMs") == null ? 0 : web.get("latencyMs")),
                "检查 web/nginx 与后端 API 路由"));

        int ok = 0;
        int warn = 0;
        int fail = 0;
        int skip = 0;
        for (Map<String, Object> c : checks) {
            switch (String.valueOf(c.get("status"))) {
                case "ok" -> ok++;
                case "warn" -> warn++;
                case "fail" -> fail++;
                default -> skip++;
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", checks.size());
        summary.put("ok", ok);
        summary.put("warn", warn);
        summary.put("fail", fail);
        summary.put("skip", skip);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tenant", effective);
        body.put("hostname", selected != null ? selected.get("hostname")
                : (hostname == null ? "" : hostname));
        body.put("summary", summary);
        body.put("overall", fail > 0 ? "fail" : (warn > 0 ? "warn" : "ok"));
        body.put("durationMs", Math.round((System.nanoTime() - started) / 1e5) / 10.0);
        body.put("checks", checks);
        body.put("updatedAt", TimeFmt.cst(OffsetDateTime.now(CST)));
        return body;
    }

    private static Map<String, Object> check(String key, String title, String status, String detail,
                                            Map<String, Object> evidence, String action) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("title", title);
        m.put("status", status);
        m.put("statusText", STATUS_LABEL.getOrDefault(status, status));
        m.put("detail", detail);
        m.put("evidence", evidence == null ? Map.of() : evidence);
        m.put("action", action);
        return m;
    }

    public String scopeOf(String tenant, CurrentUser user, boolean allowAll) {
        return scope(tenant, user, allowAll);
    }

    public List<Map<String, Object>> collectors(String tenant) {
        return agents(tenant);
    }
}
