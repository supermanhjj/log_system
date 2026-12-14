package com.nari.ruilog.common.db;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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

    /** 各服务自报的初始化结果：仅用于就绪判定与排障展示。 */
    private static final Map<String, Map<String, Object>> SERVICES = new ConcurrentHashMap<>();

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
        if (!SERVICES.isEmpty()) {
            out.put("services", services());
        }
        if (!phase.isEmpty()) {
            out.put("phase", phase);
        }
        if (!detail.isEmpty()) {
            out.put("detail", detail);
        }
        return out;
    }

    /** 服务级初始化成功：required 步骤全部完成。 */
    public static void markServiceOk(String service) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("state", OK);
        SERVICES.put(service, row);
    }

    /** 服务级初始化硬失败：关键表/关键种子没写成功，接流量只会报错，就绪探针要摘流。 */
    public static void markServiceFailed(String service, String failedPhase, Throwable ex) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("state", FAILED);
        row.put("phase", failedPhase);
        row.put("detail", ex == null ? "" : ex.getClass().getSimpleName() + ": " + ex.getMessage());
        SERVICES.put(service, row);
    }

    /** 可选步骤失败：不影响接流量，但要在就绪输出里显性标出来，别让问题静默。 */
    public static void degrade(String service, String step, Throwable ex) {
        Map<String, Object> row = SERVICES.computeIfAbsent(service, k -> {
            Map<String, Object> fresh = new LinkedHashMap<>();
            fresh.put("state", OK);
            return fresh;
        });
        synchronized (row) {
            @SuppressWarnings("unchecked")
            List<String> degraded = (List<String>) row.computeIfAbsent("degraded", k -> new ArrayList<String>());
            degraded.add(step + ": " + (ex == null ? "" : ex.getMessage()));
        }
    }

    /** 是否有服务自报硬失败。 */
    public static boolean serviceFailed() {
        for (Map<String, Object> row : SERVICES.values()) {
            if (FAILED.equals(row.get("state"))) {
                return true;
            }
        }
        return false;
    }

    public static Map<String, Object> services() {
        Map<String, Object> out = new LinkedHashMap<>();
        SERVICES.forEach((k, v) -> {
            synchronized (v) {
                out.put(k, new LinkedHashMap<>(v));
            }
        });
        return out;
    }

    /** 只给单测用。 */
    public static void reset() {
        state = PENDING;
        phase = "";
        detail = "";
        SERVICES.clear();
    }
}
