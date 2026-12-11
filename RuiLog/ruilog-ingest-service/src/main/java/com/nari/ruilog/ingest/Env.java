package com.nari.ruilog.ingest;

import com.nari.ruilog.common.config.Config;

/**
 * 配置读取口径与 Python 版 os.getenv 一致：缺省返回给定值，空串按缺省处理。
 *
 * <p>CONFIG_SOURCE=nacos 时，Nacos 拉到的值优先于容器环境变量
 * ——与 Python 版把 Nacos 拍平进 os.environ 的优先级相同。
 */
public final class Env {

    private Env() {
    }

    public static String get(String key, String fallback) {
        return Config.get(key, fallback);
    }

    public static String first(String... keys) {
        for (String key : keys) {
            String v = get(key, "");
            if (!v.isEmpty()) {
                return v;
            }
        }
        return "";
    }

    public static int getInt(String key, int fallback) {
        try {
            return Integer.parseInt(get(key, String.valueOf(fallback)));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    public static long getLong(String key, long fallback) {
        try {
            return Long.parseLong(get(key, String.valueOf(fallback)));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    public static double getDouble(String key, double fallback) {
        try {
            return Double.parseDouble(get(key, String.valueOf(fallback)));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    public static boolean flag(String key, boolean fallback) {
        String v = get(key, "");
        if (v.isEmpty()) {
            return fallback;
        }
        return !("0".equals(v) || "false".equalsIgnoreCase(v) || "no".equalsIgnoreCase(v)
                || "off".equalsIgnoreCase(v));
    }
}
