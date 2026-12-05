package nwndungeon;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Pure coordinate planning. Existing dirty chunks must be loaded without generating empty space. */
final class ChunkPreparation {
    record Request(int x, int z, boolean generate) {
        long key() { return ((long) x << 32) | (z & 0xffffffffL); }
    }

    static List<Request> plan(int originX, int originZ, int rooms,
                              int dirtyMinX, int dirtyMinZ, int dirtyMaxX, int dirtyMaxZ) {
        if (rooms < 1 || dirtyMinX > dirtyMaxX || dirtyMinZ > dirtyMaxZ) {
            throw new IllegalArgumentException("Invalid preparation bounds");
        }
        Map<Long, Request> chunks = new LinkedHashMap<>();
        for (int x = dirtyMinX >> 4; x <= dirtyMaxX >> 4; x++) {
            for (int z = dirtyMinZ >> 4; z <= dirtyMaxZ >> 4; z++) {
                Request request = new Request(x, z, false);
                chunks.put(request.key(), request);
            }
        }
        int end = originX + (rooms - 1) * DungeonBuilder.PITCH + DungeonBuilder.ROOM;
        for (int x = (originX - 16) >> 4; x <= (end + 16) >> 4; x++) {
            for (int z = (originZ - 16) >> 4; z <= (originZ + DungeonBuilder.ROOM + 20) >> 4; z++) {
                Request request = new Request(x, z, true);
                chunks.put(request.key(), request);
            }
        }
        return new ArrayList<>(chunks.values());
    }
}
