package com.nari.ruilog.common.config;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 运行期配置快照：Nacos 拉到的键值放这里，供静态工具（如 ingest 的 Env）读取。
 *
 * <p>Spring 侧不需要它——Nacos 的值已作为最高优先级 PropertySource 注入 Environment，
 * {@code @Value} 与 {@code application.yml} 的占位符都能直接取到。这里只是给
 * "直接读 System.getenv" 的旧代码留一条同样的通路，保证两种读法看到同一份配置。
 */
public final class RuntimeConfig {

    private static final Map<String, String> VALUES = new ConcurrentHashMap<>();

    private RuntimeConfig() {
    }

    public static void putAll(Map<String, String> values) {
        VALUES.putAll(values);
    }

    /** 未加载 Nacos 时返回 null，调用方回落到环境变量。 */
    public static String get(String key) {
        return VALUES.get(key);
    }

    public static boolean contains(String key) {
        return VALUES.containsKey(key);
    }

    public static int size() {
        return VALUES.size();
    }

    /** 仅测试用：清空快照。 */
    public static void clear() {
        VALUES.clear();
    }
}
