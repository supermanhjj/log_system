package com.nari.ruilog.system.storage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ILM 策略生成：把「保留期 + 热/冷分级策略」翻译成 Elasticsearch 的 _ilm/policy 结构。
 *
 * <p>分级策略由界面上的「热/冷分级」下拉决定：
 * <ul>
 *   <li>{@code off}：关闭分层，只按保留期删除，不生成 warm 阶段；</li>
 *   <li>{@code allhot}：全量热存储，不迁移节点，只在到期前做一次 forcemerge；</li>
 *   <li>{@code hot7d} / {@code hot30d}：热数据 7/30 天后进温层，再进冷层，最后删除。</li>
 * </ul>
 *
 * <p>迁移用的是带后备的 {@code _tier_preference}（如 {@code data_warm,data_hot}）：
 * 集群没有温/冷角色节点时，分片会留在还能放它的层上，不会变成 unassigned；
 * 后续扩出温、冷节点后，同一份策略会自动把数据迁过去，无需改配置。
 */
public final class IlmPolicy {

    public static final String TIER_HOT = "data_hot";
    public static final String TIER_WARM = "data_warm";
    public static final String TIER_COLD = "data_cold";

    /** 关闭热/冷分级。 */
    public static final String STRATEGY_OFF = "off";
    /** 全量热存储。 */
    public static final String STRATEGY_ALL_HOT = "allhot";
    /** 热数据 7 天。 */
    public static final String STRATEGY_HOT_7D = "hot7d";
    /** 热数据 30 天。 */
    public static final String STRATEGY_HOT_30D = "hot30d";

    /** 进温层后多久转冷层（相对温层的天数）。 */
    private static final int COLD_GAP_DAYS = 7;

    /** 全量热存储时做一次 forcemerge 的时机，仅合并、不迁移。 */
    private static final int ALL_HOT_FORCEMERGE_DAYS = 2;

    private IlmPolicy() {
    }

    /**
     * @param deleteAfterDays 保留天数，到点删除
     * @param tiering         是否启用节点分层路由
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

    /** 策略在某一档保留期下的实际形态，用于回写接口和界面提示。 */
    public record Plan(String strategy, boolean tiering, int warmDays, Integer coldDays) {
    }

    /**
     * 把界面上的分级策略翻译成 ILM 选项。策略是唯一开关，不再依赖环境变量：
     * 选了「关闭」就是纯保留期删除，选了其他档位就按对应窗口配置分层。
     */
    public static Options optionsFor(String strategy, int deleteAfterDays) {
        int del = Math.max(1, deleteAfterDays);
        String s = strategy == null ? "" : strategy.trim();
        return switch (s) {
            // 关闭：不 warm、不迁移，只留 hot 与 delete
            case STRATEGY_OFF -> new Options(del, false, del, del);
            case STRATEGY_HOT_30D -> new Options(del, true, 30, 30 + COLD_GAP_DAYS);
            case STRATEGY_HOT_7D -> new Options(del, true, 7, 7 + COLD_GAP_DAYS);
            case STRATEGY_ALL_HOT -> new Options(del, false, ALL_HOT_FORCEMERGE_DAYS,
                    ALL_HOT_FORCEMERGE_DAYS);
            // 未知值按全量热存储处理：宁可不迁移，也不能把索引扔到不存在的层上
            default -> new Options(del, false, ALL_HOT_FORCEMERGE_DAYS, ALL_HOT_FORCEMERGE_DAYS);
        };
    }

    /** 实际下发的阶段，按 build 的规则推导，供接口回显。 */
    public static Plan planFor(String strategy, int deleteAfterDays) {
        Options o = optionsFor(strategy, deleteAfterDays);
        boolean hasWarm = o.warmDays() < o.deleteAfterDays();
        boolean hasCold = o.tiering() && o.coldDays() < o.deleteAfterDays()
                && o.coldDays() > o.warmDays();
        String s = strategy == null || strategy.isBlank() ? STRATEGY_ALL_HOT : strategy.trim();
        return new Plan(s, o.tiering() && hasWarm, hasWarm ? o.warmDays() : 0,
                hasCold ? o.coldDays() : null);
    }

    public static Map<String, Object> build(Options options) {
        Map<String, Object> phases = new LinkedHashMap<>();

        Map<String, Object> hotActions = new LinkedHashMap<>();
        // hot 阶段不允许 allocate（ES 校验会直接拒），热层归属由索引创建时的
        // _tier_preference 决定，这里只抬优先级
        hotActions.put("set_priority", Map.of("priority", 100));
        phases.put("hot", Map.of("min_age", "0ms", "actions", hotActions));

        if (options.warmDays() < options.deleteAfterDays()) {
            Map<String, Object> warmActions = new LinkedHashMap<>();
            // 只读索引合并到 1 个段：省文件句柄和内存，查询也更快
            warmActions.put("forcemerge", Map.of("max_num_segments", 1));
            if (options.tiering()) {
                // 没有温层节点时退回热层，避免分片卡在迁移中
                warmActions.put("allocate", tierPreference(List.of(TIER_WARM, TIER_HOT)));
            }
            phases.put("warm", Map.of("min_age", options.warmDays() + "d", "actions", warmActions));
        }

        if (options.tiering()
                && options.coldDays() < options.deleteAfterDays()
                && options.coldDays() > options.warmDays()) {
            phases.put("cold", Map.of("min_age", options.coldDays() + "d",
                    "actions", Map.of("allocate",
                            tierPreference(List.of(TIER_COLD, TIER_WARM, TIER_HOT)))));
        }

        phases.put("delete", Map.of("min_age", options.deleteAfterDays() + "d",
                "actions", Map.of("delete", Map.of())));
        return Map.of("policy", Map.of("phases", phases));
    }

    /**
     * ES 8 用 _tier_preference 让分片迁到指定层。写成「目标层,后备层」的链，
     * 集群缺层时自动落到下一层，等节点补齐后由 ILM 继续搬。
     */
    private static Map<String, Object> tierPreference(List<String> tiers) {
        return Map.of("include", Map.of("_tier_preference", String.join(",", tiers)));
    }
}
