package com.nari.ruilog.agent.web;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 心跳缓存（Redis）。写失败不抛异常，只在结果里标 redis=false，
 * 由调用方降级到 PG last_seen —— 缓存故障不能让采集端心跳接口跟着失败。
 */
@Component
public class HeartbeatStore {

    private static final Logger log = LoggerFactory.getLogger(HeartbeatStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration TTL = Duration.ofDays(7);

    private final StringRedisTemplate redis;

    public HeartbeatStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 主机名可跨租户重复，缓存键必须带租户，否则同名主机互相覆盖。 */
    static String hbKey(String tenant, String hostname) {
        return "logsys:agent:hb:" + tenant + ":" + hostname;
    }

    private static String countKey(String tenant, String hostname) {
        return "logsys:agent:count:" + tenant + ":" + hostname;
    }

    private static String recentKey(String tenant, String hostname) {
        return "logsys:agent:recent:" + tenant + ":" + hostname;
    }

    public Map<String, Object> write(String tenant, String hostname, Map<String, Object> body,
                                     long serverTs, String peerIp) {
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("ts", serverTs);
        rec.put("version", body.get("version"));
        rec.put("ip", body.get("ip"));
        rec.put("peerIp", peerIp);
        rec.put("clientTs", body.get("ts"));
        rec.put("clientStatus", body.get("status"));
        try {
            String hb = hbKey(tenant, hostname);
            redis.opsForValue().set(hb, MAPPER.writeValueAsString(rec), TTL);
            redis.opsForValue().increment(countKey(tenant, hostname));
            redis.opsForList().leftPush(recentKey(tenant, hostname), String.valueOf(serverTs));
            redis.opsForList().trim(recentKey(tenant, hostname), 0, 19);
            redis.expire(recentKey(tenant, hostname), TTL);
            rec.put("redis", true);
        } catch (Exception ex) {
            rec.put("redis", false);
            rec.put("redisError", truncate(String.valueOf(ex.getMessage()), 120));
            log.warn("心跳写 Redis 失败，已降级到关系库：主机 {}（租户 {}）：{}", hostname, tenant, rec.get("redisError"));
        }
        return rec;
    }

    public Map<String, Object> read(String tenant, String hostname) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lastTs", null);
        out.put("count", 0);
        out.put("intervals", new ArrayList<>());
        out.put("redis", false);
        try {
            String raw = redis.opsForValue().get(hbKey(tenant, hostname));
            if (raw != null && !raw.isEmpty()) {
                Map<String, Object> parsed = MAPPER.readValue(raw,
                        new TypeReference<LinkedHashMap<String, Object>>() {
                        });
                out.putAll(parsed);
                out.put("lastTs", parsed.get("ts"));
            }
            String count = redis.opsForValue().get(countKey(tenant, hostname));
            out.put("count", count == null ? 0 : Long.parseLong(count));
            List<String> recent = redis.opsForList().range(recentKey(tenant, hostname), 0, 19);
            List<Double> intervals = new ArrayList<>();
            if (recent != null) {
                long[] ts = new long[recent.size()];
                for (int i = 0; i < recent.size(); i++) {
                    ts[i] = Long.parseLong(recent.get(i));
                }
                for (int i = 0; i < Math.min(ts.length - 1, 9); i++) {
                    intervals.add(Math.round((ts[i] - ts[i + 1]) / 100.0) / 10.0);
                }
            }
            out.put("intervals", intervals);
            out.put("redis", true);
        } catch (Exception ex) {
            out.put("redisError", truncate(String.valueOf(ex.getMessage()), 120));
        }
        return out;
    }

    public boolean available() {
        try {
            String pong = redis.getConnectionFactory().getConnection().ping();
            return pong != null;
        } catch (Exception ex) {
            return false;
        }
    }

    private static String truncate(String text, int max) {
        String t = text == null ? "" : text;
        return t.length() > max ? t.substring(0, max) : t;
    }
}
