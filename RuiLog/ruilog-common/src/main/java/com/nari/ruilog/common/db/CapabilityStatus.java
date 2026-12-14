package com.nari.ruilog.common.db;

/**
 * 数据库能力三态。
 *
 * <p>不用 boolean 的原因：探测失败可能是"数据库不支持"，也可能是"没权限建临时表"、
 * "连接超时"、"返回了看不懂的错误"。后者推断成"不支持"会让平台白白降级，
 * 推断成"支持"又会在真正执行时炸，所以必须留一个 {@link #UNKNOWN}。
 */
public enum CapabilityStatus {
    SUPPORTED,
    UNSUPPORTED,
    UNKNOWN;

    public static CapabilityStatus parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return UNKNOWN;
        }
        String v = raw.trim().toUpperCase();
        if ("1".equals(v) || "TRUE".equals(v) || "YES".equals(v) || "SUPPORTED".equals(v)) {
            return SUPPORTED;
        }
        if ("0".equals(v) || "FALSE".equals(v) || "NO".equals(v) || "UNSUPPORTED".equals(v)) {
            return UNSUPPORTED;
        }
        return UNKNOWN;
    }

    public boolean supported() {
        return this == SUPPORTED;
    }
}