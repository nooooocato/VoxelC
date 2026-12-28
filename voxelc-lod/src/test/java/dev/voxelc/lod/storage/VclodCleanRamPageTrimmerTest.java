package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.VclodCodec;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Concurrency regression test ensuring {@link VclodCleanRamPageTrimmer#trimIfNeeded} snapshots
 * {@code lastAccessSeq} before sorting so concurrent Render-Thread {@code touchAccess} mutations
 * can never trigger {@link IllegalArgumentException} ("Comparison method violates its general
 * contract").
 */
final class VclodCleanRamPageTrimmerTest {

    @Test
    void trimIfNeededNeverThrowsTimSortViolationUnderConcurrentTouchAccess(@TempDir Path tempDir)
            throws Exception {
        VclodRegionScopeState scope =
                new VclodRegionScopeState(
                        "rf3_concurrent_trim",
                        tempDir,
                        1_024L * 1_024L,
                        VclodCodec.IDENTITY_KEY_LOOKUP,
                        VclodCodec.IDENTITY_ID_RESOLVER);
        try {
            PyramidPageRecord[] pages = new PyramidPageRecord[64];
            for (int i = 0; i < pages.length; i++) {
                // Place all pages in far band (> 4 pages) so TimSort orders strictly by accessSeq.
                int px = 10 + (i % 8);
                int pz = 10 + (i / 8);
                PyramidPageRecord p = scope.getOrCreatePage(px, pz);
                p.ramQuadrantMask = 0xF;
                p.touchAccess(i + 1L);
                pages[i] = p;
            }
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong seq = new AtomicLong(1000L);
            Thread mutator =
                    new Thread(
                            () -> {
                                int idx = 0;
                                while (running.get()) {
                                    pages[idx & 63].touchAccess(seq.incrementAndGet());
                                    idx += 7;
                                }
                            },
                            "rf3-touch-mutator");
            mutator.setDaemon(true);
            mutator.start();
            try {
                int totalEvicted = 0;
                for (int iter = 0; iter < 500; iter++) {
                    for (PyramidPageRecord p : pages) {
                        p.ramQuadrantMask = 0xF;
                    }
                    int evicted =
                            assertDoesNotThrow(
                                    () ->
                                            VclodCleanRamPageTrimmer.trimIfNeeded(
                                                    scope, pages[0], 128, 0, 0),
                                    "trimIfNeeded must snapshot volatile accessSeq before sorting");
                    totalEvicted += evicted;
                }
                assertTrue(totalEvicted > 0);
            } finally {
                running.set(false);
                mutator.join(2000L);
            }
        } finally {
            if (scope.pyramidStore != null) {
                scope.pyramidStore.close();
            }
        }
    }
}
