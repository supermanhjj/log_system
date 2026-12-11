package com.nari.ruilog.ingest.util;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/** JSON 序列化统一入口：响应体按 Map 组装，键顺序与 Python 版一致。 */
public final class Json {

    public static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private Json() {
    }

    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("JSON 序列化失败", ex);
        }
    }

    /** 缩进 2 空格输出：导出文件与 Python json.dumps(indent=2) 的观感一致。 */
    public static String pretty(Object value) {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("JSON 序列化失败", ex);
        }
    }

    public static Map<String, Object> readMap(String text) {
        try {
            return MAPPER.readValue(text, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception ex) {
            throw new IllegalStateException("JSON 解析失败", ex);
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> mapOf(Object value) {
        if (value instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return readMap(s);
            } catch (RuntimeException ex) {
                return new LinkedHashMap<>();
            }
        }
        return new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    public static List<Object> listOf(Object value) {
        if (value instanceof List<?> list) {
            return (List<Object>) list;
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return MAPPER.readValue(s, new TypeReference<List<Object>>() {
                });
            } catch (Exception ex) {
                return List.of();
            }
        }
        return List.of();
    }

    public static Object readAny(String text) {
        try {
            return MAPPER.readValue(text, Object.class);
        } catch (Exception ex) {
            return null;
        }
    }
}
