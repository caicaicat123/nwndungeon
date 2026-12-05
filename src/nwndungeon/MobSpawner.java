package nwndungeon;

import org.bukkit.Chunk;
import org.bukkit.Difficulty;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Chicken;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Flying;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Zombie;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.util.BoundingBox;

import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** 两种副本共用的生成入口：检查体型、落脚点、防自然消失和生成结果。仅主线程调用。 */
public final class MobSpawner {
    public static final int MAX_WAVE_SIZE = 256;
    private static final int SEARCH_RADIUS = 4;
    private static final int[] HEIGHT_OFFSETS = {0, 1, -1, 2, -2};

    public static final class Failure extends RuntimeException {
        public Failure(String message) { super(message); }
        public Failure(String message, Throwable cause) { super(message, cause); }
    }

    private MobSpawner() { }

    public static boolean supported(EntityType type) {
        Class<? extends Entity> clazz = type == null ? null : type.getEntityClass();
        return type != null && type.isSpawnable() && clazz != null
                && org.bukkit.entity.Mob.class.isAssignableFrom(clazz);
    }

    public static EntityType resolve(String name) {
        if (MythicMobsSupport.reference(name)) { return MythicMobsSupport.type(name); }
        if ("CHICKEN_JOCKEY".equalsIgnoreCase(name)) { return EntityType.ZOMBIE; }
        if ("CHARGED_CREEPER".equalsIgnoreCase(name)) { return EntityType.CREEPER; }
        try {
            EntityType type = EntityType.valueOf(name.trim().toUpperCase(java.util.Locale.ROOT));
            if (!supported(type)) { throw new IllegalArgumentException("非战斗怪物"); }
            return type;
        } catch (RuntimeException e) { throw new Failure("无效的战斗怪物：" + name, e); }
    }

    public static LivingEntity spawn(World world, Location at, String reference,
                                     Consumer<LivingEntity> configure, Predicate<Location> inside) {
        EntityType type = resolve(reference);
        if (!MythicMobsSupport.reference(reference)) { return spawn(world, at, type, configure, inside); }
        if (world.getDifficulty() == Difficulty.PEACEFUL) { throw new Failure("和平难度不能生成神话战斗怪"); }
        LivingEntity shape = null, created = null;
        try {
            at.getChunk().load();
            shape = world.createEntity(at, type.getEntityClass().asSubclass(LivingEntity.class));
            LivingEntity probe = shape;
            Location spot = findSafeSpot(world, at, shape.getWidth(), shape.getHeight(),
                    point -> inside.test(point) && !probe.collidesAt(point));
            created = MythicMobsSupport.spawn(reference, spot);
            // 不执行NWNDungeon模板/首领属性回调：Mythic的onSpawn、装备、技能与生命值是完整定义。
            Location actual = created.getLocation();
            if (!created.isValid() || created.isDead() || created.getHealth() <= 0
                    || !world.equals(actual.getWorld()) || !inside.test(actual)
                    || actual.distanceSquared(spot) > 36 || !clearBody(world, actual, created.getWidth(), created.getHeight(), true)
                    || created.collidesAt(actual)) { throw new Failure("神话怪生成被取消或生成后位置/体型不安全：" + reference); }
            if (!MythicMobsSupport.managed(created)) { throw new Failure("神话怪未登记为活动实例：" + reference); }
            created.setPersistent(true);
            created.setRemoveWhenFarAway(false);
            return created;
        } catch (RuntimeException | LinkageError e) {
            if (created != null) { MythicMobsSupport.remove(created); }
            if (e instanceof Failure failure) { throw failure; }
            throw new Failure("神话怪生成失败：" + reference + "：" + e.getMessage(), e);
        } finally { if (shape != null) { shape.remove(); } }
    }

    public static LivingEntity spawn(World world, Location at, EntityType type,
                                      Consumer<LivingEntity> configure) {
        return spawn(world, at, type, configure, point -> true);
    }

    /** A baby zombie riding a chicken. The tracked enemy is the baby zombie; the chicken is its vehicle. */
    public static LivingEntity spawnChickenJockey(World world, Location at, Consumer<LivingEntity> configure) {
        LivingEntity rider = spawn(world, at, EntityType.ZOMBIE, configure, point -> true);
        if (!(rider instanceof Zombie zombie)) {
            throw new Failure("鸡骑士的骑手不是僵尸：" + rider.getType());
        }
        zombie.setBaby(true);
        Chicken chicken = world.spawn(zombie.getLocation(), Chicken.class,
                CreatureSpawnEvent.SpawnReason.CUSTOM, entity -> { });
        chicken.setPersistent(true);
        chicken.setRemoveWhenFarAway(false);
        chicken.addPassenger(zombie);
        return zombie;
    }

