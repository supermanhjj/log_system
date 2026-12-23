package com.nari.ruilog.auth.service;

import java.util.Map;

/** 登录安全参数：来自系统设置 system_params，缺失或非法值回落到代码默认值。 */
public record LoginSecurityPolicy(
        int maxFailures,
        int lockSeconds,
        int ipMaxFailures,
        int ipWindowSeconds) {

    public static final String KEY_MAX_FAILURES = "login_max_failures";
    public static final String KEY_LOCK_SECONDS = "login_lock_seconds";
    public static final String KEY_IP_MAX_FAILURES = "login_ip_max_failures";
    public static final String KEY_IP_WINDOW_SECONDS = "login_ip_window_seconds";
    public static final String[] KEYS = {
            KEY_MAX_FAILURES, KEY_LOCK_SECONDS, KEY_IP_MAX_FAILURES, KEY_IP_WINDOW_SECONDS
    };

    public static final LoginSecurityPolicy DEFAULT = new LoginSecurityPolicy(5, 900, 30, 60);

    public static LoginSecurityPolicy parse(Map<String, ?> values) {
        Map<String, ?> v = values == null ? Map.of() : values;
        int maxFailures = clampInt(v.get(KEY_MAX_FAILURES), DEFAULT.maxFailures, 1, 20);
        int lockSeconds = clampInt(v.get(KEY_LOCK_SECONDS), DEFAULT.lockSeconds, 60, 86400);
        int ipMax = clampInt(v.get(KEY_IP_MAX_FAILURES), DEFAULT.ipMaxFailures, 1, 1000);
        int ipWindow = clampInt(v.get(KEY_IP_WINDOW_SECONDS), DEFAULT.ipWindowSeconds, 10, 3600);
        return new LoginSecurityPolicy(maxFailures, lockSeconds, ipMax, ipWindow);
    }

    private static int clampInt(Object raw, int fallback, int min, int max) {
        try {
            int n = Integer.parseInt(String.valueOf(raw).trim());
            return Math.max(min, Math.min(max, n));
        } catch (RuntimeException ex) {
            return fallback;
        }
    }
}