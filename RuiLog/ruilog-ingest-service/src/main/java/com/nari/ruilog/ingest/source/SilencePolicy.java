package com.nari.ruilog.ingest.source;

/**
 * 数据源静默阈值计算：把「多久没有新日志算异常」从具体查询里拆出来，便于单测与口径复用。
 *
 * <p>口径：先取配置的下限（默认告警 15 分钟 / 异常 120 分钟），再按该来源自身的
 * 写入节奏放大——近 24 小时只有几十条的低频来源，十几分钟没日志是常态，
 * 直接按 15 分钟判定会天天误报。
 */
public final class SilencePolicy {

    private SilencePolicy() {
    }

    /** 返回 [告警阈值分钟, 异常阈值分钟]。 */
    public static int[] thresholds(double dailyCount, int warnBase, int offlineBase) {
        int warn = Math.max(1, warnBase);
        int offline = Math.max(warn, offlineBase);
        double daily = Math.max(dailyCount, 1.0);
        double expectedGap = 1440.0 / daily;
        warn = (int) Math.max(warn, Math.min(1440, expectedGap * 3));
        offline = (int) Math.max(Math.max(offline, Math.min(4320, expectedGap * 12)), warn * 3);
        return new int[] {warn, offline};
    }

    /** 低于该日量视为低频来源，用于在页面上说明阈值为何被放大。 */
    public static boolean lowFrequency(double dailyCount) {
        return dailyCount < 50;
    }
}