    /** A creeper with the lightning powered flag set; map explosion damage is disabled by the plugin. */
    public static LivingEntity spawnChargedCreeper(World world, Location at, Consumer<LivingEntity> configure) {
        LivingEntity entity = spawn(world, at, EntityType.CREEPER, configure, point -> true);
        if (!(entity instanceof Creeper creeper)) {
            throw new Failure("闪电苦力怕生成类型错误：" + entity.getType());
        }
        creeper.setPowered(true);
        return creeper;
    }

    public static LivingEntity spawn(World world, Location at, EntityType type,
                                      Consumer<LivingEntity> configure, Predicate<Location> inside) {
        if (!supported(type)) {
            throw new Failure("不支持的战斗怪物类型：" + type);
        }
        Class<? extends LivingEntity> clazz = type.getEntityClass().asSubclass(LivingEntity.class);
        boolean aerial = Flying.class.isAssignableFrom(clazz);
        if (world.getDifficulty() == Difficulty.PEACEFUL && Monster.class.isAssignableFrom(clazz)) {
            throw new Failure("副本世界处于和平难度，不能生成 " + type);
        }
        LivingEntity probe = null;
        LivingEntity[] created = {null};
        double[] configuredMaximum = {Double.NaN};
        try {
            at.getChunk().load();
            // 创建但不加入世界：先取得当前版本、当前模板的真实体型。
            probe = world.createEntity(at, clazz);
            if (configure != null) { configure.accept(probe); }
            LivingEntity shape = probe;
            // 幻翼等飞行怪可以真正悬空生成，不再强行找一格地板；这才能让空战怪出现在航段中间。
            Location spot = aerial
                    ? findAirSpot(world, at, shape.getWidth(), shape.getHeight(),
                            point -> inside.test(point) && !shape.collidesAt(point))
                    : findSafeSpot(world, at, shape.getWidth(), shape.getHeight(),
                            point -> inside.test(point) && !shape.collidesAt(point));
            // 必须保留原版生成初始化：false 会让骷髅无弓、凋灵骷髅无剑。
            // Bukkit 在原版初始化之后调用 consumer，自定义模板仍可覆盖装备。
            LivingEntity spawned = world.spawn(spot, clazz, CreatureSpawnEvent.SpawnReason.CUSTOM, true, entity -> {
                created[0] = entity;
                if (configure != null) {
                    configure.accept(entity);
                    var health = entity.getAttribute(org.bukkit.attribute.Attribute.GENERIC_MAX_HEALTH);
                    if (health != null) { configuredMaximum[0] = health.getValue(); }
                }
                // 原版初始化可能改变年龄或史莱姆尺寸，以最终体型复核，避免塞进墙里。
                if (!clearBody(world, spot, entity.getWidth(), entity.getHeight(), !aerial) || entity.collidesAt(spot)) {
                    throw new Failure("原版初始化后的怪物体型无法安全容纳：" + type);
                }
                entity.setPersistent(true);
                entity.setRemoveWhenFarAway(false);
            });
            if (spawned == null || !spawned.isValid() || spawned.isDead() || spawned.getHealth() <= 0) {
                throw new Failure("生成被取消或怪物在生成时失效：" + type + " @ " + spot);
            }
            // 生成监听器可能移动实体或修改体型/方块。登记前复核最终位置。
            Location actual = spawned.getLocation();
            if (!world.equals(actual.getWorld()) || !inside.test(actual)
                    || actual.distanceSquared(spot) > 36
                    || !clearBody(world, actual, spawned.getWidth(), spawned.getHeight(), !aerial)
                    || spawned.collidesAt(actual)) {
                throw new Failure("怪物生成后的落点或体型不安全：" + type + " @ " + actual);
            }
            spawned.setPersistent(true);
            spawned.setRemoveWhenFarAway(false);
            // CreatureSpawnEvent 在配置回调之后触发，可能把首领属性重置回旧值。
            if (Double.isFinite(configuredMaximum[0]) && !MythicMobsSupport.managed(spawned)) {
                MobHealth.apply(spawned, configuredMaximum[0]);
            }
            return spawned;
        } catch (RuntimeException | LinkageError e) {
            if (created[0] != null) { MythicMobsSupport.remove(created[0]); }
            if (e instanceof Failure failure) { throw failure; }
            throw new Failure("生成 " + type + " 失败：" + e.getMessage(), e);
        } finally {
            if (probe != null) { probe.remove(); }
        }
    }

