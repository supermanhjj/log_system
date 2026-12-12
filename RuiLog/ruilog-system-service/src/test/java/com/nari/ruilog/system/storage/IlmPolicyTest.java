package com.nari.ruilog.system.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ILM 策略单测：界面上的「热/冷分级」直接决定阶段与节点路由。
 *
 * <p>关键边界：迁移必须带后备层（data_warm,data_hot），否则单节点集群会把分片
 * 卡在迁移中；「关闭」档位不生成 warm 阶段，只剩保留期删除。
 */
class IlmPolicyTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> phases(Map<String, Object> body) {
        Map<String, Object> policy = (Map<String, Object>) body.get("policy");
        return (Map<String, Object>) policy.get("phases");
    }

    private static Map<String, Object> phasesOf(String strategy, int days) {
        return phases(IlmPolicy.build(IlmPolicy.optionsFor(strategy, days)));
    }

    @Test
    @DisplayName("关闭：只有 hot + delete，不做合并也不迁移")
    void offKeepsOnlyDelete() {
        Map<String, Object> phases = phasesOf(IlmPolicy.STRATEGY_OFF, 30);
        assertThat(phases).containsOnlyKeys("hot", "delete");
        assertThat(phases.toString()).doesNotContain("_tier_preference").doesNotContain("forcemerge");
        assertThat(phases.get("delete").toString()).contains("30d");
    }

    @Test
    @DisplayName("全量热存储：只做 forcemerge，不下发节点路由")
    void allHotHasNoTiering() {
        Map<String, Object> phases = phasesOf(IlmPolicy.STRATEGY_ALL_HOT, 30);
        assertThat(phases).containsOnlyKeys("hot", "warm", "delete");
        assertThat(phases.get("warm").toString()).contains("forcemerge").doesNotContain("_tier_preference");
        assertThat(phases.get("hot").toString()).contains("set_priority").doesNotContain("allocate");
    }

    @Test
    @DisplayName("热 7 天：warm/cold 带后备层路由，hot 只抬优先级（ES 不允许 hot 阶段 allocate）")
    void hot7dTiersThreeLevels() {
        Map<String, Object> phases = phasesOf(IlmPolicy.STRATEGY_HOT_7D, 30);
        assertThat(phases).containsOnlyKeys("hot", "warm", "cold", "delete");
        assertThat(phases.get("hot").toString()).contains("set_priority").doesNotContain("allocate");
        assertThat(phases.get("warm").toString()).contains("min_age=7d")
                .contains("data_warm,data_hot");
        assertThat(phases.get("cold").toString()).contains("min_age=14d")
                .contains("data_cold,data_warm,data_hot");
    }

    @Test
    @DisplayName("热 30 天 + 保留 30 天：温层窗口压满保留期，不生成 warm/cold")
    void hot30dEqualsRetentionSkipsTiers() {
        Map<String, Object> phases = phasesOf(IlmPolicy.STRATEGY_HOT_30D, 30);
        assertThat(phases).containsOnlyKeys("hot", "delete");
        IlmPolicy.Plan plan = IlmPolicy.planFor(IlmPolicy.STRATEGY_HOT_30D, 30);
        assertThat(plan.tiering()).isFalse();
        assertThat(plan.warmDays()).isZero();
        assertThat(plan.coldDays()).isNull();
    }

    @Test
    @DisplayName("热 30 天 + 保留 90 天：温 30 天、冷 37 天")
    void hot30dWithLongRetention() {
        IlmPolicy.Plan plan = IlmPolicy.planFor(IlmPolicy.STRATEGY_HOT_30D, 90);
        assertThat(plan.tiering()).isTrue();
        assertThat(plan.warmDays()).isEqualTo(30);
        assertThat(plan.coldDays()).isEqualTo(37);
        assertThat(phasesOf(IlmPolicy.STRATEGY_HOT_30D, 90)).containsOnlyKeys("hot", "warm", "cold", "delete");
    }

    @Test
    @DisplayName("未知策略按全量热处理：宁可暂不迁移，也不把分片扔到不存在的层")
    void unknownStrategyFallsBackToAllHot() {
        Map<String, Object> phases = phasesOf("weird", 30);
        assertThat(phases).containsOnlyKeys("hot", "warm", "delete");
        assertThat(phases.toString()).doesNotContain("_tier_preference");
    }

    @Test
    @DisplayName("保留期只有 2 天：不生成 warm 阶段，避免阶段永远不触发")
    void shortRetentionSkipsWarm() {
        Map<String, Object> phases = phasesOf(IlmPolicy.STRATEGY_ALL_HOT, 2);
        assertThat(phases).containsOnlyKeys("hot", "delete");
        assertThat(phases.get("delete").toString()).contains("2d");
    }

    @Test
    @DisplayName("非法参数被归一：删除天数最少 1 天，冷层至少晚于温层一天")
    void normalizesIllegalOptions() {
        IlmPolicy.Options o = new IlmPolicy.Options(0, true, 1, 1);
        assertThat(o.deleteAfterDays()).isEqualTo(1);
        assertThat(o.warmDays()).isEqualTo(1);
        assertThat(o.coldDays()).isEqualTo(2);
        assertThat(phases(IlmPolicy.build(o))).containsOnlyKeys("hot", "delete");
    }
}
