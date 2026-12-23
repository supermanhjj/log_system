package com.nari.ruilog.search.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.common.web.BizException;

/**
 * 在线游标翻页（search_after + PIT）的无状态游标令牌和能力判断。
 *
 * <p>游标只携带分页位置、PIT id 与查询指纹，不保存服务端会话；令牌绑定租户和当前查询条件，
 * 并用 JWT 密钥做 HMAC 签名，防止跨租户复用、篡改或换了条件仍沿用旧游标。ES 版本差异只在能力判断与 tiebreaker 上体现：
 * <ul>
 *   <li>ES ≥ 7.12（含 8.x）：PIT + {@code _shard_doc} 作为稳定 tiebreaker；</li>
 *   <li>ES 7.10 / 7.11：PIT + {@code _id}（7.x 仍允许，8.x 才禁用）；</li>
 *   <li>ES &lt; 7.10：无 PIT，退化为纯 search_after + {@code _id}。</li>
 * </ul>
 */
final class SearchCursor {

    private static final int VERSION = 1;
    private static final int MAX_TOKEN_LENGTH = 16 * 1024;
    private static final Pattern VERSION_PATTERN = Pattern.compile("^(\\d+)\\.(\\d+)");

    private SearchCursor() {
    }

    record Capabilities(boolean pit, boolean shardDoc) {
    }

    record State(String tenant, String fingerprint, String pitId, List<Object> after,
                 int page, long total, String totalRelation, boolean fulltext, boolean legacy) {
    }

    static Capabilities capabilities(String version) {
        if (version == null || version.isBlank()) {
            // 拿不到版本时先按现代 ES 尝试 PIT；不支持时由调用方降级为纯 search_after
            return new Capabilities(true, true);
        }
        Matcher m = VERSION_PATTERN.matcher(version.trim());
        if (!m.find()) {
            return new Capabilities(true, true);
        }
        int major;
        int minor;
        try {
            major = Integer.parseInt(m.group(1));
            minor = Integer.parseInt(m.group(2));
        } catch (NumberFormatException ex) {
            return new Capabilities(true, true);
        }
        if (major >= 8) {
            return new Capabilities(true, true);
        }
        if (major == 7) {
            return new Capabilities(minor >= 10, minor >= 12);
        }
        return new Capabilities(false, false);
    }

    /** 查询指纹：租户 + 时间范围 + 过滤条件 + 排序 + 每页条数，和页码/游标位置无关。 */
    static String fingerprint(String tenant, Map<String, Object> timeRange, Map<String, Object> filters,
                              Map<String, Object> sort, int pageSize) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("tenant", tenant == null ? "" : tenant);
        root.put("timeRange", timeRange == null ? Map.of() : timeRange);
        root.put("filters", filters == null ? Map.of() : filters);
        root.put("sort", sort == null ? Map.of() : sort);
        root.put("pageSize", pageSize);
        StringBuilder sb = new StringBuilder();
        canonical(root, sb);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("游标指纹计算失败", ex);
        }
    }

    static String encode(State state, JwtService jwt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("v", VERSION);
        m.put("tenant", state.tenant());
        m.put("fp", state.fingerprint());
        m.put("pit", state.pitId() == null ? "" : state.pitId());
        m.put("after", state.after() == null ? List.of() : state.after());
        m.put("page", state.page());
        m.put("total", state.total());
        m.put("rel", state.totalRelation() == null ? "eq" : state.totalRelation());
        m.put("fulltext", state.fulltext());
        m.put("legacy", state.legacy());
        String json = SearchController.JsonBridge.write(m);
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
        return payload + "." + jwt.signB64(payload);
    }

    static State decode(String token, JwtService jwt) {
        if (token == null || token.isBlank()) {
            throw BizException.badRequest("分页游标不能为空");
        }
        String trimmed = token.trim();
        if (trimmed.length() > MAX_TOKEN_LENGTH) {
            throw invalid();
        }
        int dot = trimmed.indexOf('.');
        if (dot <= 0 || dot != trimmed.lastIndexOf('.') || dot == trimmed.length() - 1) {
            throw invalid();
        }
        String payload = trimmed.substring(0, dot);
        String signature = trimmed.substring(dot + 1);
        if (!jwt.verifyB64(payload, signature)) {
            throw invalid();
        }
        Map<String, Object> m;
        try {
            byte[] raw = Base64.getUrlDecoder().decode(payload);
            m = SearchController.JsonBridge.readMap(new String(raw, StandardCharsets.UTF_8));
        } catch (RuntimeException ex) {
            throw invalid();
        }
        int version = intField(m.get("v"), -1);
        String tenant = text(m.get("tenant"));
        String fp = text(m.get("fp"));
        int page = intField(m.get("page"), -1);
        if (version != VERSION || tenant.isEmpty() || fp.isEmpty() || page < 1) {
            throw invalid();
        }
        List<Object> after = new ArrayList<>();
        Object rawAfter = m.get("after");
        if (rawAfter instanceof Collection<?> col) {
            after.addAll(col);
        }
        long total = longField(m.get("total"), 0L);
        String rel = text(m.get("rel"));
        if (!"gte".equals(rel)) {
            rel = "eq";
        }
        boolean fulltext = Boolean.TRUE.equals(m.get("fulltext")) || "true".equalsIgnoreCase(text(m.get("fulltext")));
        boolean legacy = Boolean.TRUE.equals(m.get("legacy")) || "true".equalsIgnoreCase(text(m.get("legacy")));
        return new State(tenant, fp, text(m.get("pit")), after, page, total, rel, fulltext, legacy);
    }

    private static BizException invalid() {
        return BizException.badRequest("分页游标无效，请重新查询");
    }

    private static void canonical(Object value, StringBuilder sb) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Map<?, ?> map) {
            List<String> keys = new ArrayList<>();
            for (Object k : map.keySet()) {
                keys.add(String.valueOf(k));
            }
            keys.sort(String::compareTo);
            sb.append('{');
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                String key = keys.get(i);
                sb.append(SearchController.JsonBridge.write(key)).append(':');
                Object v = null;
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (key.equals(String.valueOf(e.getKey()))) {
                        v = e.getValue();
                        break;
                    }
                }
                canonical(v, sb);
            }
            sb.append('}');
        } else if (value instanceof Collection<?> col) {
            sb.append('[');
            boolean first = true;
            for (Object item : col) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                canonical(item, sb);
            }
            sb.append(']');
        } else if (value instanceof Number || value instanceof Boolean) {
            sb.append(value);
        } else {
            sb.append(SearchController.JsonBridge.write(String.valueOf(value)));
        }
    }

    private static String text(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static int intField(Object v, int fallback) {
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private static long longField(Object v, long fallback) {
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (RuntimeException ex) {
            return fallback;
        }
    }
}