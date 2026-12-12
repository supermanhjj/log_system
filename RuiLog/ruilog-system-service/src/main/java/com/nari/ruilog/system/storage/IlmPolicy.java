package com.nari.ruilog.system.storage;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ILM 策略生成：把「保留期 + 可选冷热分层」翻译成 Elasticsearch 的 _ilm/policy 结构。
 *
 * <p>默认只做两件事：到点 forcemerge、到点 delete。数据全部留在同一批节点上，
 * 因为单节点/测试环境没有「温」「冷」角色节点——此时下发 allocate 会让索引
 * 卡在迁移阶段，反而拖垮 ILM。
 *
 * <p>开了 {@code ILM_TIERING_ENABLED} 且集群确实有分层节点时，才追加
 * {@code _tier_preference} 路由：hot → warm → cold，最后 delete。
 */
public final class IlmPolicy {

    public static final String TIER_HOT = "data_hot";
    public static final String TIER_WARM = "data_warm";
    public static final String TIER_COLD = "data_cold";

    private IlmPolicy() {
    }

    /**
     * @param deleteAfterDays 保留天数，到点删除
     * @param tiering         是否启用节点分层路由（需要集群真的配了对应角色节点）
     * @param warmDays        进入温层天数（&lt;=1 或 &gt;=保留天数时不下发 warm 阶段）
     * @param coldDays        进入冷层天数（仅 tiering 时生效）
     */
    public record Options(int deleteAfterDays, boolean tiering, int warmDays, int coldDays) {
        public Options {
            deleteAfterDays = Math.max(1, deleteAfterDays);
            // 温层至少留 1 天，且必须早于删除；否则这条阶段永远不会触发
            warmDays = Math.max(1, warmDays);
            coldDays = Math.max(warmDays + 1, coldDays);
        }
    }

    public static Map<String, Object> build(Options options) {
        Map<String, Object> phases = new LinkedHashMap<>();

        Map<String, Object> hotActions = new LinkedHashMap<>();
        hotActions.put("set_priority", Map.of("priority", 100));
        if (options.tiering()) {
            hotActions.put("allocate", tierPreference(TIER_HOT));
        }
        phases.put("hot", Map.of("min_age", "0ms", "actions", hotActions));

        if (options.warmDays() < options.deleteAfterDays()) {
            Map<String, Object> warmActions = new LinkedHashMap<>();
            // 只读索引合并到 1 个段：省文件句柄和内存，查询也更快
            warmActions.put("forcemerge", Map.of("max_num_segments", 1));
            if (options.tiering()) {
                warmActions.put("allocate", tierPreference(TIER_WARM));
            }
            phases.put("warm", Map.of("min_age", options.warmDays() + "d", "actions", warmActions));
        }

        if (options.tiering()
                && options.coldDays() < options.deleteAfterDays()
                && options.coldDays() > options.warmDays()) {
            phases.put("cold", Map.of("min_age", options.coldDays() + "d",
                    "actions", Map.of("allocate", tierPreference(TIER_COLD))));
        }

        phases.put("delete", Map.of("min_age", options.deleteAfterDays() + "d",
                "actions", Map.of("delete", Map.of())));
        return Map.of("policy", Map.of("phases", phases));
    }

    /** ES 8 用 _tier_preference 让分片迁到指定层；老集群没有该属性时会一直等节点。 */
    private static Map<String, Object> tierPreference(String tier) {
        return Map.of("include", Map.of("_tier_preference", tier));
    }
}
