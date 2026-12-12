package org.openfiesta.storage;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class LoadedRegionTracker {
    record Region(String dimension, int x, int z) {}

    private record Chunk(String dimension, int x, int z) {}

    private final Set<Chunk> chunks = new HashSet<>();

    synchronized void loaded(String dimension, int chunkX, int chunkZ) {
        chunks.add(new Chunk(dimension, chunkX, chunkZ));
    }

    synchronized void unloaded(String dimension, int chunkX, int chunkZ) {
        chunks.remove(new Chunk(dimension, chunkX, chunkZ));
    }

    synchronized List<Region> snapshot() {
        Set<Region> regions = new HashSet<>();
        for (Chunk chunk : chunks) {
            regions.add(new Region(chunk.dimension(), Math.floorDiv(chunk.x(), 32), Math.floorDiv(chunk.z(), 32)));
        }
        List<Region> result = new ArrayList<>(regions);
        result.sort(Comparator.comparing(Region::dimension).thenComparingInt(Region::x).thenComparingInt(Region::z));
        return result;
    }
}
