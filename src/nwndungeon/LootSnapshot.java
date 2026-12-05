package nwndungeon;

import java.util.List;
import java.util.Map;

/** Immutable per-run loot settings, including metadata used only when items are rolled later. */
public record LootSnapshot(boolean personalCompletion, boolean supplyConfigured, boolean rewardConfigured,
                           List<LootEntry> supply, List<LootEntry> reward,
                           List<String> enchantPool, int enchantMin, int enchantMax, boolean independentSupply) {
    public LootSnapshot(boolean personalCompletion, boolean supplyConfigured, boolean rewardConfigured,
                        List<LootEntry> supply, List<LootEntry> reward,
                        List<String> enchantPool, int enchantMin, int enchantMax) {
        this(personalCompletion, supplyConfigured, rewardConfigured, supply, reward, enchantPool, enchantMin, enchantMax, false);
    }
    public LootSnapshot {
        supply = freeze(supply);
        reward = freeze(reward);
        enchantPool = List.copyOf(enchantPool);
    }

    private static List<LootEntry> freeze(List<LootEntry> entries) {
        return entries.stream().map(e -> new LootEntry(e.material(), e.weight(), e.min(), e.max(), e.chance(),
                Map.copyOf(e.enchants()), e.randomEnchantMin(), e.randomEnchantMax())).toList();
    }

    public static LootSnapshot empty() {
        return new LootSnapshot(false, false, false, List.of(), List.of(), LootTables.DEFAULT_ENCHANT_POOL, 1, 2);
    }
}
