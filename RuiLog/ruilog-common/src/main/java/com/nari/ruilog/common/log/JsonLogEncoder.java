package com.nari.ruilog.common.log;

import ch.qos.logback.classic.Level;
import ch.qos.logback.core.encoder.EncoderBase;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 单行 JSON 日志编码器，字段口径与 Python 版 {@code services/log_setup.py} 对齐。
 *
 * <p>为什么不用 Spring 默认文本格式：平台自身的日志也要被本平台采集和检索，
 * 文本格式只能靠采集端正则硬解，换个包名/线程名就解析失败。这里直接输出
 * 固定字段 JSON，采集端只补 host/tenant，不再做文本解析。
 *
 * <p>字段：ts / level / service / host / logger / trace_id / tenant_id / message，
 * 业务埋点通过 MDC 追加 event、duration_ms、path、status 等；异常额外带
 * error.type / error.detail / error.stack。
 */
public class JsonLogEncoder extends EncoderBase<ILoggingEvent> {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX").withZone(ZoneId.systemDefault());
    // SERVICE_NAME 决定启动哪个 jar，必须保持部署单元名；LOG_SERVICE_NAME 只改日志里的
    // service 字段（采集侧 source = service），用于同一镜像拆出的不同角色各自成源。
    private static final String SERVICE = resolve("LOG_SERVICE_NAME", resolve("SERVICE_NAME", "ruilog-service"));
    private static final String HOST = resolveHost();

    @Override
    public byte[] headerBytes() {
        return null;
    }

    @Override
    public byte[] footerBytes() {
        return null;
    }

    @Override
    public byte[] encode(ILoggingEvent event) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ts", TS_FMT.format(Instant.ofEpochMilli(event.getTimeStamp())));
        payload.put("level", levelName(event.getLevel()));
        payload.put("service", SERVICE);
        payload.put("host", HOST);
        payload.put("logger", event.getLoggerName());
        payload.put("trace_id", mdc(event, "trace_id"));
        payload.put("tenant_id", mdc(event, "tenant_id"));
        payload.put("message", event.getFormattedMessage());

        // 业务埋点字段：调用方用 MDC.put("event", ...) 追加，直接拍平到顶层，
        // 与 Python 版 extra={...} 的落库结构一致。
        Map<String, String> mdc = event.getMDCPropertyMap();
        if (mdc != null) {
            for (Map.Entry<String, String> e : mdc.entrySet()) {
                String k = e.getKey();
                if ("trace_id".equals(k) || "tenant_id".equals(k)) {
                    continue;
                }
                if (payload.containsKey(k)) {
                    continue;
                }
                payload.put(k, e.getValue());
            }
        }

        IThrowableProxy tp = event.getThrowableProxy();
        if (tp != null) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("type", tp.getClassName());
            error.put("detail", truncate(tp.getMessage(), 500));
            error.put("stack", tail(ThrowableProxyUtil.asString(tp), 2000));
            payload.put("error", error);
        }

        try {
            return (MAPPER.writeValueAsString(payload) + "\n").getBytes(StandardCharsets.UTF_8);
        } catch (Exception ex) {
            // 序列化失败不能把日志通道搞断：退回一条最小可读行
            return ("{\"level\":\"ERROR\",\"service\":\"" + SERVICE
                    + "\",\"message\":\"日志序列化失败：" + ex.getClass().getSimpleName() + "\"}\n")
                    .getBytes(StandardCharsets.UTF_8);
        }
    }

    /** Python 版用 WARNING，平台按 WARN 归并；这里保持一致，避免同一含义两种级别名。 */
    private static String levelName(Level level) {
        return level == Level.WARN ? "WARNING" : level.toString();
    }

    private static String mdc(ILoggingEvent event, String key) {
        Map<String, String> mdc = event.getMDCPropertyMap();
        if (mdc == null) {
            return "-";
        }
        String v = mdc.get(key);
        return v == null || v.isBlank() ? "-" : v;
    }

    private static String resolve(String key, String fallback) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) {
            v = System.getProperty(key);
        }
        if (v == null || v.isBlank()) {
            v = System.getProperty("spring.application.name");
        }
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    private static String resolveHost() {
        String v = System.getenv("HOSTNAME");
        if (v != null && !v.isBlank()) {
            return v.trim();
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception ex) {
            return "-";
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String v = s.replace("\r", "").trim();
        return v.length() <= max ? v : v.substring(0, max);
    }

    private static String tail(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(s.length() - max);
    }

    @Override
    public String toString() {
        return "JsonLogEncoder(" + SERVICE.toLowerCase(Locale.ROOT) + ")";
    }
}
