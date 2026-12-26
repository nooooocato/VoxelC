package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies exact brute-force parity and O(1) scale latency of {@link FallbackL1RootSpatialIndex}
 * and {@link PyramidResidencyCache#hasAnyResidentInBounds} under 25,000+ resident roots.
 */
final class FallbackL1RootSpatialIndexTest {

    @Test
    void spatialIndexMatchesBruteForceAcrossAllShiftsReparentRetireAndReset() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        Random rng = new Random(0x5EED_F1L);

        // Register 200 fallback L1_2M roots (some with L1_1M children) + 20 SUPER L4 roots.
        long[] fallbackKeys = new long[200];
        for (int i = 0; i < fallbackKeys.length; i++) {
            int sx = rng.nextInt(48) - 16;
            int sy = rng.nextInt(16) - 4;
            int sz = rng.nextInt(48) - 16;
            long canonical = PackedNodeKey.packLod0(sx, sy, sz);
            long tiered = PackedNodeKey.withTier(canonical, ResidencyTier.L1_2M);
            fallbackKeys[i] = tiered;
            if (!cache.isResident(tiered)) {
                cache.registerResident(
                        new UploadTicket(tiered, 1, 0, false, false, false, 8, 0, 1L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
                if ((i & 3) == 0) {
                    long fine1m = PackedNodeKey.withTier(canonical, ResidencyTier.L1_1M);
                    cache.markHidden(tiered, false);
                    cache.registerResident(
                            new UploadTicket(fine1m, 1, 0, true, false, false, 12, 0, 1L),
                            tiered,
                            PyramidResidencyCache.NodeResidencyState.ACTIVE,
                            false,
                            false);
                }
            }
        }

        // Register a few L4 super roots and reparent some fallback roots under them, then retire
        // others.
        long l4AdoptKey =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(4, 0, 0, 0), ResidencyTier.SUPER);
        cache.registerResident(
                new UploadTicket(l4AdoptKey, 4, 4, false, false, false, 16, 0, 2L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        for (int i = 0; i < 20; i++) {
            long fk = fallbackKeys[i];
            if (cache.isResident(fk)) {
                cache.reparentNode(fk, l4AdoptKey);
            }
        }
        // Promote a few back to root to verify both reparent directions.
        for (int i = 0; i < 6; i++) {
            long fk = fallbackKeys[i];
            if (cache.isResident(fk)) {
                cache.reparentNode(fk, PyramidResidencyCache.NO_PARENT);
            }
        }
        // Retire a few roots completely.
        for (int i = 20; i < 35; i++) {
            long fk = fallbackKeys[i];
            if (cache.isResident(fk)) {
                PyramidResidencyCache.NodeEntry e = cache.entry(fk);
                if (e != null && e.childCount == 0) {
                    cache.retireNode(fk, 10L);
                }
            }
        }

        // Build a non-empty retireSet covering ~25% of fallback keys.
        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(64);
        for (int i = 40; i < 90; i++) {
            retireSet.add(fallbackKeys[i]);
        }

        int[] shifts = {0, 1, 2, 3, 4};
        for (int shift : shifts) {
            for (int q = 0; q < 150; q++) {
                int sx = rng.nextInt(64) - 24;
                int sy = rng.nextInt(20) - 6;
                int sz = rng.nextInt(64) - 24;
                long bounds = PackedNodeKey.fromSection(shift, sx, sy, sz);

                assertParityForBounds(bounds, cache, new PrimitiveLongHashSet(4));
                assertParityForBounds(bounds, cache, retireSet);
            }
        }

        // Reset must completely clear the spatial index.
        cache.resetForEpoch(2L);
        assertFalse(cache.hasFallbackL1Roots());
        assertFalse(
                CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(
                        PackedNodeKey.fromSection(4, 0, 0, 0), cache, new PrimitiveLongHashSet(4)));
        assertFalse(
                cache.hasAnyResidentInBounds(
                        PackedNodeKey.fromSection(4, 0, 0, 0), new PrimitiveLongHashSet(4)));
    }

    @Test
    void tenThousandQueriesOverTwentyFiveThousandRootsCompleteInMilliseconds() {
        PyramidResidencyCache cache = new PyramidResidencyCache();

        // 20,000 SUPER L4 roots + 5,000 fallback L1_2M roots (mirrors amplified 50k-section
        // flight).
        int superCount = 0;
        for (int nx = -50; nx < 50 && superCount < 20_000; nx++) {
            for (int nz = -100; nz < 100 && superCount < 20_000; nz++) {
                long canonical = PackedNodeKey.pack(4, nx, nz, 0);
                long tiered = PackedNodeKey.withTier(canonical, ResidencyTier.SUPER);
                cache.registerResident(
                        new UploadTicket(tiered, 4, 4, false, false, false, 16, 0, 1L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
                superCount++;
            }
        }
        int fbCount = 0;
        for (int sx = 0; sx < 100 && fbCount < 5_000; sx++) {
            for (int sz = 0; sz < 50 && fbCount < 5_000; sz++) {
                long canonical = PackedNodeKey.packLod0(sx, 4, sz);
                long tiered = PackedNodeKey.withTier(canonical, ResidencyTier.L1_2M);
                cache.registerResident(
                        new UploadTicket(tiered, 1, 0, false, false, false, 8, 0, 1L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
                fbCount++;
            }
        }
        assertEquals(25_000, cache.rootCount());

        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(64);
        retireSet.add(
                PackedNodeKey.withTier(PackedNodeKey.packLod0(10, 4, 10), ResidencyTier.L1_2M));

        long[] queries = new long[10_000];
        for (int i = 0; i < queries.length; i++) {
            int shift =
                    switch (i % 4) {
                        case 0 -> 0;
                        case 1 -> 2;
                        case 2 -> 3;
                        default -> 4;
                    };
            queries[i] =
                    PackedNodeKey.fromSection(shift, (i * 7) % 160 - 20, 4, (i * 13) % 120 - 20);
        }

        // Warm JIT lightly, then time 10,000 queries.
        int warmHits = 0;
        for (int i = 0; i < 500; i++) {
            if (CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(queries[i], cache, retireSet)) {
                warmHits++;
            }
        }
        long startNs = System.nanoTime();
        int hits = 0;
        for (long q : queries) {
            if (CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(q, cache, retireSet)) {
                hits++;
            }
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        assertTrue(warmHits > 0 && hits > 0, "Scale benchmark must hit real fallback L1 roots");
        assertTrue(
                elapsedMs < 150L,
                "10,000 fallback-root bounds queries over 25,000 roots must be O(1) (<150ms), took "
                        + elapsedMs
                        + "ms");
    }

    private static void assertParityForBounds(
            long boundsCanonical, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet) {
        boolean expectedHas = bruteForceHasFallbackRootInBounds(boundsCanonical, cache, retireSet);
        boolean actualHas =
                CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(
                        boundsCanonical, cache, retireSet);
        assertEquals(
                expectedHas,
                actualHas,
                "hasNonRetiredFallbackRootInBounds mismatch for " + boundsCanonical);

        PrimitiveLongList expectedCollect = new PrimitiveLongList();
        bruteForceCollectFallbackRootsInBounds(boundsCanonical, cache, retireSet, expectedCollect);
        PrimitiveLongList actualCollect = new PrimitiveLongList();
        CutSetTreeQueries.collectNonRetiredFallbackRootsInBounds(
                boundsCanonical, cache, retireSet, actualCollect);
        assertEquals(
                toSet(expectedCollect),
                toSet(actualCollect),
                "collectNonRetiredFallbackRootsInBounds set mismatch for " + boundsCanonical);
        assertEquals(
                expectedCollect.size(),
                actualCollect.size(),
                "collectNonRetiredFallbackRootsInBounds count mismatch (duplicates?) for "
                        + boundsCanonical);

        boolean expectedAny = bruteForceHasAnyResidentInBounds(boundsCanonical, cache, retireSet);
        boolean actualAny = cache.hasAnyResidentInBounds(boundsCanonical, retireSet);
        assertEquals(
                expectedAny, actualAny, "hasAnyResidentInBounds mismatch for " + boundsCanonical);
    }

    private static Set<Long> toSet(PrimitiveLongList list) {
        Set<Long> s = new HashSet<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            s.add(list.get(i));
        }
        return s;
    }

    private static boolean bruteForceHasFallbackRootInBounds(
            long boundsCanonical, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet) {
        int x0 = PackedNodeKey.originSectionX(boundsCanonical);
        int y0 = PackedNodeKey.originSectionY(boundsCanonical);
        int z0 = PackedNodeKey.originSectionZ(boundsCanonical);
        int ext = PackedNodeKey.extentSections(boundsCanonical);
        for (int i = 0, n = cache.rootCount(); i < n; i++) {
            long rk = cache.rootAt(i);
            if (!retireSet.isEmpty() && retireSet.contains(rk)) {
                continue;
            }
            PyramidResidencyCache.NodeEntry e = cache.entry(rk);
            if (e == null || e.nodeShift != 0 || e.tier != ResidencyTier.L1_2M) {
                continue;
            }
            int rx = PackedNodeKey.originSectionX(e.canonicalKey);
            int ry = PackedNodeKey.originSectionY(e.canonicalKey);
            int rz = PackedNodeKey.originSectionZ(e.canonicalKey);
            if (rx >= x0
                    && rx < x0 + ext
                    && ry >= y0
                    && ry < y0 + ext
                    && rz >= z0
                    && rz < z0 + ext) {
                return true;
            }
        }
        return false;
    }

    private static void bruteForceCollectFallbackRootsInBounds(
            long boundsCanonical,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongList out) {
        int x0 = PackedNodeKey.originSectionX(boundsCanonical);
        int y0 = PackedNodeKey.originSectionY(boundsCanonical);
        int z0 = PackedNodeKey.originSectionZ(boundsCanonical);
        int ext = PackedNodeKey.extentSections(boundsCanonical);
        for (int i = 0, n = cache.rootCount(); i < n; i++) {
            long rk = cache.rootAt(i);
            if (!retireSet.isEmpty() && retireSet.contains(rk)) {
                continue;
            }
            PyramidResidencyCache.NodeEntry e = cache.entry(rk);
            if (e == null || e.nodeShift != 0 || e.tier != ResidencyTier.L1_2M) {
                continue;
            }
            int rx = PackedNodeKey.originSectionX(e.canonicalKey);
            int ry = PackedNodeKey.originSectionY(e.canonicalKey);
            int rz = PackedNodeKey.originSectionZ(e.canonicalKey);
            if (rx >= x0
                    && rx < x0 + ext
                    && ry >= y0
                    && ry < y0 + ext
                    && rz >= z0
                    && rz < z0 + ext) {
                CutSetTreeQueries.collectNonRetiredDescendants(rk, cache, retireSet, out);
                out.add(rk);
            }
        }
    }

    private static boolean bruteForceHasAnyResidentInBounds(
            long boundsCanonical, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet) {
        int x0 = PackedNodeKey.originSectionX(boundsCanonical);
        int y0 = PackedNodeKey.originSectionY(boundsCanonical);
        int z0 = PackedNodeKey.originSectionZ(boundsCanonical);
        int ext = PackedNodeKey.extentSections(boundsCanonical);
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (!retireSet.isEmpty() && retireSet.contains(e.tieredKey)) {
                continue;
            }
            int ex0 = PackedNodeKey.originSectionX(e.canonicalKey);
            int ey0 = PackedNodeKey.originSectionY(e.canonicalKey);
            int ez0 = PackedNodeKey.originSectionZ(e.canonicalKey);
            int eExt = PackedNodeKey.extentSections(e.canonicalKey);
            if (ex0 < x0 + ext
                    && ex0 + eExt > x0
                    && ey0 < y0 + ext
                    && ey0 + eExt > y0
                    && ez0 < z0 + ext
                    && ez0 + eExt > z0) {
                return true;
            }
        }
        return false;
    }
}