    /** 最多横向找 4 格、上下找 2 格；不穿楼层、不铺台、不改建筑。 */
    public static Location findSafeSpot(World world, Location at, double width, double height,
                                         Predicate<Location> fits) {
        for (int radius = 0; radius <= SEARCH_RADIUS; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) { continue; }
                    int x = at.getBlockX() + dx;
                    int z = at.getBlockZ() + dz;
                    for (int dy : HEIGHT_OFFSETS) {
                        int floorY = at.getBlockY() + dy - 1;
                        if (floorY < world.getMinHeight() || floorY >= world.getMaxHeight() - 1) { continue; }
                        Block floor = world.getBlockAt(x, floorY, z);
                        if (!floor.getType().isSolid() || dangerous(floor.getType())) { continue; }
                        double y = floor.getBoundingBox().getMaxY();
                        Location candidate = new Location(world, x + 0.5, y, z + 0.5);
                        if (y + height >= world.getMaxHeight() || !world.getWorldBorder().isInside(candidate)) {
                            continue;
                        }
                        if (clearBody(world, candidate, width, height, true) && fits.test(candidate)) {
                            return candidate;
                        }
                    }
                }
            }
        }
        throw new Failure("标记点附近没有安全落脚点：" + at.getBlockX() + ","
                + at.getBlockY() + "," + at.getBlockZ());
    }

    /** 飞行怪专用：不要求脚下一格地板，只要求整个身体不穿墙、不碰液体。 */
    public static Location findAirSpot(World world, Location at, double width, double height,
                                       Predicate<Location> fits) {
        for (int radius = 0; radius <= SEARCH_RADIUS; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) { continue; }
                    int x = at.getBlockX() + dx;
                    int z = at.getBlockZ() + dz;
                    for (int dy : HEIGHT_OFFSETS) {
                        int y = at.getBlockY() + dy;
                        if (y < world.getMinHeight() || y + height >= world.getMaxHeight()) { continue; }
                        Location candidate = new Location(world, x + 0.5, y, z + 0.5);
                        if (!world.getWorldBorder().isInside(candidate)) { continue; }
                        if (clearBody(world, candidate, width, height, false) && fits.test(candidate)) {
                            return candidate;
                        }
                    }
                }
            }
        }
        throw new Failure("空中刷怪点周围没有净空：" + at.getBlockX() + ","
                + at.getBlockY() + "," + at.getBlockZ());
    }

    private static boolean clearBody(World world, Location at, double width, double height, boolean requireFloor) {
        double half = Math.max(0.1, width / 2.0) - 0.001;
        BoundingBox body = new BoundingBox(at.getX() - half, at.getY() + 0.001, at.getZ() - half,
                at.getX() + half, at.getY() + height - 0.001, at.getZ() + half);
        for (int x = (int) Math.floor(body.getMinX()); x <= (int) Math.floor(body.getMaxX()); x++) {
            for (int z = (int) Math.floor(body.getMinZ()); z <= (int) Math.floor(body.getMaxZ()); z++) {
                if (requireFloor) {
                    Block support = world.getBlockAt(x, (int) Math.floor(at.getY() - 0.001), z);
                    if (!support.getType().isSolid() || dangerous(support.getType())
                            || Math.abs(support.getBoundingBox().getMaxY() - at.getY()) > 0.01) { return false; }
                }
                for (int y = (int) Math.floor(body.getMinY()); y <= (int) Math.floor(body.getMaxY()); y++) {
                    Block block = world.getBlockAt(x, y, z);
                    if (block.isLiquid() || dangerous(block.getType())) { return false; }
                    if (!block.isPassable() && block.getBoundingBox().overlaps(body)) { return false; }
                }
            }
        }
        return true;
    }

    private static boolean dangerous(Material type) {
        return switch (type) {
            case LAVA, FIRE, SOUL_FIRE, MAGMA_BLOCK, CACTUS, CAMPFIRE, SOUL_CAMPFIRE,
                    POWDER_SNOW, SWEET_BERRY_BUSH, WITHER_ROSE, WATER, BUBBLE_COLUMN -> true;
            default -> false;
        };
    }

    /** 优先使用手里的实体引用定位实际区块，再加载实体；禁止只看过期的最后位置就补刷。 */
    public static LivingEntity find(World world, UUID id, LivingEntity reference, Location lastSeen) {
        if (id == null) { return null; }
        if (reference != null && !reference.isDead() && reference.isValid()
                && !world.equals(reference.getWorld())) {
            throw new Failure("副本怪物被移到了其他世界：" + id);
        }
        if (reference != null && !reference.isDead() && reference.isValid()
                && world.equals(reference.getWorld())) { return reference; }
        Entity known = org.bukkit.Bukkit.getEntity(id);
        if (known instanceof LivingEntity living && !living.isDead() && living.isValid()
                && world.equals(living.getWorld())) { return living; }
        Location point = reference != null && world.equals(reference.getWorld()) ? reference.getLocation() : lastSeen;
        if (point != null && world.equals(point.getWorld())) {
            Chunk chunk = point.getChunk();
            chunk.load();
            for (Entity entity : chunk.getEntities()) {
                if (id.equals(entity.getUniqueId()) && entity instanceof LivingEntity living
                        && living.isValid() && !living.isDead()) { return living; }
            }
        }
        return null;
    }

    public static boolean entitiesReady(Location at) {
        if (at == null) { return false; }
        Chunk chunk = at.getChunk();
        chunk.load();
        chunk.getEntities();
        return chunk.isEntitiesLoaded();
    }
}
