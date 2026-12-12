package org.openfiesta.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

final class LoadedRegionTrackerTest {
    @Test
    void groupsLoadedChunksIntoStableUniqueRegions() {
        LoadedRegionTracker tracker = new LoadedRegionTracker();
        tracker.loaded("overworld", -1, 31);
        tracker.loaded("overworld", -2, 30);
        tracker.loaded("overworld", 32, 0);
        tracker.loaded("nether", 0, 0);

        assertEquals(List.of(
                new LoadedRegionTracker.Region("nether", 0, 0),
                new LoadedRegionTracker.Region("overworld", -1, 0),
                new LoadedRegionTracker.Region("overworld", 1, 0)), tracker.snapshot());
    }

    @Test
    void unloadRemovesOnlyTheMatchingChunk() {
        LoadedRegionTracker tracker = new LoadedRegionTracker();
        tracker.loaded("overworld", 0, 0);
        tracker.loaded("overworld", 1, 0);
        tracker.unloaded("overworld", 0, 0);

        assertEquals(List.of(new LoadedRegionTracker.Region("overworld", 0, 0)), tracker.snapshot());
    }

    @Test
    void duplicateEventsDoNotChangeRegionCounts() {
        LoadedRegionTracker tracker = new LoadedRegionTracker();
        tracker.loaded("overworld", -1, -1);
        tracker.loaded("overworld", -1, -1);
        tracker.loaded("overworld", -2, -2);
        tracker.unloaded("overworld", -1, -1);
        tracker.unloaded("overworld", -1, -1);

        assertEquals(List.of(new LoadedRegionTracker.Region("overworld", -1, -1)), tracker.snapshot());

        tracker.unloaded("overworld", -2, -2);
        assertEquals(List.of(), tracker.snapshot());
    }
}
