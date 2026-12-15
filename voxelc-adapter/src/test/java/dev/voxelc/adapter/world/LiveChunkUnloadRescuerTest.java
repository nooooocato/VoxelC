package dev.voxelc.adapter.world;

import dev.voxelc.adapter.lod.RadialHorizonQuadtreeStreamer;
import dev.voxelc.adapter.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.core.lod.VclodCodec;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TDD tests for {@link LiveChunkUnloadRescuer}: verifies persisted/pure-RAM skip rules,
 * per-frame {@code 0.30 ms} Render-Thread budget cap, and pure-archive {@code LOD 1} rescue
 * without bypassing {@link RadialHorizonQuadtreeStreamer}.
 */
final class LiveChunkUnloadRescuerTest {

    private static VclodCodec.RegionEntry lod1Entry(int sx, int sy, int sz) {
        int[] quads = {
                (2 << 20) | (3 << 16) | (3 << 12) | (sx & 7),
                1 | (3 << QuadData.POROSITY_AO2_SHIFT)
        };
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz), (byte) 1, (short) 0x7FFF, (byte) 0xF0,
                quads, new int[]{0xFFFFFFFF, 0xFF79C05A});
    }

    @Test
    void needsArchiveRescueCoversPureRamPersistedAndShedColumns(@TempDir Path tempDir) {
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            // Pure-RAM unpersisted region (0, 0) has column (2, 2) archived, but NOT (3, 2).
            cache.putEntry(lod1Entry(2, 4, 2), 1_000L);
            assertFalse(cache.hasAnyKnownPyramidPages());
            assertFalse(LiveChunkUnloadRescuer.needsArchiveRescue(cache, 2, 2),
                    "Column already archived in pure RAM must skip redundant unload capture");
            assertTrue(LiveChunkUnloadRescuer.needsArchiveRescue(cache, 3, 2),
                    "Missing column in pure-RAM region must trigger unload archive rescue");
            assertTrue(LiveChunkUnloadRescuer.needsArchiveRescue(cache, 10, 2),
                    "Completely uncached sibling region must trigger unload archive rescue");

            // Flush quadrant (0, 0) to disk and verify persisted rules.
            cache.flushAllSync();
            assertFalse(LiveChunkUnloadRescuer.needsArchiveRescue(cache, 2, 2));
            assertTrue(LiveChunkUnloadRescuer.needsArchiveRescue(cache, 3, 2));
            assertTrue(LiveChunkUnloadRescuer.needsArchiveRescue(cache, 10, 2));
        }

        // Cold reopened persisted region -> skip unload capture for fast pre-baked fly-by!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            assertTrue(reopened.hasPersistedRegion(0, 0));
            assertFalse(reopened.isRegionLoadedInRam(0, 0));
            assertFalse(LiveChunkUnloadRescuer.needsArchiveRescue(reopened, 2, 2),
                    "Cold persisted pre-baked region must skip unload rescue cleanly");
        }
    }

    @Test
    void rescuerEnforcesPerFrameBudgetAndResetsOnNextFrame(@TempDir Path tempDir) {
        LiveChunkUnloadRescuer rescuer = new LiveChunkUnloadRescuer();
        rescuer.beginFrame(1L);
        assertTrue(rescuer.hasBudgetRemaining());
        rescuer.recordCaptureNanos(LiveChunkUnloadRescuer.UNLOAD_CAPTURE_BUDGET_NANOS);
        assertFalse(rescuer.hasBudgetRemaining(),
                "Exhausted 0.30 ms unload capture budget must halt further captures this frame");

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            List<Long> submitted = new ArrayList<>();
            int blocked = rescuer.rescueUnloadingChunk(
                    3, 2, -4, 8,
                    _ -> false,
                    _ -> null,
                    (k, _) -> submitted.add(k),
                    cache);
            assertEquals(0, blocked);
            assertTrue(submitted.isEmpty());

            // Next frame resets budget cleanly.
            rescuer.beginFrame(2L);
            assertTrue(rescuer.hasBudgetRemaining());
        }
    }

    @Test
    void needsArchiveRescueRequiresCanonicalLod1NotHigherLodOnly(@TempDir Path tempDir) {
        assertTrue(LiveChunkUnloadRescuer.UNLOAD_CAPTURE_BUDGET_NANOS >= 1_500_000L,
                "Unload rescue budget must provide Spectator fast-flight headroom (>= 1.5 ms/f)");
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            int[] quads = {1, 2};
            // Store ONLY a non-LOD1 (LOD 2) entry in RAM -> must NOT satisfy canonical LOD 1 rescue check!
            cache.putEntry(new VclodCodec.RegionEntry(
                    PackedNodeKey.packLod0(2, 4, 2), (byte) 2, (short) 0x7FFF, (byte) 0xF0,
                    quads, new int[]{0xFFFFFFFF}), 1_000L);
            assertFalse(cache.hasLoadedColumnLod1Data(2, 2));
            assertTrue(LiveChunkUnloadRescuer.needsArchiveRescue(cache, 2, 2),
                    "Column lacking canonical LOD 1 must still trigger unload archive rescue");

            cache.putEntry(lod1Entry(2, 4, 2), 2_000L);
            assertTrue(cache.hasLoadedColumnLod1Data(2, 2));
            assertFalse(LiveChunkUnloadRescuer.needsArchiveRescue(cache, 2, 2));
        }
    }

    @Test
    void backpressureCapPrioritizesTopSurfaceSectionsOverDeepUndergroundSections(@TempDir Path tempDir) {
        LiveChunkUnloadRescuer rescuer = new LiveChunkUnloadRescuer();
        rescuer.beginFrame(1L);
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            List<Integer> capturedYs = new ArrayList<>();
            int submitted = rescuer.rescueUnloadingChunk(
                    3, 2, -4, 16, LiveChunkUnloadRescuer.MAX_SURFACE_SECTIONS_UNDER_BACKPRESSURE,
                    _ -> false,
                    sy -> {
                        capturedYs.add(sy);
                        return null; // null snapshot doesn't increment submitted; verify top-down order via direct cap below
                    },
                    (_, _) -> {},
                    cache);
            assertEquals(0, submitted);
            // Verify top-down scan started from highest section Y = 11 down to -4.
            assertEquals(11, capturedYs.getFirst(), "Unload rescue must always scan top-down from surface first");
            assertEquals(-4, capturedYs.getLast());
            assertEquals(16, capturedYs.size());
        }
    }

    @Test
    void backpressurePrioritizesTop2SurfaceAndCamSecYPlusMinus3WithinBudget(@TempDir Path tempDir) {
        LiveChunkUnloadRescuer rescuer = new LiveChunkUnloadRescuer();
        rescuer.beginFrame(1L);
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            List<Long> submitted = new ArrayList<>();
            int submittedCount = rescuer.rescueUnloadingChunk(
                    3, 2, -4, 16, LiveChunkUnloadRescuer.MAX_SURFACE_SECTIONS_UNDER_BACKPRESSURE,
                    -2, true,
                    _ -> false,
                    (k, sy) -> {
                        submitted.add(k);
                        return true;
                    },
                    cache);
            assertEquals(6, submittedCount);
            List<Integer> rescuedYs = submitted.stream().map(PackedNodeKey::originSectionY).toList();
            assertEquals(List.of(11, 10, 9, -2, -1, -3), rescuedYs,
                    "Backpressure must rescue top-3 surface sections (11, 10, 9) AND camSecY +/- 3 before barren rock");
        }
    }

    @Test
    void exhaustedDeepBudgetStillRescuesTop3SurfaceSectionsWithoutSpillingToDeepRock(@TempDir Path tempDir) {
        LiveChunkUnloadRescuer rescuer = new LiveChunkUnloadRescuer();
        rescuer.beginFrame(1L);
        // Simulate earlier unloading chunks exhausting the 1.5 ms deep-strata budget on the same frame.
        rescuer.recordCaptureNanos(LiveChunkUnloadRescuer.UNLOAD_CAPTURE_BUDGET_NANOS + 100_000L);
        assertFalse(rescuer.hasBudgetRemaining());
        assertTrue(rescuer.hasSurfaceBudgetRemaining());
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            List<Integer> rescuedYs = new ArrayList<>();
            int submitted = rescuer.rescueUnloadingChunk(
                    5, 5, -4, 16, Integer.MAX_VALUE, 4, true,
                    _ -> false,
                    (k, sy) -> {
                        rescuedYs.add(sy);
                        return true;
                    },
                    cache);
            assertEquals(3, submitted, "Exhausted deep budget must still guarantee top-3 surface sections");
            assertEquals(List.of(11, 10, 9), rescuedYs,
                    "Must rescue strictly top-3 surface strata (11, 10, 9) and skip deep rock once deep budget is spent");

            // If top-3 surface sections are already cached, Pass 1 must NOT spill into deep underground rock.
            cache.putEntry(lod1Entry(6, 11, 5), 1_000L);
            cache.putEntry(lod1Entry(6, 10, 5), 1_000L);
            cache.putEntry(lod1Entry(6, 9, 5), 1_000L);
            List<Integer> alreadyCachedRescued = new ArrayList<>();
            int submitted2 = rescuer.rescueUnloadingChunk(
                    6, 5, -4, 16, Integer.MAX_VALUE, 4, true,
                    _ -> false,
                    (k, sy) -> {
                        alreadyCachedRescued.add(sy);
                        return true;
                    },
                    cache);
            assertEquals(0, submitted2);
            assertTrue(alreadyCachedRescued.isEmpty());
        }
    }

    @Test
    void partiallyArchivedDirtyColumnStillRescuesMissingVerticalSections(@TempDir Path tempDir) {
        LiveChunkUnloadRescuer rescuer = new LiveChunkUnloadRescuer();
        rescuer.beginFrame(1L);
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            // Fast-flight scenario: only top canopy section sy=5 was archived before Vanilla unloaded column (2, 2).
            cache.putEntry(lod1Entry(2, 5, 2), 1_000L);
            assertTrue(cache.isRegionDirty(0, 0));
            assertTrue(LiveChunkUnloadRescuer.needsSectionLevelRescue(cache, 2, 2),
                    "Dirty partially-archived column must run section-level rescue to avoid fragmented LOD 1");

            List<Integer> rescuedYs = new ArrayList<>();
            int submitted = rescuer.rescueUnloadingChunk(
                    2, 2, 2, 4, Integer.MAX_VALUE, 4, true,
                    _ -> false,
                    (k, sy) -> {
                        rescuedYs.add(sy);
                        return true;
                    },
                    cache);
            assertEquals(3, submitted, "Must rescue missing sections sy=4,3,2 while skipping already-archived sy=5");
            assertEquals(List.of(4, 3, 2), rescuedYs);

            // Once flushed to disk, persisted populated columns skip redundant capture even if a sibling edit
            // dirties the region (preventing warm fly-by write amplification), while missing columns still rescue.
            cache.flushAllSync();
            assertFalse(LiveChunkUnloadRescuer.needsSectionLevelRescue(cache, 2, 2),
                    "Clean persisted column must skip unload capture on warm fly-bys");
            cache.putEntry(lod1Entry(3, 4, 2), 2_000L);
            assertTrue(cache.isRegionDirty(0, 0));
            assertFalse(LiveChunkUnloadRescuer.needsSectionLevelRescue(cache, 2, 2),
                    "Already-persisted populated column must not re-rescue buried strata when a sibling dirties the region");
            assertTrue(LiveChunkUnloadRescuer.needsSectionLevelRescue(cache, 4, 2),
                    "Truly missing column in a persisted region must still trigger rescue");

            // Regression: a persisted region loaded in RAM whose column ONLY has dark underground sy=-4
            // (skyLight=0) must STILL trigger surface rescue for missing topNonAirSy=3/4/5!
            VclodCodec.RegionEntry darkBedrock = new VclodCodec.RegionEntry(
                    PackedNodeKey.packLod0(5, -4, 2), (byte) 1, (short) 0x7FFF, (byte) 0x00,
                    new int[]{(2 << 20) | (3 << 16) | (3 << 12) | 5, 1}, new int[]{0xFFFFFFFF});
            cache.putEntry(darkBedrock, 3_000L);
            cache.flushAllSync();
            assertTrue(LiveChunkUnloadRescuer.needsSectionLevelRescue(cache, 5, 2),
                    "Column with only skyLight=0 underground bedrock must still trigger unload surface rescue");
            assertTrue(LiveChunkUnloadRescuer.needsSectionLevelRescue(cache, 5, 2, 4, true),
                    "Column missing topNonAirSy=4 must trigger surface rescue even when sy=-4 is persisted");
            assertFalse(LiveChunkUnloadRescuer.needsSectionLevelRescue(cache, 2, 2, 5, true),
                    "Persisted column already containing topNonAirSy=5 must skip redundant rescue at O(1)");
        }
    }

    @Test
    void adaptiveCapsTightenDeepRescueWhilePreservingGuaranteedSurfaceEnvelopeAndTrackingConsumedNanos(
            @TempDir Path tempDir) {
        LiveChunkUnloadRescuer rescuer = new LiveChunkUnloadRescuer();
        rescuer.beginFrame(1L);
        assertEquals(0L, rescuer.budgetConsumedNanos());
        rescuer.configureAdaptiveCaps(250_000L, 6);
        rescuer.recordCaptureNanos(300_000L);
        assertEquals(300_000L, rescuer.budgetConsumedNanos());
        assertFalse(rescuer.hasBudgetRemaining(),
                "Adaptive 0.25 ms deep cap must halt deep rescue once consumed exceeds adaptive cap");
        assertTrue(rescuer.hasSurfaceBudgetRemaining(),
                "Surface safety budget must stay open when adaptive deep cap is exhausted");

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            List<Integer> rescuedYs = new ArrayList<>();
            int submitted = rescuer.rescueUnloadingChunk(
                    7, 7, -4, 16, 6, 4, true,
                    _ -> false,
                    (k, sy) -> {
                        rescuedYs.add(sy);
                        return true;
                    },
                    cache);
            assertEquals(LiveChunkUnloadRescuer.GUARANTEED_SURFACE_SECTIONS, submitted,
                    "Guaranteed top-3 surface strata must survive adaptive deep-budget tightening");
            assertEquals(List.of(11, 10, 9), rescuedYs);
        }

        rescuer.beginFrame(2L);
        assertEquals(0L, rescuer.budgetConsumedNanos());
        assertTrue(rescuer.hasBudgetRemaining());
    }
}
