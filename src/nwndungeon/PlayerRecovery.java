package nwndungeon;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.nio.file.Files;
import java.util.UUID;
import java.util.logging.Level;

/** Write the return state before admission; consume it only after a successful, saved return. */
public final class PlayerRecovery {
    public enum Result { NONE, RESTORED, PENDING }
    private final NWNDungeon plugin;
    private final File folder;

    public PlayerRecovery(NWNDungeon plugin) {
        this(plugin, new File(plugin.getDataFolder(), "player-recovery"));
    }

    PlayerRecovery(NWNDungeon plugin, File folder) {
        this.plugin = plugin;
        this.folder = folder;
    }

    private File file(UUID id) { return new File(folder, id + ".yml"); }
    public boolean has(UUID id) { return Files.exists(file(id).toPath()); }

    /** An outstanding record must never be overwritten by another admission. */
    public boolean capture(Player player) {
        File file = file(player.getUniqueId());
        try {
            if (has(player.getUniqueId())) {
                throw new IllegalStateException("仍有未完成的回城恢复，请先离开副本或重新登录");
            }
            Location origin = player.getLocation();
            if (origin.getWorld() == null || !finite(origin)) {
                throw new IllegalArgumentException("进本前的位置无效");
            }
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.set("schema-version", 1);
            yaml.set("player", player.getUniqueId().toString());
            yaml.set("world", origin.getWorld().getUID().toString());
            yaml.set("world-name", origin.getWorld().getName());
            yaml.set("x", origin.getX()); yaml.set("y", origin.getY()); yaml.set("z", origin.getZ());
            yaml.set("yaw", (double) origin.getYaw()); yaml.set("pitch", (double) origin.getPitch());
            yaml.set("mode", player.getGameMode().name());
            yaml.set("allow-flight", player.getAllowFlight());
            yaml.set("flying", player.isFlying());
            SafeYaml.save(file, yaml, SafeYaml.MISSING);
            return true;
        } catch (RuntimeException failure) {
            report(player, "不能保存进本前状态，已取消进入", failure);
            return false;
        }
    }

    /** Missing worlds, dead players and cancelled teleports keep the original record for retry. */
    public Result restore(Player player, boolean returnToEntrance) {
        return restore(player, returnToEntrance, false);
    }

    /** During shutdown keep a ticket through the next login's vanilla ability initialization. */
    public Result restore(Player player, boolean returnToEntrance, boolean retainForLogin) {
        File file = file(player.getUniqueId());
        if (!has(player.getUniqueId())) { return Result.NONE; }
        if (!player.isOnline() || player.isDead()) { return Result.PENDING; }
        try {
            String revision = SafeYaml.revision(file);
            YamlConfiguration yaml = SafeYaml.read(file);
            if (yaml.getInt("schema-version") != 1
                    || !player.getUniqueId().toString().equals(yaml.getString("player"))) {
                throw new IllegalStateException("回城记录版本或玩家编号不匹配");
            }
            UUID worldId = UUID.fromString(yaml.getString("world", ""));
            World originWorld = Bukkit.getWorld(worldId);
            for (String key : new String[]{"x", "y", "z", "yaw", "pitch"}) {
                if (!(yaml.get(key) instanceof Number) || !Double.isFinite(yaml.getDouble(key))) {
                    throw new IllegalStateException("回城记录坐标无效：" + key);
                }
            }
            GameMode mode = GameMode.valueOf(yaml.getString("mode", ""));
            if (!(yaml.get("allow-flight") instanceof Boolean) || !(yaml.get("flying") instanceof Boolean)) {
                throw new IllegalStateException("回城记录飞行状态无效");
            }
            Location origin = new Location(originWorld, yaml.getDouble("x"), yaml.getDouble("y"),
                    yaml.getDouble("z"), (float) yaml.getDouble("yaw"), (float) yaml.getDouble("pitch"));
            if (!finite(origin)) { throw new IllegalStateException("回城记录位置无效"); }
            // A reused name must not send someone into a different world's coordinates.
            // Evacuate to the primary world if necessary, retaining the original ticket for retry.
            boolean missingWorld = originWorld == null;
            Location target = returnToEntrance && !missingWorld ? origin : Bukkit.getWorlds().get(0).getSpawnLocation();
            if (!player.teleport(target)) { return Result.PENDING; }
            player.setGameMode(mode);
            boolean allowFlight = yaml.getBoolean("allow-flight");
            player.setAllowFlight(allowFlight);
            player.setFlying(allowFlight && yaml.getBoolean("flying"));
            player.setFallDistance(0);
            player.getPersistentDataContainer().remove(new NamespacedKey(plugin, "prev_gamemode"));
            // Persist the restored location/state before removing our crash-recovery evidence.
            player.saveData();
            if (missingWorld) {
                player.sendMessage("§5[副本]§r §e原世界未加载，已先返回主世界；原回城记录仍保留，世界恢复后可用 /nwd leave 重试。");
                return Result.PENDING;
            }
            if (retainForLogin) { return Result.PENDING; }
            if (!SafeYaml.revision(file).equals(revision)) {
                throw new IllegalStateException("恢复期间回城记录被修改，保留新记录");
            }
            Files.delete(file.toPath());
            return Result.RESTORED;
        } catch (Exception failure) {
            report(player, "回城恢复尚未完成，记录已保留；请联系管理员检查后重试 /nwd leave", failure);
            return Result.PENDING;
        }
    }

    private static boolean finite(Location at) {
        return Double.isFinite(at.getX()) && Double.isFinite(at.getY()) && Double.isFinite(at.getZ())
                && Float.isFinite(at.getYaw()) && Float.isFinite(at.getPitch());
    }

    private void report(Player player, String message, Exception failure) {
        player.sendMessage("§5[副本]§r §c" + message);
        plugin.getLogger().log(Level.WARNING, message + " 玩家=" + player.getUniqueId(), failure);
    }
}
