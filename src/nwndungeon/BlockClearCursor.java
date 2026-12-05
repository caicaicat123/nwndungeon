package nwndungeon;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;

/** Visits the same inclusive clear box, skipping unloaded chunks before enumerating their blocks. */
final class BlockClearCursor implements Iterator<Runnable>, Runnable {
    private final World world;
    private final int minX, minY, minZ, maxX, maxY, maxZ;
    private final int maxChunkX, maxChunkZ;
    private int nextChunkX, nextChunkZ;
    private boolean active;
    private int x, y, z, endX, endZ, startX, startZ;
    private int bx, by, bz;

    BlockClearCursor(World world, Location min, Location max) {
        this.world = Objects.requireNonNull(world);
        minX = min.getBlockX(); minY = min.getBlockY(); minZ = min.getBlockZ();
        maxX = max.getBlockX(); maxY = max.getBlockY(); maxZ = max.getBlockZ();
        if (minX > maxX || minY > maxY || minZ > maxZ) throw new IllegalArgumentException("清理范围无效");
        nextChunkX = minX >> 4; nextChunkZ = minZ >> 4;
        maxChunkX = maxX >> 4; maxChunkZ = maxZ >> 4;
    }

    @Override public boolean hasNext() {
        while (!active && nextChunkX <= maxChunkX) {
            int chunkX = nextChunkX, chunkZ = nextChunkZ;
            if (++nextChunkZ > maxChunkZ) { nextChunkZ = minZ >> 4; nextChunkX++; }
            // Do not generate or load new chunks just to clear unused void space.
            if (!world.isChunkLoaded(chunkX, chunkZ)) continue;
            startX = Math.max(minX, chunkX << 4); endX = Math.min(maxX, (chunkX << 4) + 15);
            startZ = Math.max(minZ, chunkZ << 4); endZ = Math.min(maxZ, (chunkZ << 4) + 15);
            x = startX; y = minY; z = startZ; active = true;
        }
        return active;
    }

    /** The caller must execute each returned operation before asking for the next one. */
    @Override public Runnable next() {
        if (!hasNext()) throw new NoSuchElementException();
        bx = x; by = y; bz = z;
        if (++y > maxY) {
            y = minY;
            if (++z > endZ) { z = startZ; if (++x > endX) active = false; }
        }
        return this;
    }

    @Override public void run() {
        // A chunk may have unloaded after hasNext(); never turn cleanup into synchronous loading.
        if (!world.isChunkLoaded(bx >> 4, bz >> 4)) return;
        Block block = world.getBlockAt(bx, by, bz);
        if (!block.getType().isAir()) block.setType(Material.AIR, false);
    }
}
