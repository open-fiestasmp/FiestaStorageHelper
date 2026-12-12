package org.openfiesta.storage;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class LoadedRegionTracker {
    record Region(String dimension, int x, int z) {}

    private record Chunk(String dimension, int x, int z) {}

    private final Set<Chunk> chunks = new HashSet<>();
    private final Map<Region, Integer> regionChunkCounts = new HashMap<>();

    synchronized void loaded(String dimension, int chunkX, int chunkZ) {
        Chunk chunk = new Chunk(dimension, chunkX, chunkZ);
        if (chunks.add(chunk)) {
            Region region = regionAt(dimension, chunkX, chunkZ);
            regionChunkCounts.merge(region, 1, Integer::sum);
        }
    }

    synchronized void unloaded(String dimension, int chunkX, int chunkZ) {
        if (!chunks.remove(new Chunk(dimension, chunkX, chunkZ))) {
            return;
        }
        Region region = regionAt(dimension, chunkX, chunkZ);
        regionChunkCounts.computeIfPresent(region, (key, count) -> count == 1 ? null : count - 1);
    }

    synchronized List<Region> snapshot() {
        List<Region> result = new ArrayList<>(regionChunkCounts.keySet());
        result.sort(Comparator.comparing(Region::dimension).thenComparingInt(Region::x).thenComparingInt(Region::z));
        return result;
    }

    private static Region regionAt(String dimension, int chunkX, int chunkZ) {
        return new Region(dimension, Math.floorDiv(chunkX, 32), Math.floorDiv(chunkZ, 32));
    }
}
