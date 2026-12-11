package com.nari.ruilog.common.config;

/**
 * 统一配置读取：先看 Nacos 快照，再看容器环境变量，最后用调用方给的缺省值。
 *
 * <p>为什么不是直接用 {@code System.getenv}：云上是 Nacos 模式，业务键来自配置中心，
 * 环境变量里根本没有；另外 Kubernetes 会给同命名空间的 Service 注入
 * {@code <SERVICE>_PORT=tcp://ip:port} 这类变量，直接读环境变量会把端口读成整串 URL。
 * 统一走这里，两种部署模式的行为就一致了。
 */
public final class Config {

    private Config() {
    }

    public static String get(String name) {
        String v = RuntimeConfig.get(name);
        if (v == null) {
            v = System.getenv(name);
        }
        return v == null ? "" : v.trim();
    }

    public static String get(String name, String fallback) {
        String v = get(name);
        return v.isEmpty() ? fallback : v;
    }

    public static int getInt(String name, int fallback) {
        try {
            return Integer.parseInt(get(name, String.valueOf(fallback)));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    public static boolean getFlag(String name, boolean fallback) {
        String v = get(name);
        if (v.isEmpty()) {
            return fallback;
        }
        return !("0".equals(v) || "false".equalsIgnoreCase(v) || "no".equalsIgnoreCase(v)
                || "off".equalsIgnoreCase(v));
    }

    public static String first(String... names) {
        for (String name : names) {
            String v = get(name);
            if (!v.isEmpty()) {
                return v;
            }
        }
        return "";
    }
}
