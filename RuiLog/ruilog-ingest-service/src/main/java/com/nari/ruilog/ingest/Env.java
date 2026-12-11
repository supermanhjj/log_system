package com.nari.ruilog.ingest;

/** 环境变量读取口径与 Python 版 os.getenv 一致：缺省返回给定值，空串按缺省处理。 */
public final class Env {

    private Env() {
    }

    public static String get(String key, String fallback) {
        String v = System.getenv(key);
        if (v == null) {
            return fallback;
        }
        v = v.trim();
        return v.isEmpty() ? fallback : v;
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
