package com.nari.ruilog.system.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ILM 策略单测：默认不碰节点分层，只有显式打开才下发 _tier_preference。
 *
 * <p>这条边界很关键——测试环境只有单节点，误下发 allocate 会让索引卡在迁移阶段。
 */
class IlmPolicyTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> phases(Map<String, Object> body) {
        Map<String, Object> policy = (Map<String, Object>) body.get("policy");
        return (Map<String, Object>) policy.get("phases");
    }

    @Test
    @DisplayName("默认：hot + warm(forcemerge) + delete，不含 cold 与节点路由")
    void defaultHasNoTiering() {
        Map<String, Object> phases = phases(IlmPolicy.build(new IlmPolicy.Options(30, false, 2, 7)));
        assertThat(phases).containsOnlyKeys("hot", "warm", "delete");
        assertThat(phases.get("warm").toString()).contains("forcemerge").doesNotContain("_tier_preference");
        assertThat(phases.get("hot").toString()).contains("set_priority").doesNotContain("allocate");
    }

    @Test
    @DisplayName("开启分层：hot/warm/cold 三层各自带 _tier_preference，最后 delete")
    void tieringAddsColdPhase() {
        Map<String, Object> phases = phases(IlmPolicy.build(new IlmPolicy.Options(30, true, 2, 7)));
        assertThat(phases).containsOnlyKeys("hot", "warm", "cold", "delete");
        assertThat(phases.get("hot").toString()).contains("data_hot");
        assertThat(phases.get("warm").toString()).contains("data_warm");
        assertThat(phases.get("cold").toString()).contains("data_cold");
        assertThat(phases.get("cold").toString()).contains("7d");
    }

    @Test
    @DisplayName("保留期只有 2 天：不生成 warm 阶段，避免阶段永远不触发")
    void shortRetentionSkipsWarm() {
        Map<String, Object> phases = phases(IlmPolicy.build(new IlmPolicy.Options(2, false, 2, 7)));
        assertThat(phases).containsOnlyKeys("hot", "delete");
        assertThat(phases.get("delete").toString()).contains("2d");
    }

    @Test
    @DisplayName("冷层天数晚于保留期时不下发 cold，只在保留期内有效")
    void coldAfterDeleteIsIgnored() {
        Map<String, Object> phases = phases(IlmPolicy.build(new IlmPolicy.Options(3, true, 2, 7)));
        assertThat(phases).containsOnlyKeys("hot", "warm", "delete");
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
