package com.nari.ruilog.ingest.source;

import com.nari.ruilog.common.util.SourceHealthPolicy;

/**
 * 数据源静默阈值计算：把「多久没有新日志算异常」从具体查询里拆出来，便于单测与口径复用。
 *
 * <p>口径已迁到 {@link SourceHealthPolicy}，与概览卡共用一套判定，避免两页分叉；
 * 这里只保留 ingest 侧的历史入口，行为与原来一致（配置下限 + 按自身写入节奏放大）。
 */
public final class SilencePolicy {

    private SilencePolicy() {
    }

    /** 返回 [告警阈值分钟, 异常阈值分钟]。 */
    public static int[] thresholds(double dailyCount, int warnBase, int offlineBase) {
        return SourceHealthPolicy.silenceThresholds(dailyCount, warnBase, offlineBase);
    }

    /** 低于该日量视为低频来源，用于在页面上说明阈值为何被放大。 */
    public static boolean lowFrequency(double dailyCount) {
        return SourceHealthPolicy.lowFrequency(dailyCount);
    }
}
