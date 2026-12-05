package nwndungeon;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

/**
 * 自建副本的登记表：{@code dungeons.yml}（每个副本一段配置）＋ {@code registry.yml}（名字 ↔ 世界名 slug）。
 *
 * <p>为什么要有 registry.yml：slug 虽然能从名字推出来，但**推出来的东西会随改名/升级而变**，
 * 而模板文件夹是按 slug 命名的。把 slug 固定存一份，改名就不会把模板弄丢。
 */
public final class DungeonRegistry {

    /** 这几个名字被内置副本占了，自建副本不许用。 */

    private final NWNDungeon plugin;
    private final File file;
    private final File registryFile;
    private YamlConfiguration yaml = new YamlConfiguration();
    private YamlConfiguration registry = new YamlConfiguration();
    /** 名字 → 定义（保持文件里的顺序）。 */
    private final Map<String, DungeonDef> dungeons = new LinkedHashMap<>();
    private String fileRevision = SafeYaml.MISSING;
    private String registryRevision = SafeYaml.MISSING;
    private Map<String, DungeonFiles.Document> documents = new LinkedHashMap<>();
    /** Generated sources share loot editing, but must never enter template save/delete loops. */
    private Map<String, DungeonFiles.Document> generatedDocuments = new LinkedHashMap<>();

    public record Pending(YamlConfiguration yaml, YamlConfiguration registry,
                          Map<String, DungeonDef> definitions, String fileRevision, String registryRevision,
                          Map<String, DungeonFiles.Document> documents) { }

    public DungeonRegistry(NWNDungeon plugin) {
        this(plugin, plugin.getDataFolder());
    }

    DungeonRegistry(NWNDungeon plugin, File folder) {
        this.plugin = plugin;
        this.file = new File(folder, "dungeons.yml");
        this.registryFile = new File(folder, "registry.yml");
    }

    private java.util.logging.Logger log() {
        return plugin == null ? java.util.logging.Logger.getLogger("NWNDungeon.Config") : plugin.getLogger();
    }

    // ---------------------------------------------------------------- 读

    public void load() {
        install(prepareLoad());
    }

    public Pending prepareLoad() {
        return prepareLoad(DungeonFiles.load(file.getParentFile()));
    }
    public Pending prepareLoad(DungeonFiles.Snapshot snapshot) {
        if (!file.exists()) {
            writeDefaultFile();
        }
        String revisionBefore = SafeYaml.revision(file);
        String registryBefore = SafeYaml.revision(registryFile);
        YamlConfiguration nextYaml = SafeYaml.read(file);
        YamlConfiguration nextRegistry = SafeYaml.read(registryFile);
        Map<String, DungeonDef> next = new LinkedHashMap<>();
        ConfigurationSection root = nextYaml.getConfigurationSection("dungeons");
        if (root == null) {
            throw new SafeYaml.Problem("dungeons.yml 必须包含 dungeons: 配置段；空列表请写 dungeons: {}");
        }
        Set<String> used = new LinkedHashSet<>();
        for (String name : root.getKeys(false)) {
            if (snapshot.documents().containsKey(name.toLowerCase(Locale.ROOT))) { continue; }
            ConfigurationSection section = root.getConfigurationSection(name);
            if (section == null) {
                throw new SafeYaml.Problem("副本定义不是键值表：" + name);
            }
            DungeonDef def = DungeonDef.from(name, section);
            String slug = nextRegistry.getString("dungeons." + name + ".slug");
            if (slug == null || !Names.isValidWorldName(slug)) {
                String base = Names.slugOf(name);
                slug = base;
                int suffix = 2;
                while (used.contains(slug)) { slug = base + "_" + suffix++; }
                nextRegistry.set("dungeons." + name + ".slug", slug);
            }
            if (!used.add(slug.toLowerCase(Locale.ROOT))) {
                throw new SafeYaml.Problem("两个副本使用了相同的世界名：" + slug);
            }
            def.slug = slug;
            next.put(name, def);
        }
        Map<String, DungeonFiles.Document> sources = new LinkedHashMap<>();
        for (var doc : snapshot.documents().values()) {
            sources.put(doc.id(), doc);
            if (doc.generated()) { continue; }
            if (!doc.enabled()) { continue; }
            DungeonDef def = DungeonDef.from(doc.id(), doc.legacy());
            String slug = nextRegistry.getString("dungeons." + doc.id() + ".slug");
            if (slug == null || !Names.isValidWorldName(slug)) {
                String base = Names.slugOf(doc.id()); slug = base; int suffix = 2;
                while (next.values().stream().map(d -> d.slug).toList().contains(slug)) { slug = base + "_" + suffix++; }
            }
            def.slug = slug; nextRegistry.set("dungeons." + doc.id() + ".slug", slug); next.put(doc.id(), def);
        }
        Set<String> slugs = new HashSet<>();
        for (var def : next.values()) { if (!slugs.add(def.slug.toLowerCase(Locale.ROOT))) { throw new SafeYaml.Problem("世界名重复：" + def.slug); } }
        if (!revisionBefore.equals(SafeYaml.revision(file)) || !registryBefore.equals(SafeYaml.revision(registryFile))) {
            throw new SafeYaml.Problem("读取过程中配置发生变化，请重新重载");
        }
        return new Pending(nextYaml, nextRegistry, next, revisionBefore, registryBefore, sources);
    }

