package com.nari.ruilog.common.db;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 数据库初始化状态：区分「建表失败」和「种子数据失败」。
 *
 * <p>建表失败属于硬故障——表都没有，服务接了流量也只会 500，就绪探针必须摘流；
 * 种子数据失败只影响默认值，记录在案但不阻断。
 */
public final class BootstrapState {

    private static final String PENDING = "pending";
    private static final String OK = "ok";
    private static final String FAILED = "failed";

    private static volatile String state = PENDING;
    private static volatile String phase = "";
    private static volatile String detail = "";

    private BootstrapState() {
    }

    public static void markOk() {
        state = OK;
        phase = "";
        detail = "";
    }

    public static void markFailed(String failedPhase, Throwable ex) {
        state = FAILED;
        phase = failedPhase;
        detail = ex == null ? "" : ex.getClass().getSimpleName() + ": " + ex.getMessage();
    }

    public static boolean pending() {
        return PENDING.equals(state);
    }

    public static boolean failed() {
        return FAILED.equals(state);
    }

    public static Map<String, Object> describe() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", state);
        if (!phase.isEmpty()) {
            out.put("phase", phase);
        }
        if (!detail.isEmpty()) {
            out.put("detail", detail);
        }
        return out;
    }

    /** 只给单测用。 */
    public static void reset() {
        state = PENDING;
        phase = "";
        detail = "";
    }
}
