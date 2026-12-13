package com.nari.ruilog.common.util;

/**
 * 数据源健康度与状态判定的共享口径。
 *
 * <p>ingest-service（数据源页）与 dashboard-service（概览卡）都从这里取判定结果，
 * 避免两处各写一套 health / status 造成"一处绿、一处红"。
 *
 * <p>口径要点：
 * <ul>
 *   <li>健康度分母用"同时段基线"——近 7 天同一小时的均值，而不是 7×24 全天均值；</li>
 *   <li>同时段有流量的天数不足 {@link #MIN_BASELINE_DAYS} 天时返回 {@code null}，
 *       页面按"基线不足"展示，不判异常；</li>
 *   <li>低频来源（&lt; {@link #LOW_FREQ_DAILY} 条/日）只做静默判定，不做量比；</li>
 *   <li>高频来源量比偏低要再看近 24 小时是否持续走低，单小时抖动不报；</li>
 *   <li>无流量指标来源（如 nginx 未开 access log）不参与量比，只按静默判定。</li>
 * </ul>
 */
public final class SourceHealthPolicy {

    /** 低于该日量视为低频来源。 */
    public static final int LOW_FREQ_DAILY = 50;
    /** 同时段基线至少要有几天有流量才判定。 */
    public static final int MIN_BASELINE_DAYS = 3;
    /** 触发量比判异的最小日均量，避免低频源被量比误伤。 */
    public static final int VOLUME_GATE_DAILY = 200;
    /** 健康度低于该值算流量异常。 */
    public static final int HEALTH_FAULT = 70;
    /** 健康度低于该值算流量告警。 */
    public static final int HEALTH_WARN = 85;

    public static final String RUNNING = "运行中";
    public static final String ALARMING = "告警中";
    public static final String FAULT = "异常";

    private SourceHealthPolicy() {
    }

    /** 同时段基线：每小时均值 + 有流量的天数。 */
    public record Baseline(double perHour, int days) {

        /** 由近 7 天同一小时的逐日计数得出基线；只统计有流量的日子，避免窗口缺数据把基线摊成 0。 */
        public static Baseline of(long[] sameSlotCounts) {
            if (sameSlotCounts == null || sameSlotCounts.length == 0) {
                return empty();
            }
            int days = 0;
            long sum = 0;
            for (long c : sameSlotCounts) {
                if (c > 0) {
                    days++;
                    sum += c;
                }
            }
            return new Baseline(days == 0 ? 0 : (double) sum / days, days);
        }

        public static Baseline empty() {
            return new Baseline(0, 0);
        }
    }

    /**
     * 健康度 = 最近 1 小时接收量 / 同时段基线。
     *
     * <p>基线样本不足 {@link #MIN_BASELINE_DAYS} 天时返回 {@code null}，表示"基线不足，不判定"。
     */
    public static Integer health(long recent1h, Baseline baseline) {
        if (baseline == null || baseline.days() < MIN_BASELINE_DAYS) {
            return null;
        }
        if (baseline.perHour() <= 0) {
            return recent1h > 0 ? 100 : 0;
        }
        return (int) Math.min(100, Math.round(recent1h / baseline.perHour() * 100));
    }

    public static boolean lowFrequency(double dailyCount) {
        return dailyCount < LOW_FREQ_DAILY;
    }

    /** 返回 [告警阈值分钟, 异常阈值分钟]。口径：配置下限 + 按该来源自身写入节奏放大。 */
    public static int[] silenceThresholds(double dailyCount, int warnBase, int offlineBase) {
        int warn = Math.max(1, warnBase);
        int offline = Math.max(warn, offlineBase);
        double daily = Math.max(dailyCount, 1.0);
        double expectedGap = 1440.0 / daily;
        warn = (int) Math.max(warn, Math.min(1440, expectedGap * 3));
        offline = (int) Math.max(Math.max(offline, Math.min(4320, expectedGap * 12)), warn * 3);
        return new int[] {warn, offline};
    }

    /**
     * 状态标签：静默优先，其次才看流量量比。
     *
     * @param gapMin    距最后一次写入的分钟数
     * @param health    健康度，{@code null} 表示基线不足不判定
     * @param daily7d   近 7 天折算的日量
     * @param last24h   近 24 小时量；传 -1 表示未知（按"持续走低"处理，只看量比）
     * @param noTraffic 无流量指标来源：跳过量比判定，只按静默判定
     */
    public static String status(double gapMin, Integer health, double daily7d, double last24h,
                                int warnMin, int offlineMin, boolean noTraffic) {
        if (gapMin > offlineMin) {
            return FAULT;
        }
        if (gapMin > warnMin) {
            return ALARMING;
        }
        if (noTraffic || daily7d < VOLUME_GATE_DAILY || health == null || health >= HEALTH_FAULT) {
            return RUNNING;
        }
        boolean sustained = last24h < 0 || last24h < daily7d * 0.5;
        return sustained ? ALARMING : RUNNING;
    }
}
