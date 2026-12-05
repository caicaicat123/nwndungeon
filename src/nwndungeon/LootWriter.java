package nwndungeon;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 把编辑器物品写入对应单副本文件；仅没有新版来源时沿用旧掉落表。
 *
 * <p>为什么物品从 GUI 来、数值从配置来：GUI 里最自然的是"放东西"，
 * 而权重 / 概率 / 数量区间这些数值在 yml 里改最方便（还能直接看到语法）。
 * 所以这里写进去的每项都是 {@code weight: 1, chance: 1.0, min/max = 你放的个数}，
 * 想调权重就去 yml 里改。
 *
 * <p>只写 {@code item / weight / chance / min / max / enchants} —— 附魔会保留（含附魔书的**存储附魔**，
 * 这正是 1.4.12 修的那个坑），自定义名字与 lore **不保留**（掉落表里没有这两个字段）。
 */
public final class LootWriter {

    private LootWriter() {
    }

    /** Binds a rendered editor to its source version and accepted in-memory loot settings. */
    public record EditSource(String dungeonId, File file, String revision, String legacyRevision, LootSnapshot settings) { }

    public static EditSource capture(NWNDungeon plugin, String id) {
        File legacy = new File(plugin.getDataFolder(), "loot.yml");
        File file = plugin.lootConfigFile(id).getAbsoluteFile();
        String loaded = plugin.lootTables() == null ? null : plugin.lootTables().legacyRevision();
        if (loaded == null) { loaded = SafeYaml.revision(legacy); }
        String revision = file.toPath().normalize().equals(legacy.toPath().toAbsolutePath().normalize())
                ? loaded : plugin.lootConfigRevision(id);
        EditSource source = new EditSource(id, file, revision, loaded,
                plugin.lootTables() == null ? LootSnapshot.empty() : plugin.lootTables().snapshot(id));
        verify(plugin, id, source);
        return source;
    }

    private static void verify(NWNDungeon plugin, String id, EditSource expected) {
        if (expected == null || !expected.dungeonId().equalsIgnoreCase(id)
                || !plugin.lootConfigFile(id).toPath().toAbsolutePath().normalize().equals(expected.file().toPath().normalize())
                || !expected.revision().equals(SafeYaml.revision(expected.file()))
                || !expected.legacyRevision().equals(SafeYaml.revision(new File(plugin.getDataFolder(), "loot.yml")))
                || !expected.settings().equals(plugin.lootTables() == null ? LootSnapshot.empty() : plugin.lootTables().snapshot(id))) {
            throw new SafeYaml.Problem("奖励配置已变化，保留当前文件；请重载后重新打开编辑界面");
        }
    }

    /**
     * 写一段掉落表。
     *
     * @param key {@code supply-chest}（每关补给箱）或 {@code reward-chest}（通关奖励箱）
     * @return 写进去几项；items 为空时返回 0（并把这一段清掉）
     */
    public static int write(NWNDungeon plugin, String dungeonName, String key, List<ItemStack> items) {
        return write(plugin, dungeonName, key, items, capture(plugin, dungeonName));
    }

    public static int write(NWNDungeon plugin, String dungeonName, String key, List<ItemStack> items, EditSource expected) {
        if (!List.of("supply-chest", "reward-chest").contains(key)) { throw new SafeYaml.Problem("未知奖励栏目：" + key); }
        verify(plugin, dungeonName, expected);
        File file = new File(plugin.getDataFolder(), "loot.yml");
        String revision = SafeYaml.revision(file);
        YamlConfiguration yaml = SafeYaml.read(file);
        LootSnapshot settings = plugin.lootTables() == null ? LootSnapshot.empty() : plugin.lootTables().snapshot(dungeonName);
        boolean independent = "reward-chest".equals(key) ? settings.personalCompletion() : settings.independentSupply();
        List<Map<String, Object>> out = new ArrayList<>();
        for (ItemStack stack : items) {
            if (stack == null || stack.getType().isAir()) {
                continue;
            }
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("item", stack.getType().name());
            map.put("chance", 1.0);
            int amount = Math.max(1, stack.getAmount());
            if (independent) {
                map.put("amount", amount);
            } else {
                map.put("weight", 1);
                map.put("min", amount);
                map.put("max", amount);
            }
            Map<String, Integer> enchants = enchantsOf(stack);
            if (!enchants.isEmpty()) {
                map.put("enchants", enchants);
            }
            out.add(map);
        }
        if (plugin.writeDungeonLoot(dungeonName, key, out)) {
            plugin.reloadLoot();
            plugin.getLogger().info("已把 " + out.size() + " 项写进 " + plugin.lootConfigFile(dungeonName).getName());
            return out.size();
        }
        if (!revision.equals(expected.revision()) || !revision.equals(expected.legacyRevision())) {
            throw new SafeYaml.Problem("旧奖励配置已变化，请重载后重新打开编辑界面");
        }
        String root = yaml.isConfigurationSection("dungeons") ? "dungeons" : yaml.isConfigurationSection("tiers") ? "tiers" : null;
        if (root == null) { throw new SafeYaml.Problem("loot.yml 必须包含 dungeons 或 tiers 配置段"); }
        String sourceId = dungeonName;
        int matches = 0;
        for (String id : yaml.getConfigurationSection(root).getKeys(false)) {
            if (id.equalsIgnoreCase(dungeonName)) { sourceId = id; matches++; }
        }
        if (matches > 1) { throw new SafeYaml.Problem("旧掉落表存在大小写重复ID，请先核对：" + dungeonName); }
        String path = root + "." + sourceId + "." + key;
        yaml.set(path, out); // Explicit empty pools remain valid even with completion-mode: personal.
        LootTables.validateOverlay(sourceId, yaml.getConfigurationSection(root + "." + sourceId), false);
        SafeYaml.save(file, yaml, revision);
        plugin.reloadLoot();
        plugin.getLogger().info("已把 " + out.size() + " 项写进 loot.yml 的 " + path);
        return out.size();
    }

    /** 物品上的附魔（附魔书取**存储附魔**，普通物品取普通附魔）。 */
    private static Map<String, Integer> enchantsOf(ItemStack stack) {
        Map<String, Integer> out = new LinkedHashMap<>();
        ItemMeta meta = stack.getItemMeta();
        if (meta instanceof EnchantmentStorageMeta storage) {
            for (Map.Entry<Enchantment, Integer> entry : storage.getStoredEnchants().entrySet()) {
                out.put(key(entry.getKey()), entry.getValue());
            }
        }
        for (Map.Entry<Enchantment, Integer> entry : stack.getEnchantments().entrySet()) {
            out.put(key(entry.getKey()), entry.getValue());
        }
        return out;
    }

    /** 附魔名写成 loot.yml 认的样子（原版 ID，小写）。 */
    private static String key(Enchantment enchantment) {
        try {
            return enchantment.getKey().getKey().toLowerCase(Locale.ROOT);
        } catch (Throwable t) {
            return enchantment.toString().toLowerCase(Locale.ROOT);
        }
    }
}
