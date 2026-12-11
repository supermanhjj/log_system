package com.nari.ruilog.common.db;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * jsonb 列的读取工具。
 *
 * <p>pgjdbc 把 jsonb 取成 PGobject（不是 String，也不是 Map），直接序列化会变成
 * {"type":"jsonb","value":"..."} 这种前端无法消费的形状；服务里又不能依赖 PGobject 类型
 * （GaussDB 驱动与标准驱动不是同一个类），因此统一按"能 toString 出 JSON 文本"处理。
 */
public final class Jsonb {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Jsonb() {
    }

    public static String text(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof CharSequence cs) {
            return cs.toString();
        }
        // PGobject.toString() 返回的就是 jsonb 原文
        return String.valueOf(value);
    }

    public static Map<String, Object> map(Object value) {
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        String s = text(value).trim();
        if (s.isEmpty()) {
            return new LinkedHashMap<>();
        }
        try {
            return MAPPER.readValue(s, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    public static List<Object> list(Object value) {
        String s = text(value).trim();
        if (s.isEmpty()) {
            return List.of();
        }
        try {
            return MAPPER.readValue(s, new TypeReference<List<Object>>() {
            });
        } catch (Exception ex) {
            return List.of();
        }
    }

    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception ex) {
            throw new IllegalStateException("JSON 序列化失败", ex);
        }
    }
}
