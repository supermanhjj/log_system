package com.nari.ruilog.agent.web;

import com.nari.ruilog.common.config.Config;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nari.ruilog.agent.pkg.AgentPackage;
import com.nari.ruilog.agent.security.AgentSecurity;
import com.nari.ruilog.common.db.Jsonb;
import com.nari.ruilog.common.security.TenantSecurity;
import com.nari.ruilog.common.web.BizException;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 采集端（Fluent Bit）管控面（Python agent-service main.py 移植）。
 *
 * <p>当前采集端是容器 fluentbit，用原生 dummy + http 输出每 30s 上报一次心跳；
 * 心跳里 ts 是写死的占位串，因此服务端一律以接收时刻为准，客户端 ts 只作原样留档。
 *
 * <p>重启 / 批量升级是真实指令队列：服务端落库并随心跳响应下发，进度按
 * 「已下发 / 已确认」两段统计。当前采集端不消费响应体、也不回传 ack，确认进度会停在 0——
 * 这是真实状态而非假进度；{@code /commands/{id}/ack} 已备好，接入随包脚本后自动推进。
 */
@RestController
public class AgentController {

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4)).build();
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final String AGENT_INGEST_URL = env("AGENT_INGEST_URL", "http://ingest-service:8000");
    private static final String FLUENTBIT_VERSION = env("FLUENTBIT_IMAGE_VERSION", "5.2.0");

    /**
     * 心跳日志间隔（秒）：采集端心跳可能几秒一次，逐条打 INFO 会把日志刷满，
     * 因此按「租户+主机」限流，默认 60 秒一条，并在日志里带上期间累计心跳次数。
     * 下发指令时不受限流影响，保证运维动作可追溯。
     */
    private static final long HB_LOG_INTERVAL_MS = Math.max(0, longOf(env("AGENT_HB_LOG_SECONDS", "60"), 60)) * 1000L;
    private static final ConcurrentHashMap<String, long[]> HB_LOG_STATE = new ConcurrentHashMap<>();

    private final AgentSecurity security;
    private final JdbcTemplate jdbc;
    private final HeartbeatStore heartbeats;
    private final LogStatsService logStats;

    public AgentController(AgentSecurity security, JdbcTemplate jdbc,
                           HeartbeatStore heartbeats, LogStatsService logStats) {
        this.security = security;
        this.jdbc = jdbc;
        this.heartbeats = heartbeats;
        this.logStats = logStats;
    }

    // ==================================================================
    // 基础
    // ==================================================================
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("service", "agent-service");
        return out;
    }

    @GetMapping("/")
    public Map<String, Object> root() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("service", "agent-service");
        out.put("docs", "/docs");
        out.put("endpoints", List.of("/heartbeat", "/agents", "/agents/{hostname}",
                "/upgrade-tasks", "/commands/{id}/ack",
                "/install-package", "/install-config",
                "/collector-credentials"));
        return out;
    }

    // ==================================================================
    // 心跳
    // ==================================================================
    @PostMapping("/heartbeat")
    public Map<String, Object> heartbeat(@RequestBody(required = false) Object rawBody,
                                         HttpServletRequest request,
                                         @RequestHeader(value = "X-Forwarded-For", required = false) String xff,
                                         @RequestHeader(value = "X-Collector-Key", required = false) String collectorKey) {
        Map<String, Object> body = mapOf(rawBody);
        if (rawBody instanceof List<?> list) {
            body = list.isEmpty() ? new LinkedHashMap<>() : mapOf(list.get(0));
        }
        String hostname = str(body.get("hostname")).trim();
        if (hostname.isEmpty()) {
            hostname = "unknown";
        }
        long serverTs = System.currentTimeMillis();
        List<String> degraded = new ArrayList<>();

        // 采集端无 JWT：租户取心跳 body；未传则用历史默认租户（现有采集端都没传，不能因此拒收）。
        // 显式传了但租户不存在/停用则直接 400，避免静默归到 i6000 掩盖配置错误。
        String rawTenant = str(body.get("tenant")).trim();
        String tenant = rawTenant.isEmpty() ? AgentView.DEFAULT_TENANT : rawTenant;
        if (!rawTenant.isEmpty()) {
            try {
                List<Integer> found = jdbc.queryForList(
                        "SELECT 1 FROM tenants WHERE code = ? AND enabled", Integer.class, rawTenant);
                if (found.isEmpty()) {
                    throw BizException.badRequest("租户「" + rawTenant + "」不存在或已停用");
                }
            } catch (BizException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                degraded.add("tenant-check: " + truncate(String.valueOf(ex.getMessage()), 120));
            }
        }

        // 当前 dummy 心跳不带 IP：以服务端真实观测到的连接对端为准，不造数据。
        // 经反向代理部署时采信 X-Forwarded-For 首跳；直连时用 TCP peer。
        String peerIp = xff != null && !xff.isBlank() ? xff.split(",")[0].trim() : request.getRemoteAddr();
        Map<String, Object> rec = heartbeats.write(tenant, hostname, body, serverTs, peerIp);

        try {
            jdbc.update("""
                    INSERT INTO agents (tenant_id, hostname, observed_ip, version, os,
                                        first_seen, last_seen, heartbeat_count)
                    VALUES (?, ?, ?, ?, ?, now(), now(), 1)
                    ON CONFLICT (tenant_id, hostname) DO NOTHING
                    """, tenant, hostname, peerIp, body.get("version"), body.get("os"));
            jdbc.update("""
                    UPDATE agents SET last_seen = now(), heartbeat_count = heartbeat_count + 1,
                        observed_ip = COALESCE(?, observed_ip),
                        version = COALESCE(?, version), os = COALESCE(?, os),
                        updated_at = now()
                     WHERE tenant_id = ? AND hostname = ?
                    """, peerIp, body.get("version"), body.get("os"), tenant, hostname);
        } catch (RuntimeException ex) {
            degraded.add("pg: " + truncate(String.valueOf(ex.getMessage()), 120));
        }
        if (!Boolean.TRUE.equals(rec.get("redis"))) {
            degraded.add("redis: " + str(rec.getOrDefault("redisError", "unavailable")));
        }

        // 采集器凭证的在线时间：心跳带上 X-Collector-Key，按 key_hash 反查 code 刷新 last_seen，
        // 否则「采集器管理」里永远是「从未上线」，还无法判断凭证是否真的在用。
        if (collectorKey != null && !collectorKey.isBlank()) {
            try {
                jdbc.update("UPDATE log_collectors SET last_seen = now() WHERE key_hash = ?",
                        sha256Hex(collectorKey.trim()));
            } catch (RuntimeException ex) {
                degraded.add("collector-seen: " + truncate(String.valueOf(ex.getMessage()), 120));
            }
        }

        List<Map<String, Object>> commands = new ArrayList<>();
        try {
            List<Map<String, Object>> pend = jdbc.queryForList("""
                    SELECT id, type, payload FROM agent_commands
                     WHERE tenant_id = ? AND hostname = ? AND status IN ('pending','delivered')
                     ORDER BY id LIMIT 5
                    """, tenant, hostname);
            for (Map<String, Object> c : pend) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", c.get("id"));
                item.put("type", c.get("type"));
                item.put("payload", Jsonb.map(c.get("payload")));
                commands.add(item);
            }
            if (!pend.isEmpty()) {
                List<Object> ids = new ArrayList<>();
                StringBuilder in = new StringBuilder();
                for (Map<String, Object> c : pend) {
                    if (in.length() > 0) {
                        in.append(",");
                    }
                    in.append("?");
                    ids.add(c.get("id"));
                }
                ids.add(tenant);
                ids.add(hostname);
                jdbc.update("UPDATE agent_commands SET status = 'delivered', "
                        + "delivered_at = COALESCE(delivered_at, now()) WHERE id IN (" + in
                        + ") AND tenant_id = ? AND hostname = ?", ids.toArray());
            }
        } catch (RuntimeException ex) {
            degraded.add("commands: " + truncate(String.valueOf(ex.getMessage()), 120));
        }

        if (degraded.isEmpty()) {
            // 采集端心跳很密，逐条 INFO 会把日志刷满：按「租户+主机」每 60 秒一条，
            // 带上期间累计次数；一旦下发指令就立刻打，保证运维动作可追溯。
            String hbKey = tenant + "|" + hostname;
            long[] state = HB_LOG_STATE.computeIfAbsent(hbKey, k -> new long[] {0L, 0L});
            boolean due;
            long hitCount;
            synchronized (state) {
                state[1]++;
                due = hbLogDue(serverTs, state[0], HB_LOG_INTERVAL_MS);
                hitCount = state[1];
                if (due || !commands.isEmpty()) {
                    state[0] = serverTs;
                    state[1] = 0L;
                }
            }
            if (!commands.isEmpty()) {
                log.info("心跳成功：主机 {}（租户 {}），下发指令 {} 条", hostname, tenant, commands.size());
            } else if (due) {
                log.info("心跳成功：主机 {}（租户 {}），近 {} 秒 {} 次心跳，无待下发指令",
                        hostname, tenant, Math.max(1, HB_LOG_INTERVAL_MS / 1000), hitCount);
            }
        } else {
            log.warn("心跳处理异常：主机 {}（租户 {}）部分步骤降级：{}",
                    hostname, tenant, truncate(String.join("; ", degraded), 200));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("hostname", hostname);
        out.put("tenant", tenant);
        out.put("serverTime", AgentView.toLocal(serverTs));
        out.put("serverTs", serverTs);
        out.put("clientTs", body.get("ts"));
        out.put("observedIp", peerIp);
        out.put("configVersion", serverTs / 1000);
        out.put("commands", commands);
        out.put("degraded", degraded);
        out.put("note", "心跳时间以服务端接收时刻为准；客户端 ts 仅留档（当前采集端为固定占位值）");
        return out;
    }

    // ==================================================================
    // Agent 列表 / 详情 / 维护
    // ==================================================================
    @GetMapping("/agents")
    public Map<String, Object> listAgents(@RequestParam(defaultValue = "") String keyword,
                                          @RequestParam(defaultValue = "") String version,
                                          @RequestParam(defaultValue = "") String status,
                                          @RequestParam(defaultValue = "") String region,
                                          @RequestParam(defaultValue = "1") int page,
                                          @RequestParam(defaultValue = "20") int pageSize,
                                          @RequestParam(required = false) String tenant,
                                          @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if (page < 1) {
            throw new BizException(422, "page 必须大于等于 1");
        }
        if (pageSize < 1 || pageSize > 200) {
            throw new BizException(422, "pageSize 必须在 1 到 200 之间");
        }
        Map<String, Object> data = buildAgents(effective);
        List<Map<String, Object>> items = mapsOf(data.get("items"));
        String kw = keyword.trim().toLowerCase();
        if (!kw.isEmpty()) {
            items.removeIf(x -> !str(x.get("hostname")).toLowerCase().contains(kw)
                    && !str(x.get("ip")).toLowerCase().contains(kw));
        }
        if (!version.isEmpty()) {
            items.removeIf(x -> !version.equals(str(x.get("version"))));
        }
        if (!status.isEmpty()) {
            items.removeIf(x -> !status.equals(str(x.get("status"))));
        }
        if (!region.isEmpty()) {
            items.removeIf(x -> !region.equals(str(x.get("region"))));
        }
        int total = items.size();
        int start = (page - 1) * pageSize;
        List<Map<String, Object>> paged = start >= total ? List.of()
                : items.subList(start, Math.min(start + pageSize, total));

        List<Object> all = listOf(data.get("items"));
        Set<String> versions = new LinkedHashSet<>();
        Set<String> regions = new LinkedHashSet<>();
        for (Object o : all) {
            Map<String, Object> x = mapOf(o);
            String v = str(x.get("version"));
            if (!v.isEmpty() && !"—".equals(v)) {
                versions.add(v);
            }
            String rg = str(x.get("region"));
            if (!rg.isEmpty() && !"—".equals(rg)) {
                regions.add(rg);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("page", page);
        out.put("pageSize", pageSize);
        out.put("items", paged);
        out.put("tenant", effective);
        out.put("stats", data.get("stats"));
        out.put("redis", data.get("redis"));
        out.put("updatedAt", data.get("updatedAt"));
        out.put("timeoutDefault", data.get("timeoutDefault"));
        out.put("fields", logStats.indexFields());
        out.put("fieldRoles", logStats.rolesFor(Map.of()));
        out.put("versions", new ArrayList<>(versions).stream().sorted().toList());
        out.put("regions", new ArrayList<>(regions).stream().sorted().toList());
        return out;
    }

    @GetMapping("/agents/{hostname}")
    public Map<String, Object> agentDetail(@PathVariable String hostname,
                                           @RequestParam(required = false) String tenant,
                                           @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("查看 Agent 详情需指定具体租户");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM agents WHERE tenant_id = ? AND hostname = ?", effective, hostname);
        if (rows.isEmpty()) {
            throw BizException.notFound("Agent 未注册");
        }
        Map<String, Object> row = rows.get(0);
        Map<String, Object> a = AgentView.rowToAgent(row);
        Map<String, Object> hb = heartbeats.read(effective, hostname);
        Map<String, Object> st = AgentView.deriveStatus(row, hb);
        Map<String, Object> ls = logStats.logStats(listOr(a.get("hostValues")),
                listOr(a.get("sourceKeys")), mapOf(a.get("fieldMap")));

        Map<String, Object> agent = new LinkedHashMap<>(a);
        agent.putAll(st);
        agent.putAll(AgentView.resolveIp(a, hb));
        Object lastHeartbeat = AgentView.toLocal(hb.get("lastTs"));
        agent.put("lastHeartbeat", lastHeartbeat == null ? a.get("lastSeen") : lastHeartbeat);
        agent.put("clientTs", hb.get("clientTs"));

        Map<String, Object> heartbeat = new LinkedHashMap<>();
        heartbeat.put("lastTs", hb.get("lastTs"));
        heartbeat.put("count", hb.get("count"));
        heartbeat.put("intervals", hb.getOrDefault("intervals", List.of()));
        heartbeat.put("redis", hb.get("redis"));
        heartbeat.put("clientTs", hb.get("clientTs"));
        heartbeat.put("note", "服务端接收时刻为准；clientTs 为采集端上报原值（当前是固定占位串）");

        List<Map<String, Object>> commands = new ArrayList<>();
        for (Map<String, Object> c : jdbc.queryForList(
                "SELECT * FROM agent_commands WHERE tenant_id = ? AND hostname = ? "
                        + "ORDER BY id DESC LIMIT 20", effective, hostname)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", c.get("id"));
            item.put("type", c.get("type"));
            item.put("payload", Jsonb.map(c.get("payload")));
            item.put("status", c.get("status"));
            item.put("taskId", c.get("task_id"));
            item.put("detail", c.get("detail"));
            item.put("createdAt", AgentView.toLocal(c.get("created_at")));
            item.put("deliveredAt", AgentView.toLocal(c.get("delivered_at")));
            item.put("ackedAt", AgentView.toLocal(c.get("acked_at")));
            commands.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("agent", agent);
        out.put("heartbeat", heartbeat);
        out.put("logStats", ls);
        out.put("samples", logStats.sampleLogs(listOr(a.get("hostValues")),
                listOr(a.get("sourceKeys")), mapOf(a.get("fieldMap")), 5));
        out.put("commands", commands);
        out.put("fields", logStats.indexFields());
        out.put("roles", logStats.rolesFor(mapOf(a.get("fieldMap"))));
        return out;
    }

    @PutMapping("/agents/{hostname}")
    public Map<String, Object> updateAgent(@PathVariable String hostname,
                                           @RequestBody(required = false) Map<String, Object> payload,
                                           @RequestParam(required = false) String tenant,
                                           @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("更新 Agent 需指定具体租户");
        }
        if (jdbc.queryForList("SELECT id FROM agents WHERE tenant_id = ? AND hostname = ?",
                effective, hostname).isEmpty()) {
            throw BizException.notFound("Agent 未注册");
        }
        Map<String, Object> body = payload == null ? Map.of() : payload;
        // 语义为整体替换（与 Python 的 AgentUpdate 一致）：未传字段即置空，不是局部合并
        jdbc.update("""
                UPDATE agents SET ip = ?, version = ?, region = ?, os = ?, status_override = ?,
                    heartbeat_timeout_sec = ?, host_values = ?::jsonb, source_keys = ?::jsonb,
                    field_map = ?::jsonb, config = ?::jsonb, tags = ?::jsonb, extra = ?::jsonb,
                    note = ?, updated_at = now()
                 WHERE tenant_id = ? AND hostname = ?
                """, body.get("ip"), body.get("version"), body.get("region"), body.get("os"),
                body.get("status_override"),
                body.get("heartbeat_timeout_sec") instanceof Number n ? n.intValue() : null,
                Jsonb.write(listOrStatic(body.get("host_values"))),
                Jsonb.write(listOrStatic(body.get("source_keys"))),
                Jsonb.write(mapOf(body.get("field_map"))),
                Jsonb.write(mapOf(body.get("config"))),
                Jsonb.write(listOrStatic(body.get("tags"))),
                Jsonb.write(mapOf(body.get("extra"))),
                body.get("note"), effective, hostname);
        logStats.clearRateCache();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("hostname", hostname);
        return out;
    }

    @PostMapping("/agents/{hostname}/command")
    public Map<String, Object> sendCommand(@PathVariable String hostname,
                                           @RequestBody(required = false) Map<String, Object> payload,
                                           @RequestParam(required = false) String tenant,
                                           @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("下发指令需指定具体租户");
        }
        if (jdbc.queryForList("SELECT id FROM agents WHERE tenant_id = ? AND hostname = ?",
                effective, hostname).isEmpty()) {
            throw BizException.notFound("Agent 未注册");
        }
        Map<String, Object> body = payload == null ? Map.of() : payload;
        String type = str(body.get("type"));
        if (type.isEmpty()) {
            type = "restart";
        }
        List<Long> ids = jdbc.queryForList("""
                INSERT INTO agent_commands (tenant_id, hostname, type, payload, detail)
                VALUES (?, ?, ?, ?::jsonb, ?) RETURNING id
                """, Long.class, effective, hostname, type,
                Jsonb.write(mapOf(body.get("payload"))), body.get("note"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("commandId", ids.get(0));
        out.put("status", "pending");
        out.put("note", "指令已进入队列，将在该 Agent 下一次心跳的响应中下发；确认状态以 Agent 回传 ack 为准");
        return out;
    }

    @PostMapping("/agents/{hostname}/status")
    public Map<String, Object> setStatus(@PathVariable String hostname,
                                         @RequestBody(required = false) Map<String, Object> payload,
                                         @RequestParam(required = false) String tenant,
                                         @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("变更 Agent 状态需指定具体租户");
        }
        if (jdbc.queryForList("SELECT id FROM agents WHERE tenant_id = ? AND hostname = ?",
                effective, hostname).isEmpty()) {
            throw BizException.notFound("Agent 未注册");
        }
        String value = str(mapOf(payload).get("status")).trim();
        jdbc.update("UPDATE agents SET status_override = ?, updated_at = now() "
                + "WHERE tenant_id = ? AND hostname = ?",
                value.isEmpty() ? null : value, effective, hostname);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("hostname", hostname);
        out.put("status", value.isEmpty() ? "正常" : value);
        return out;
    }

    @PostMapping("/commands/{commandId}/ack")
    public Map<String, Object> ackCommand(@PathVariable long commandId,
                                          @RequestBody(required = false) Map<String, Object> payload) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM agent_commands WHERE id = ?", commandId);
        if (rows.isEmpty()) {
            throw BizException.notFound("指令不存在");
        }
        Map<String, Object> body = payload == null ? Map.of() : payload;
        String status = "acked".equals(str(body.get("status"))) ? "acked" : "failed";
        jdbc.update("UPDATE agent_commands SET status = ?, detail = ?, acked_at = now() WHERE id = ?",
                status, body.get("detail"), commandId);
        Object tid = rows.get(0).get("task_id");
        if (tid instanceof Number n) {
            Long left = jdbc.queryForObject("SELECT COUNT(*) FROM agent_commands "
                    + "WHERE task_id = ? AND status NOT IN ('acked','failed')", Long.class, n.longValue());
            if (left != null && left == 0) {
                jdbc.update("UPDATE agent_upgrade_tasks SET status = 'completed', finished_at = now() "
                        + "WHERE id = ?", n.longValue());
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("commandId", commandId);
        out.put("status", status);
        return out;
    }

    // ==================================================================
    // 升级任务
    // ==================================================================
    @GetMapping("/upgrade-tasks")
    public Map<String, Object> listUpgradeTasks(@RequestParam(defaultValue = "10") int limit,
                                                @RequestParam(required = false) String tenant,
                                                @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if (limit < 1 || limit > 100) {
            throw new BizException(422, "limit 必须在 1 到 100 之间");
        }
        List<Map<String, Object>> rows;
        try {
            rows = "all".equals(effective)
                    ? jdbc.queryForList("SELECT * FROM agent_upgrade_tasks ORDER BY id DESC LIMIT ?", limit)
                    : jdbc.queryForList("SELECT * FROM agent_upgrade_tasks WHERE tenant_id = ? "
                            + "ORDER BY id DESC LIMIT ?", effective, limit);
        } catch (RuntimeException ex) {
            throw new BizException(503, "关系库不可用：" + ex.getMessage());
        }
        List<Map<String, Object>> tasks = new ArrayList<>();
        Map<String, Object> active = null;
        for (Map<String, Object> r : rows) {
            Map<String, Object> t = taskProgress(r);
            tasks.add(t);
            if (active == null && "running".equals(str(t.get("status")))) {
                active = t;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", tasks);
        out.put("active", active);
        out.put("total", tasks.size());
        return out;
    }

    @PostMapping("/upgrade-tasks")
    public ResponseEntity<Map<String, Object>> createUpgradeTask(
            @RequestBody(required = false) Map<String, Object> payload,
            @RequestParam(required = false) String tenant,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("创建升级任务需指定具体租户");
        }
        Map<String, Object> body = payload == null ? Map.of() : payload;
        String targetVersion = str(body.get("target_version")).trim();
        if (targetVersion.isEmpty()) {
            throw new BizException(422, "target_version 不能为空");
        }
        int concurrency = body.get("concurrency") instanceof Number n ? n.intValue() : 1;
        if (concurrency < 1 || concurrency > 50) {
            throw new BizException(422, "concurrency 必须在 1 到 50 之间");
        }
        String createdBy = str(body.get("created_by")).isEmpty() ? "黄金金" : str(body.get("created_by"));
        boolean skipOffline = body.get("skip_offline") == null
                || Boolean.parseBoolean(String.valueOf(body.get("skip_offline")));
        List<String> hostnames = new ArrayList<>();
        for (Object o : listOf(body.get("hostnames"))) {
            hostnames.add(String.valueOf(o));
        }

        List<Map<String, Object>> agents = mapsOf(buildAgents(effective).get("items"));
        List<Map<String, Object>> selected = new ArrayList<>();
        for (Map<String, Object> a : agents) {
            if (hostnames.isEmpty() || hostnames.contains(str(a.get("hostname")))) {
                selected.add(a);
            }
        }
        List<String> skipped = new ArrayList<>();
        if (skipOffline) {
            List<Map<String, Object>> kept = new ArrayList<>();
            for (Map<String, Object> a : selected) {
                if ("离线".equals(str(a.get("status")))) {
                    skipped.add(str(a.get("hostname")));
                } else {
                    kept.add(a);
                }
            }
            selected = kept;
        }
        if (selected.isEmpty()) {
            throw BizException.badRequest("没有可升级的在线 Agent");
        }
        List<Long> ids = jdbc.queryForList("""
                INSERT INTO agent_upgrade_tasks (tenant_id, target_version, concurrency, created_by, status, note)
                VALUES (?, ?, ?, ?, 'running', ?) RETURNING id
                """, Long.class, effective, targetVersion, concurrency, createdBy, body.get("note"));
        long taskId = ids.get(0);
        for (Map<String, Object> a : selected) {
            Map<String, Object> commandPayload = new LinkedHashMap<>();
            commandPayload.put("version", targetVersion);
            commandPayload.put("strategy", "rolling");
            commandPayload.put("resume", true);
            commandPayload.put("currentVersion", a.get("version"));
            jdbc.update("""
                    INSERT INTO agent_commands (tenant_id, hostname, type, payload, task_id, detail)
                    VALUES (?, ?, 'upgrade', ?::jsonb, ?, ?)
                    """, effective, a.get("hostname"), Jsonb.write(commandPayload), taskId, body.get("note"));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("taskId", taskId);
        out.put("targets", selected.size());
        out.put("skipped", skipped);
        out.put("note", "指令已入库；下次心跳会带出。当前采集端为原生 dummy 心跳，不回传 ack，确认进度需接入管控脚本后推进");
        return ResponseEntity.status(201).body(out);
    }

    @PostMapping("/upgrade-tasks/{taskId}/cancel")
    public Map<String, Object> cancelUpgradeTask(@PathVariable long taskId,
                                                 @RequestParam(required = false) String tenant,
                                                 @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("取消升级任务需指定具体租户");
        }
        List<Long> rows = jdbc.queryForList("""
                UPDATE agent_upgrade_tasks SET status = 'cancelled', finished_at = now()
                 WHERE id = ? AND tenant_id = ? RETURNING id
                """, Long.class, taskId, effective);
        if (rows.isEmpty()) {
            throw BizException.notFound("升级任务不存在");
        }
        jdbc.update("UPDATE agent_commands SET status = 'failed', detail = '任务已取消' "
                + "WHERE tenant_id = ? AND task_id = ? AND status IN ('pending','delivered')",
                effective, taskId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("taskId", taskId);
        out.put("status", "cancelled");
        return out;
    }

    private Map<String, Object> taskProgress(Map<String, Object> task) {
        List<Map<String, Object>> cmds = jdbc.queryForList(
                "SELECT * FROM agent_commands WHERE tenant_id = ? AND task_id = ? ORDER BY id",
                task.get("tenant_id"), task.get("id"));
        int total = cmds.size();
        int delivered = 0;
        int acked = 0;
        int failed = 0;
        List<Map<String, Object>> commands = new ArrayList<>();
        for (Map<String, Object> c : cmds) {
            String st = str(c.get("status"));
            if (Set.of("delivered", "acked", "failed").contains(st)) {
                delivered++;
            }
            if ("acked".equals(st)) {
                acked++;
            }
            if ("failed".equals(st)) {
                failed++;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", c.get("id"));
            item.put("hostname", c.get("hostname"));
            item.put("status", st);
            item.put("createdAt", AgentView.toLocal(c.get("created_at")));
            item.put("ackedAt", AgentView.toLocal(c.get("acked_at")));
            commands.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", task.get("id"));
        out.put("tenant", task.get("tenant_id"));
        out.put("targetVersion", task.get("target_version"));
        out.put("concurrency", task.get("concurrency"));
        out.put("createdBy", task.get("created_by"));
        out.put("status", task.get("status"));
        out.put("note", task.get("note"));
        out.put("createdAt", AgentView.toLocal(task.get("created_at")));
        out.put("finishedAt", AgentView.toLocal(task.get("finished_at")));
        out.put("total", total);
        out.put("delivered", delivered);
        out.put("acked", acked);
        out.put("failed", failed);
        // 进度按「已下发 / 已确认」两段统计：没有目标是 0%，不是 100%
        out.put("dispatchPct", total == 0 ? 0 : Math.round(delivered * 100.0 / total));
        out.put("ackPct", total == 0 ? 0 : Math.round(acked * 100.0 / total));
        out.put("commands", commands);
        return out;
    }

    // ==================================================================
    // 接入包
    // ==================================================================
    @PostMapping("/install-package")
    public ResponseEntity<byte[]> installPackage(@RequestBody(required = false) Map<String, Object> payload,
                                                 @RequestParam(required = false) String tenant,
                                                 @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("生成接入包需指定具体租户");
        }
        Map<String, Object> body = payload == null ? Map.of() : payload;
        String hostname = str(body.get("hostname")).trim();
        // 与 Python 一致：只挡空值与引号/反斜杠/换行，其余字符交给 safe_name 归一
        if (hostname.isEmpty() || hostname.contains("\"") || hostname.contains("\\")
                || hostname.contains("\n") || hostname.contains("\r")) {
            throw BizException.badRequest("主机名不能为空，且不能包含引号或换行");
        }

        AgentPackage.Params params = buildParams(body, effective, AgentView.toLocal(System.currentTimeMillis()));
        List<String> warnings = new ArrayList<>();
        String code = null;
        String key = null;
        boolean issued = false;

        String credential = str(body.get("credential"));
        if (credential.isEmpty()) {
            credential = "create";
        }
        if (!List.of("create", "existing", "none").contains(credential)) {
            throw new BizException(422, "credential 只能是 create / existing / none");
        }
        if ("create".equals(credential)) {
            Map<String, String> cred = issueCollector(hostname, effective);
            code = cred.get("code");
            key = cred.get("key");
            issued = true;
        } else if ("existing".equals(credential)) {
            key = safeCredential(str(body.get("collector_key")));
        } else {
            key = "REPLACE_ME_WITH_COLLECTOR_KEY";
            warnings.add("本包未携带有效凭证，必须替换 agent.env 里的 REPLACE_ME_WITH_COLLECTOR_KEY 才能上报");
        }

        boolean registerHost = body.get("register_host") == null
                || Boolean.parseBoolean(String.valueOf(body.get("register_host")));
        String ledger = "skipped";
        if ("host".equals(params.variant) && registerHost) {
            ledger = registerHostLedger(hostname, effective, auth);
            if ("failed".equals(ledger)) {
                warnings.add("主机台账登记失败：日志仍会被入口拒收，请管理员在数据源页补登记");
            } else if ("not_admin".equals(ledger)) {
                warnings.add("当前账号无台账维护权限：请管理员登记该主机，否则日志会被拒收");
            }
        } else if ("host".equals(params.variant)) {
            warnings.add("未登记主机台账：日志文件名必须为 <租户code>.log 才能归属");
        }

        params.collectorKey = key == null || key.isEmpty() ? "REPLACE_ME_WITH_COLLECTOR_KEY" : key;
        params.collectorCode = code;
        params.hostLedger = ledger;
        params.extraWarnings = warnings;

        byte[] blob;
        try {
            blob = AgentPackage.buildPackage(params);
        } catch (Exception ex) {
            // 打包失败时把刚签发的凭证撤掉，避免留下没被任何采集器使用的孤儿凭证
            if (issued && code != null) {
                revokeCollector(code);
            }
            throw new BizException(500, "接入包生成失败：" + ex.getMessage());
        }

        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"" + AgentPackage.packageName(params) + "\"");
        headers.set("X-Host-Ledger", ledger);
        headers.set("X-Package-Variant", params.variant);
        if (code != null) {
            headers.set("X-Collector-Code", code);
        }
        if (issued && key != null) {
            headers.set("X-Collector-Key", asciiHeaderSafe(key));
        }
        log.info("接入包已生成：主机 {}（租户 {}），形态 {}，台账 {}，凭证 {}",
                hostname, effective, params.variant, ledger, code == null ? "未签发" : code);
        return ResponseEntity.ok().headers(headers)
                .contentType(MediaType.parseMediaType("application/gzip")).body(blob);
    }

    @GetMapping("/install-config")
    public ResponseEntity<byte[]> installConfig(@RequestParam(defaultValue = "new-host") String hostname,
                                                @RequestParam(required = false) String tenant,
                                                @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        String effective = security.resolveTenant(identity, tenant);
        if ("all".equals(effective)) {
            throw BizException.badRequest("生成安装配置需指定具体租户");
        }
        // Python 的 /install-config 对 hostname 不做校验，原样进模板（兼容旧调用）
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("hostname", hostname);
        body.put("variant", "host");
        body.put("credential", "none");
        body.put("register_host", false);
        body.put("app_name", "");
        AgentPackage.Params params = buildParams(body, effective, AgentView.toLocal(System.currentTimeMillis()));
        params.extraWarnings = List.of("单文件模式不含 parsers.conf 与凭证；正式接入请下载接入包");
        String text = AgentPackage.renderConf(params);
        String fname = "fluent-bit-" + AgentPackage.safeName(hostname) + ".conf";
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fname + "\"");
        return ResponseEntity.ok().headers(headers)
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .body(text.getBytes(StandardCharsets.UTF_8));
    }

    private AgentPackage.Params buildParams(Map<String, Object> body, String tenant, String generatedAt) {
        AgentPackage.Params p = new AgentPackage.Params();
        p.hostname = str(body.get("hostname")).trim();
        p.tenant = tenant;
        p.variant = str(body.get("variant")).isEmpty() ? "host" : str(body.get("variant"));
        if (!List.of("host", "container").contains(p.variant)) {
            throw new BizException(422, "variant 只能是 host 或 container");
        }
        p.multiline = str(body.get("multiline")).isEmpty() ? "ruilog-java" : str(body.get("multiline"));
        if ("container".equals(p.variant)
                && !List.of("ruilog-java", "ruilog-go", "ruilog-python", "none").contains(p.multiline)) {
            throw BizException.badRequest("multiline 只支持 ruilog-java / ruilog-go / ruilog-python / none");
        }
        String uri = str(body.get("ingest_uri")).trim();
        p.ingestUri = uri.isEmpty() ? "/ingest/collector" : uri;
        if (!p.ingestUri.startsWith("/") || p.ingestUri.contains(" ")) {
            throw BizException.badRequest("上报路径必须以 / 开头且不含空格");
        }
        p.ingestHost = endpointHost(str(body.get("ingest_host")).isEmpty()
                ? "ingest-service" : str(body.get("ingest_host")), "平台接入地址");
        p.agentHost = endpointHost(str(body.get("agent_host")).isEmpty()
                ? "agent-service" : str(body.get("agent_host")), "管控心跳地址");
        p.ingestPort = port(body.get("ingest_port"), 8000);
        p.agentPort = port(body.get("agent_port"), 8000);
        p.appName = cleanToken(str(body.get("app_name")), "app_name");
        // Record 值以空格分隔，应用名/集群 ID 里出现空白会把配置拆坏
        p.clusterId = cleanToken(str(body.get("cluster_id")), "cluster_id");
        if (p.clusterId.isEmpty()) {
            p.clusterId = "default";
        }
        p.appLogJson = orDefault(body.get("app_log_json"), "/var/log/app/*.json");
        p.appLogText = orDefault(body.get("app_log_text"), "/var/log/app/*.log");
        p.syslogPath = orDefault(body.get("syslog_path"), "/var/log/syslog");
        p.nginxAccessPath = orDefault(body.get("nginx_access_path"), "/var/log/nginx/access.log");
        p.nginxErrorPath = orDefault(body.get("nginx_error_path"), "/var/log/nginx/error.log");
        p.containerLogGlob = orDefault(body.get("container_log_glob"), "/var/log/containers/*.log");
        p.generatedAt = generatedAt;
        p.version = FLUENTBIT_VERSION;
        return p;
    }

    /**
     * 只接受主机名或 IP。
     *
     * <p>Fluent Bit 的 Host 字段放不下 http:// 或路径：整段会被当成主机名，
     * 症状是 DNS 解析失败且日志里看不出原因。这里前置拦掉并给出人话提示。
     */
    private static String endpointHost(String value, String field) {
        String host = value == null ? "" : value.trim();
        if (host.isEmpty() || host.contains("://") || host.contains("/")
                || host.contains(" ") || host.contains("\t")) {
            throw BizException.badRequest(field + " 只填主机名或 IP（不要带 http:// 或路径）");
        }
        return host;
    }

    private static int port(Object value, int fallback) {
        int v = value instanceof Number n ? n.intValue() : fallback;
        if (v < 1 || v > 65535) {
            throw new BizException(422, "端口必须在 1 到 65535 之间");
        }
        return v;
    }

    private static String cleanToken(String value, String field) {
        if (value.isEmpty()) {
            return "";
        }
        if (value.length() > 64 || value.matches(".*[\\s\"'].*")) {
            throw new BizException(422, field + " 不能为空且不能包含空白、引号");
        }
        return value;
    }

    private static String orDefault(Object value, String fallback) {
        String v = str(value).trim();
        return v.isEmpty() ? fallback : v;
    }

    /** 凭证只能由 ASCII 可见字符组成：非 ASCII header 会让网关直接 500，换行会破坏 env 结构。 */
    private static String safeCredential(String key) {
        String k = key == null ? "" : key.trim();
        if (k.isEmpty()) {
            throw BizException.badRequest("使用已有凭证时 collector_key 不能为空");
        }
        for (char c : k.toCharArray()) {
            if (c < 33 || c > 126) {
                throw BizException.badRequest("采集器凭证只能是 ASCII 可见字符");
            }
        }
        return k;
    }

    private static String asciiHeaderSafe(String value) {
        StringBuilder sb = new StringBuilder();
        for (char c : value.toCharArray()) {
            sb.append(c >= 32 && c < 127 ? c : '?');
        }
        return sb.toString();
    }

    // ==================================================================
    // 采集器凭证 / 主机台账
    // ==================================================================
    @GetMapping("/collector-credentials")
    public Map<String, Object> listCollectorCredentials(
            @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        if (!security.isAdmin(identity)) {
            throw BizException.forbidden("仅平台管理员可查看采集器凭证台账");
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT id, code, name, tenant_allow, last_seen, created_at
                  FROM log_collectors ORDER BY id DESC
                """)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", r.get("id"));
            item.put("code", r.get("code"));
            item.put("name", r.get("name"));
            item.put("tenantAllow", Jsonb.list(r.get("tenant_allow")));
            item.put("lastSeen", AgentView.toLocal(r.get("last_seen")));
            item.put("createdAt", AgentView.toLocal(r.get("created_at")));
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        return out;
    }

    @DeleteMapping("/collector-credentials/{code}")
    public Map<String, Object> removeCollectorCredential(@PathVariable String code,
                                                         @RequestHeader(value = "Authorization", required = false) String auth) {
        TenantSecurity.Identity identity = security.currentIdentity(auth);
        if (!security.isAdmin(identity)) {
            throw BizException.forbidden("仅平台管理员可撤销采集器凭证");
        }
        if (!revokeCollector(code)) {
            throw BizException.notFound("凭证不存在或已撤销");
        }
        log.warn("采集器凭证已撤销：{}，使用它的采集器会立即 401", code);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("code", code);
        out.put("message", "凭证已撤销，使用它的采集器会立即 401");
        return out;
    }

    /**
     * 签发一把采集器凭证，落库时只存 hash。
     *
     * <p>返回的明文只在这里出现一次（随下载响应头回给前端），库里查不回来——
     * 所以「撤销重发」是泄露后的唯一补救路径。code 带随机后缀，
     * 重复给同一台主机下载不会覆盖掉别人正在用的凭证。
     */
    private Map<String, String> issueCollector(String hostname, String tenant) {
        String suffix = hex6();
        String safe = AgentPackage.safeName(hostname).toLowerCase();
        if (safe.length() > 40) {
            safe = safe.substring(0, 40);
        }
        String code = "agent-" + safe + "-" + suffix;
        byte[] raw = new byte[24];
        RANDOM.nextBytes(raw);
        String key = "rk_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        jdbc.update("""
                INSERT INTO log_collectors (code, name, tenant_allow, key_hash)
                VALUES (?, ?, ?::jsonb, ?)
                """, code, hostname + " 接入包", Jsonb.write(List.of(tenant)), sha256Hex(key));
        Map<String, String> out = new LinkedHashMap<>();
        out.put("code", code);
        out.put("key", key);
        return out;
    }

    private boolean revokeCollector(String code) {
        List<Integer> rows = jdbc.queryForList(
                "SELECT 1 FROM log_collectors WHERE code = ?", Integer.class, code);
        if (rows.isEmpty()) {
            return false;
        }
        jdbc.update("DELETE FROM log_collectors WHERE code = ?", code);
        return true;
    }

    /**
     * 把目标主机写进 ingest-service 的 hosts 台账。
     *
     * <p>返回值只用于 README 与响应头（ASCII）：ok / not_admin / failed / skipped。
     * 台账是「采得到」到「落得进」之间最容易漏的一环：不登记，host 字段就归属不出来，
     * 日志会在入口被拒收。
     */
    private String registerHostLedger(String host, String tenant, String authorization) {
        if (authorization == null || authorization.isBlank()) {
            return "failed";
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("host", host);
            body.put("tenant", tenant);
            body.put("env", "prod");
            body.put("note", "由 Agent 管理 · 下载接入配置自动登记");
            HttpRequest req = HttpRequest.newBuilder(URI.create(AGENT_INGEST_URL + "/hosts"))
                    .timeout(Duration.ofSeconds(4))
                    .header("Authorization", authorization)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                return "ok";
            }
            if (resp.statusCode() == 403) {
                return "not_admin";
            }
            log.warn("主机台账登记被拒：HTTP {}，{}", resp.statusCode(), truncate(resp.body(), 120));
            return "failed";
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("主机台账登记失败：InterruptedException");
            return "failed";
        } catch (Exception ex) {
            log.warn("主机台账登记失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            return "failed";
        }
    }

    // ==================================================================
    // 主机聚合
    // ==================================================================
    private Map<String, Object> buildAgents(String tenant) {
        List<Map<String, Object>> rows;
        try {
            rows = "all".equals(tenant)
                    ? jdbc.queryForList("SELECT * FROM agents ORDER BY tenant_id, hostname")
                    : jdbc.queryForList("SELECT * FROM agents WHERE tenant_id = ? ORDER BY hostname", tenant);
        } catch (RuntimeException ex) {
            throw new BizException(503, "关系库不可用：" + ex.getMessage());
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> a = AgentView.rowToAgent(r);
            String tenantCode = str(a.get("tenant"));
            String hostname = str(a.get("hostname"));
            Map<String, Object> hb = heartbeats.read(tenantCode, hostname);
            Map<String, Object> st = AgentView.deriveStatus(r, hb);
            Map<String, Object> ls = logStats.logStats(listOrStatic(a.get("hostValues")),
                    listOrStatic(a.get("sourceKeys")), mapOf(a.get("fieldMap")));
            Map<String, Object> item = new LinkedHashMap<>(a);
            item.putAll(st);
            item.putAll(AgentView.resolveIp(a, hb));
            Object lastHeartbeat = AgentView.toLocal(hb.get("lastTs"));
            item.put("lastHeartbeat", lastHeartbeat == null ? a.get("lastSeen") : lastHeartbeat);
            item.put("lastHeartbeatTs", hb.get("lastTs"));
            item.put("clientTs", hb.get("clientTs"));
            item.put("redis", Boolean.TRUE.equals(hb.get("redis")));
            item.put("rate", ls.get("rate"));
            item.put("last5min", ls.get("last5min"));
            item.put("last24h", ls.get("last24h"));
            item.put("coverageHosts", ls.get("hosts"));
            item.put("coverageSources", ls.get("sources"));
            item.put("rateNote", ls.get("note"));
            item.put("rateScope", ls.get("scope"));
            item.put("roles", logStats.rolesFor(mapOf(a.get("fieldMap"))));
            items.add(item);
        }
        items.sort((x, y) -> {
            int rx = AgentView.STATUS_RANK.getOrDefault(str(x.get("status")), 9);
            int ry = AgentView.STATUS_RANK.getOrDefault(str(y.get("status")), 9);
            if (rx != ry) {
                return Integer.compare(rx, ry);
            }
            return str(x.get("hostname")).compareTo(str(y.get("hostname")));
        });
        int online = 0;
        int offline = 0;
        int warning = 0;
        int maintain = 0;
        double totalRate = 0;
        for (Map<String, Object> x : items) {
            switch (str(x.get("status"))) {
                case "运行中" -> online++;
                case "离线" -> offline++;
                case "告警中" -> warning++;
                case "维护中" -> maintain++;
                default -> {
                }
            }
            if (x.get("rate") instanceof Number n) {
                totalRate += n.doubleValue();
            }
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total", items.size());
        stats.put("online", online);
        stats.put("offline", offline);
        stats.put("warning", warning);
        stats.put("maintain", maintain);
        stats.put("totalRate", Math.round(totalRate * 100) / 100.0);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("stats", stats);
        out.put("redis", heartbeats.available());
        out.put("updatedAt", AgentView.toLocal(System.currentTimeMillis()));
        out.put("timeoutDefault", AgentView.DEFAULT_TIMEOUT_SEC);
        return out;
    }

    // ==================================================================
    // 工具
    // ==================================================================
    private static String hex6() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            sb.append(String.format("%02x", RANDOM.nextInt(256)));
        }
        return sb.toString();
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private static String env(String name, String fallback) {
        return Config.get(name, fallback);
    }

    /** 心跳日志是否到点：首次（lastMs=0）立即打；间隔配 0 表示不限流。 */
    static boolean hbLogDue(long nowMs, long lastMs, long intervalMs) {
        if (intervalMs <= 0 || lastMs <= 0) {
            return true;
        }
        return nowMs - lastMs >= intervalMs;
    }

    private static long longOf(String text, long fallback) {
        try {
            return Long.parseLong(text == null ? "" : text.trim());
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private static String truncate(String text, int max) {
        String t = text == null ? "" : text;
        return t.length() > max ? t.substring(0, max) : t;
    }

    static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> mapOf(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    static List<Object> listOf(Object v) {
        return v instanceof List<?> l ? (List<Object>) l : new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> mapsOf(Object v) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : listOf(v)) {
            if (o instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    static List<String> listOrStatic(Object v) {
        List<String> out = new ArrayList<>();
        for (Object o : listOf(v)) {
            out.add(String.valueOf(o));
        }
        return out;
    }

    static List<String> listOr(Object v) {
        return listOrStatic(v);
    }
}
