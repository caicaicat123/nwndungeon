package nwndungeon;

import com.google.gson.Gson;
import org.bukkit.configuration.file.YamlConfiguration;
import java.util.*;

/** Main-thread, read-only authoring API. Command responses use contract version 1. */
public final class DungeonTools {
    private static final Gson JSON = new Gson();
    private static final int PAGE_SIZE = 20;
    private DungeonTools() {}

    /** Validate a v2 document and resolve all explicit Mythic references against the live provider. */
    public static Map<String, Object> inspect(YamlConfiguration yaml) {
        var normalized = DungeonFiles.normalize(yaml);
        var result = new LinkedHashMap<String, Object>();
        result.put("id", yaml.getString("id"));
        result.put("kind", yaml.getString("kind"));
        result.put("enabled", yaml.getBoolean("enabled", true));
        var carriers = new TreeMap<String, String>();
        if (yaml.getBoolean("enabled", true)) {
            var def = DungeonDef.from(yaml.getString("id"), normalized);
            Set<String> refs = new TreeSet<>();
            refs.add(def.boss.type);
            List<String> waves = new ArrayList<>(def.boss.waves);
            waves.add(def.boss.guards);
            for (var stage : def.stages) waves.addAll(stage.waves);
            for (String wave : waves) for (var item : WaveSpec.parse(wave)) refs.add(item.name());
            for (String ref : refs) {
                if (MythicMobsSupport.reference(ref)) carriers.put(ref, MythicMobsSupport.type(ref).name());
            }
        }
        result.put("mythicCarriers", carriers);
        return result;
    }

    static String command(NWNDungeon host, boolean allowed, String[] args) {
        var response = new LinkedHashMap<String, Object>();
        response.put("apiVersion", 1);
        if (!allowed) {
            response.put("ok", false);
            response.put("error", "forbidden");
            return JSON.toJson(response);
        }
        try {
            String op = args.length > 1 ? args[1] : "status";
            Object data = switch (op) {
                case "status" -> {
                    if (args.length > 2) throw new IllegalArgumentException("usage: api status");
                    yield Map.of("plugin", host.getDescription().getVersion(), "schemaVersion", 2,
                            "mythicAvailable", MythicMobsSupport.available(), "mythicStatus", MythicMobsSupport.status(),
                            "operations", List.of("status","mobs","dungeons","resolve","check"));
                }
                case "mobs", "dungeons" -> {
                    if (args.length > 3) throw new IllegalArgumentException("expected optional page number");
                    int page = args.length == 3 ? Integer.parseInt(args[2]) : 1;
                    var ids = op.equals("mobs") ? MythicMobsSupport.mobIds()
                            : DungeonFiles.load(host.getDataFolder()).documents().values().stream()
                                    .map(DungeonFiles.Document::id).sorted().toList();
                    if (page < 1 || page > Math.max(1, (ids.size()+PAGE_SIZE-1)/PAGE_SIZE))
                        throw new IllegalArgumentException("page out of range");
                    int start = (page-1)*PAGE_SIZE;
                    yield Map.of("page",page,"pageSize",PAGE_SIZE,"total",ids.size(),
                            "ids",ids.subList(start,Math.min(start+PAGE_SIZE,ids.size())));
                }
                case "resolve" -> {
                    if (args.length != 3) throw new IllegalArgumentException("usage: api resolve MM:ID");
                    yield Map.of("id",MythicMobsSupport.id(args[2]),"carrier",MythicMobsSupport.type(args[2]).name());
                }
                case "check" -> {
                    if (args.length < 3) throw new IllegalArgumentException("usage: api check <dungeon id>");
                    String id = String.join(" ",Arrays.copyOfRange(args,2,args.length)).toLowerCase(Locale.ROOT);
                    var doc = DungeonFiles.load(host.getDataFolder()).documents().get(id);
                    if (doc == null) throw new IllegalArgumentException("unknown dungeon id");
                    yield inspect(doc.yaml());
                }
                default -> throw new IllegalArgumentException("unknown operation");
            };
            response.put("ok", true);
            response.put("data", data);
        } catch (RuntimeException e) {
            response.put("ok", false);
            response.put("error", Objects.toString(e.getMessage(), e.getClass().getSimpleName()));
        }
        return JSON.toJson(response);
    }
}