    public void install(Pending pending) {
        yaml = pending.yaml();
        registry = pending.registry();
        dungeons.clear();
        dungeons.putAll(pending.definitions());
        fileRevision = pending.fileRevision();
        registryRevision = pending.registryRevision();
        documents = new LinkedHashMap<>();
        generatedDocuments = new LinkedHashMap<>();
        pending.documents().forEach((id, doc) -> (doc.generated() ? generatedDocuments : documents).put(id, doc));
        log().info("自建副本 " + dungeons.size() + " 个："
                + (dungeons.isEmpty() ? "（无）" : String.join("、", dungeons.keySet())));
    }

    private String readSlug(String name) {
        String stored = registry.getString("dungeons." + name + ".slug");
        if (stored != null && Names.isValidWorldName(stored)) {
            return stored;
        }
        String slug = allocateSlug(name);
        registry.set("dungeons." + name + ".slug", slug);
        return slug;
    }

    private void writeDefaultFile() {
        try {
            List<String> lines = List.of(
                    "# 管理员自建副本（v1.5.0）——用 /nwmdungeon edit 打开面板来建；下面的字段手改也行。",
                    "#",
                    "# 本文件仅用于旧格式兼容；新版请编辑 dungeons/<副本ID>.yml。",
                    "# 名字 = 副本名 = loot.yml 里的段名；磁盘上的世界名（维度键）由 registry.yml 里的 slug",
                    "# 决定，必须是小写 ASCII（中文名当不了世界名，插件会自动生成 slug）。",
                    "#",
                    "# 字段：",
                    "#   display                 界面上显示的名字（带颜色代码）",
                    "#   icon                    面板里的图标（Material 名，例如 IRON_DOOR / LODESTONE）",
                    "#   world.enabled           关掉 = 这个副本不可用、入口也不送人",
                    "#   world.force-adventure   进本是否强制冒险模式",
                    "#   world.generator         void / flat / normal（建模板时用哪种就记哪种）",
                    "#   entrance.*              入口建筑的随机生成与权重（M5）",
                    "#   instance-mode           party（一队一份世界，当前只实现了这个）",
                    "#   time-limit-minutes      限时（分钟）",
                    "#   stamina-cost            进本消耗体力（0 = 不消耗）",
                    "#   money-reward            通关发多少金币（走服务器的 eco give）",
                    "#   max-concurrent-runs     同时最多几局（卡的是内存与 tick，不是磁盘）",
                    "#   warn-world-size-mb      模板超过这个体积就在保存时标红提醒",
                    "#   markers                 标记（插件自己维护，不用手写）",
                    "#   stages                  每一关的阵容（**这一段只读**，插件不会改写它）",
                    "#   boss                    首领：位置来自标记 markers.boss，属性写在这里",
                    "#",
                    "# 例子（把前面的 # 去掉即可）：",
                    "# dungeons:",
                    "#   熔岩要塞:",
                    "#     display: '§6熔岩要塞'",
                    "#     time-limit-minutes: 20",
                    "#     stamina-cost: 25",
                    "#     money-reward: 1000",
                    "#     stages:",
                    "#       - name: 第一间",
                    "#         waves: ['ZOMBIE:3', 'ZOMBIE:2,SKELETON:2']   # 每项 = 一波",
                    "#       - name: 第二间",
                    "#         waves: ['LAVA_BRUTE:3']                      # 也可以写 mobs.yml 里的模板名",
                    "#     boss:",
                    "#       type: WITHER_SKELETON",
                    "#       name: '§c熔岩领主'",
                    "#       health: 160",
                    "#       waves: ['WITHER_SKELETON:2']                 # 首领登场前的小怪波",
                    "#       guards: 'CREEPER:3'                          # 随首领一起登场的护卫",
                    "#     markers: {}                                    # 这个由面板写",
                    "dungeons: {}");
            YamlConfiguration defaults = SafeYaml.parse(String.join(System.lineSeparator(), lines)
                    + System.lineSeparator(), file.getPath());
            SafeYaml.save(file, defaults, SafeYaml.MISSING);
        } catch (Exception e) {
            throw new SafeYaml.Problem("dungeons.yml 建不出来：" + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- 写

    public void save() {
            YamlConfiguration next = SafeYaml.parse(yaml.saveToString(), "内存副本定义");
            YamlConfiguration nextRegistry = SafeYaml.parse(registry.saveToString(), "内存副本登记");
            List<SafeYaml.Write> writes = new ArrayList<>();
            Map<String, YamlConfiguration> updated = new LinkedHashMap<>();
            for (Map.Entry<String, DungeonDef> entry : dungeons.entrySet()) {
                if (!documents.containsKey(entry.getKey())) {
                    ConfigurationSection section = next.getConfigurationSection("dungeons." + entry.getKey());
                    if (section == null) { section = next.createSection("dungeons." + entry.getKey()); }
                    entry.getValue().writeTo(section);
                }
                nextRegistry.set("dungeons." + entry.getKey() + ".slug", entry.getValue().slug);
                if (!nextRegistry.isSet("dungeons." + entry.getKey() + ".created")) {
                    nextRegistry.set("dungeons." + entry.getKey() + ".created", System.currentTimeMillis());
                }
            }
            for (var entry : documents.entrySet()) {
                var doc = entry.getValue();
                YamlConfiguration output;
                DungeonDef def = dungeons.get(entry.getKey());
                if (def != null) { output = DungeonFiles.update(doc, def); }
                else {
                    output = SafeYaml.parse(doc.yaml().saveToString(), doc.file().getName());
                    output.set("enabled", false);
                }
                updated.put(entry.getKey(), output);
                writes.add(new SafeYaml.Write(doc.file(), output, doc.revision()));
            }
            writes.add(new SafeYaml.Write(file, next, fileRevision));
            writes.add(new SafeYaml.Write(registryFile, nextRegistry, registryRevision));
            SafeYaml.saveAll(writes);
            yaml = next;
            registry = nextRegistry;
            fileRevision = SafeYaml.revision(file);
            registryRevision = SafeYaml.revision(registryFile);
            updated.forEach((id, value) -> {
                var old = documents.get(id);
                documents.put(id, new DungeonFiles.Document(old.file(), SafeYaml.revision(old.file()), value, DungeonFiles.normalize(value)));
            });
    }

    /** Main-thread marker edits: preserve values if the mutation or synchronous save is rejected. */
    public <T> T updateMarkers(DungeonDef def, java.util.function.Supplier<T> mutation) {
        if (def == null || dungeons.get(def.name) != def) {
            throw new SafeYaml.Problem("副本定义已变更，未修改标记；请重新打开编辑器");
        }
        YamlConfiguration previous = new YamlConfiguration();
        def.markers.writeTo(previous);
        try {
            T result = mutation.get();
            save();
            return result;
        } catch (RuntimeException failure) {
            try { def.markers.readFrom(previous); }
            catch (RuntimeException restore) { failure.addSuppressed(restore); }
            throw failure;
        }
    }

    // ---------------------------------------------------------------- 查

    public File lootFile(String id) {
        var doc = lootDocument(id);
        return doc == null ? new File(file.getParentFile(), "loot.yml") : doc.file();
    }
    public String lootRevision(String id) {
        var doc = lootDocument(id);
        return doc == null ? SafeYaml.revision(new File(file.getParentFile(), "loot.yml")) : doc.revision();
    }
    private DungeonFiles.Document lootDocument(String id) {
        for (var catalog : List.of(documents, generatedDocuments)) {
            for (var doc : catalog.values()) { if (doc.id().equalsIgnoreCase(id)) { return doc; } }
        }
        return null;
    }
    public boolean saveLoot(String id, String key, List<Map<String, Object>> entries) {
        String path = switch (key) {
            case "supply-chest" -> "rewards.supply";
            case "reward-chest" -> "rewards.completion";
            default -> throw new SafeYaml.Problem("未知奖励栏目：" + key);
        };
        var doc = lootDocument(id);
        if (doc == null) {
            if (DungeonFiles.load(file.getParentFile()).documents().containsKey(id.toLowerCase(Locale.ROOT))) {
                throw new SafeYaml.Problem("副本配置来源已变化，请先重载再保存：" + id);
            }
            return false;
        }
        if (!doc.enabled() || (!doc.generated() && !dungeons.containsKey(doc.id()))) { throw new SafeYaml.Problem("副本已禁用或删除：" + id); }
        YamlConfiguration updated = SafeYaml.parse(doc.yaml().saveToString(), doc.file().getName());
        updated.set(path, entries);
        YamlConfiguration normalized = DungeonFiles.normalize(updated);
        LootTables.validateOverlay(doc.id(), normalized, plugin != null && plugin.lootTables() != null && plugin.lootTables().personalCompletion(doc.id()));
        SafeYaml.save(doc.file(), updated, doc.revision());
        (doc.generated() ? generatedDocuments : documents).put(doc.id(), new DungeonFiles.Document(doc.file(), SafeYaml.revision(doc.file()), updated, normalized));
        return true;
    }

    public Collection<DungeonDef> all() {
        return dungeons.values();
    }

    public int size() {
        return dungeons.size();
    }

    /** 名字或 slug 都能查（返回 null 表示没有）。 */
    /**
     * 按**显示名**找副本：忽略颜色代码与大小写。
     *
     * <p>为什么要这个：配置里存的是带颜色的名字（例如 {@code §f测试要塞}），
     * 而玩家在聊天里打的是 {@code 测试要塞} —— 精确匹配（{@link #get}）对不上，
     * 结果"重复用同一个名字新建"会又建一个出来（而不是进那个已有的副本去改）。
     */
    public DungeonDef findByName(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String key = stripColors(raw).trim().toLowerCase(Locale.ROOT);
        if (key.isEmpty()) {
            return null;
        }
        for (DungeonDef def : dungeons.values()) {
            if (stripColors(def.name).trim().toLowerCase(Locale.ROOT).equals(key)) {
                return def;
            }
        }
        return null;
    }

    /** 去掉 §x 颜色代码（§ 后面跟一个字符）。 */
    public static String stripColors(String text) {
        return text == null ? "" : text.replaceAll("§.", "");
    }

    public DungeonDef get(String key) {
        if (key == null) {
            return null;
        }
        DungeonDef direct = dungeons.get(key);
        if (direct != null) {
            return direct;
        }
        for (DungeonDef def : dungeons.values()) {
            if (def.slug != null && def.slug.equalsIgnoreCase(key)) {
                return def;
            }
        }
        return null;
    }

    /** 模糊匹配：先精确（名字/slug），再找唯一一个"包含"的（方便少打字）。 */
    public DungeonDef find(String key) {
        DungeonDef exact = get(key);
        if (exact != null) {
            return exact;
        }
        if (key == null || key.isBlank()) {
            return null;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        List<DungeonDef> matches = new ArrayList<>();
        for (DungeonDef def : dungeons.values()) {
            if (def.name.toLowerCase(Locale.ROOT).contains(lower)
                    || (def.slug != null && def.slug.contains(lower))) {
                matches.add(def);
            }
        }
        return matches.size() == 1 ? matches.get(0) : null;
    }

    public List<String> names() {
        return new ArrayList<>(dungeons.keySet());
    }

    /** 名字里的字符能不能当 yml 的段键（点号会破坏路径式读写，颜色码会毁掉可读性）。 */
    public static String validateName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "名字不能是空的。";
        }
        String name = raw.trim();
        if (name.length() > 24) {
            return "名字太长了（最多 24 个字）。";
        }
        if (name.contains(".")) {
            return "名字里不能有点号（会破坏配置文件的结构）。";
        }
        if (name.contains("§") || name.contains("&")) {
            return "名字里不能有颜色代码（颜色在配置的 display 里写）。";
        }
        if (name.contains(":") || name.contains("/") || name.contains("\\")) {
            return "名字里不能有冒号或斜杠。";
        }
        return null;
    }

    // ---------------------------------------------------------------- 增 / 删

    /** 新建一个副本（只登记配置与世界名；模板世界要另外建）。已存在返回 null。 */
    public DungeonDef create(String rawName) {
        String name = rawName == null ? "" : rawName.trim();
        if (dungeons.keySet().stream().anyMatch(name::equalsIgnoreCase)
                || generatedDocuments.keySet().stream().anyMatch(name::equalsIgnoreCase)
                || (plugin != null && plugin.tier(name) != null)) {
            return null;
        }
        DungeonDef def = new DungeonDef(name);
        def.slug = allocateSlug(name);
        YamlConfiguration old = new YamlConfiguration(); def.writeTo(old);
        YamlConfiguration fresh = DungeonFiles.export(name, false, old, null);
        DungeonDef configured = DungeonDef.from(name, DungeonFiles.normalize(fresh));
        configured.slug = def.slug; def = configured;
        var previous = documents.get(name);
        File destination = previous == null ? new File(file.getParentFile(), "dungeons/" + def.slug + ".yml") : previous.file();
        if (previous == null && destination.exists()) { throw new SafeYaml.Problem("不覆盖已有配置：" + destination); }
        documents.put(name, new DungeonFiles.Document(destination, previous == null ? SafeYaml.MISSING : previous.revision(), fresh, DungeonFiles.normalize(fresh)));
        dungeons.put(name, def);
        try { save(); }
        catch (SafeYaml.Problem failure) { dungeons.remove(name); if (previous == null) { documents.remove(name); } else { documents.put(name, previous); } throw failure; }
        log().info("新建自建副本「" + name + "」，世界名 " + def.slug);
        return def;
    }

    /** 分配一个没被占用的 slug（撞了就加 _2 / _3…）。 */
    private String allocateSlug(String name) {
        String base = Names.slugOf(name);
        Set<String> used = new LinkedHashSet<>();
        for (DungeonDef def : dungeons.values()) {
            if (def.slug != null) {
                used.add(def.slug.toLowerCase(Locale.ROOT));
            }
        }
        for (String key : registry.getConfigurationSection("dungeons") == null
                ? Set.<String>of() : registry.getConfigurationSection("dungeons").getKeys(false)) {
            String stored = registry.getString("dungeons." + key + ".slug");
            if (stored != null) {
                used.add(stored.toLowerCase(Locale.ROOT));
            }
        }
        String slug = base;
        int suffix = 2;
        while (used.contains(slug.toLowerCase(Locale.ROOT))) {
            slug = base + "_" + suffix++;
        }
        return slug;
    }

    /**
     * 删除一个副本：配置与登记都清掉，模板文件夹**不硬删**，挪进
     * {@code templates/_deleted/<slug>-<时间>/} 留一条退路（符合项目一贯做法）。
     */
    public boolean delete(String key, WorldStore store) {
        DungeonDef def = get(key);
        if (def == null) {
            return false;
        }
        if (store == null) { throw new SafeYaml.Problem("模板存储不可用，未删除副本"); }
        YamlConfiguration previousYaml = SafeYaml.parse(yaml.saveToString(), "删除前副本定义");
        YamlConfiguration previousRegistry = SafeYaml.parse(registry.saveToString(), "删除前登记");
        Map<String, DungeonDef> previousDefinitions = new LinkedHashMap<>(dungeons);
        Map<String, DungeonFiles.Document> previousDocuments = new LinkedHashMap<>(documents);
        String previousFileRevision = fileRevision;
        String previousRegistryRevision = registryRevision;
        File template = store.templateFolder(def.slug);
        File archived = null;
        if (template.exists()) {
            if (!template.isDirectory()) { throw new SafeYaml.Problem("模板路径不是目录，未删除副本：" + template); }
            File graveyard = new File(store.templatesRoot().getParentFile(), "_deleted");
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new java.util.Date());
            archived = new File(graveyard, def.slug + "-" + stamp + "-" + UUID.randomUUID());
            try {
                Files.createDirectories(graveyard.toPath());
                // No REPLACE_EXISTING or ATOMIC_MOVE: an occupied destination must never be replaced.
                Files.move(template.toPath(), archived.toPath());
            } catch (IOException failure) {
                throw new SafeYaml.Problem("模板未能移入回收站，未删除副本配置：" + failure.getMessage(), failure);
            }
        }
        dungeons.remove(def.name);
        yaml.set("dungeons." + def.name, null);
        registry.set("dungeons." + def.name, null);
        try { save(); }
        catch (RuntimeException failure) {
            dungeons.clear(); dungeons.putAll(previousDefinitions);
            yaml = previousYaml;
            registry = previousRegistry;
            documents = previousDocuments;
            fileRevision = previousFileRevision;
            registryRevision = previousRegistryRevision;
            if (archived != null) {
                try { Files.move(archived.toPath(), template.toPath()); }
                catch (IOException restore) {
                    failure.addSuppressed(restore);
                    throw new SafeYaml.Problem("删除失败且模板未能回原位，原模板保留在回收目录，请核对：" + archived, failure);
                }
            }
            if (failure instanceof SafeYaml.Problem problem) { throw problem; }
            throw new SafeYaml.Problem("删除副本失败，已尝试恢复模板与登记：" + failure.getMessage(), failure);
        }
        if (archived != null) { plugin.getLogger().info("模板已移进 templates/_deleted/" + archived.getName()); }
        plugin.getLogger().info("已删除自建副本「" + def.name + "」");
        return true;
    }
}
