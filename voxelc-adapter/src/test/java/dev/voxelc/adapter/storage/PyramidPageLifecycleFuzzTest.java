package dev.voxelc.adapter.storage;

import dev.voxelc.lod.storage.VclodRegionDiskCache;

import dev.voxelc.adapter.lod.RadialHorizonQuadtreeStreamer;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Multi-threaded deterministic lifecycle fuzz &amp; invariant judge for Stage 4:
 * drives concurrent {@code LANE_CODEC} {@code putEntry} mutations, async flushes, disk reads,
 * live {@code LOD 0} arrivals/unloads, rapid flight/camera motion, and {@link RadialHorizonQuadtreeStreamer}
 * transitions across 240 steps, enforcing:
 * <ol>
 *   <li>Zero cross-LOD spatial overlap (Z-fighting) on EVERY frame;</li>
 *   <li>Zero stuck rollup fences or permanent holes on settle;</li>
 *   <li>Strict monotonic persistence (reopen never observes stale overwritten version).</li>
 * </ol>
 */
final class PyramidPageLifecycleFuzzTest {

    private static final int[] WHITE_PAL = {0xFFFFFFFF};

    private static VclodCodec.RegionEntry taggedLod1Entry(int cx, int cz, int versionTag) {
        int[] quads = {
                (2 << 20) | (3 << 16) | (3 << 12) | (versionTag & 0xFF),
                1 | (3 << QuadData.POROSITY_AO2_SHIFT)
        };
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(cx, 4, cz),
                (byte) 1, SectionVisibilityBuilder.ALL_VISIBLE, (byte) 0xF0, quads, WHITE_PAL);
    }

    private static void assertZeroCrossShiftXzOverlap(VmaRegionArena arena, String context) {
        int n = arena.activePrimaryCount();
        long[] keys = arena.activePrimaryNodeKeysArray();
        Map<Long, Integer> seenShiftByChunk = new HashMap<>();
        for (int i = 0; i < n; i++) {
            long nk = keys[i];
            int shift = PackedNodeKey.nodeShift(nk);
            int ox = PackedNodeKey.originSectionX(nk);
            int oz = PackedNodeKey.originSectionZ(nk);
            int span = 1 << shift;
            for (int dz = 0; dz < span; dz++) {
                for (int dx = 0; dx < span; dx++) {
                    long col = VclodRegionDiskCache.packRegionKey(ox + dx, oz + dz);
                    Integer prev = seenShiftByChunk.putIfAbsent(col, shift);
                    if (prev != null && prev != shift) {
                        throw new AssertionError(context + ": cross-LOD overlap at ("
                                + (ox + dx) + "," + (oz + dz) + ") shifts " + prev + " vs " + shift);
                    }
                }
            }
        }
    }

    @Test
    void concurrentBakeReadFlushAndQuadtreeFlightNeverOverlapOrDropLatestVersion(@TempDir Path tempDir)
            throws Exception {
        String scopeId = "sp_stage4_fuzz__minecraft:overworld";
        // Seed initial 3x3 world (-1..1, -1..1) with step-4 grid cells tagged version=1.
        Map<Long, Integer> expectedVersionByChunk = new HashMap<>();
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            seeder.switchWorldScope(scopeId);
            for (int pz = -1; pz <= 1; pz++) {
                for (int px = -1; px <= 1; px++) {
                    for (int lz = 0; lz < 16; lz += 4) {
                        for (int lx = 0; lx < 16; lx += 4) {
                            int cx = (px << 4) + lx;
                            int cz = (pz << 4) + lz;
                            expectedVersionByChunk.put(VclodRegionDiskCache.packRegionKey(cx, cz), 1);
                            seeder.putEntry(taggedLod1Entry(cx, cz, 1), 1L);
                        }
                    }
                }
            }
            seeder.flushAllSync();
        }

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        byte[] quadBytes = new byte[8];
        ByteBuffer.wrap(quadBytes).order(ByteOrder.LITTLE_ENDIAN)
                .putInt((2 << 20) | (3 << 16) | (3 << 12)).putInt(1);

        Random rng = new Random(0x5EED_2026L);
        AtomicBoolean stopMutator = new AtomicBoolean(false);
        AtomicInteger mutatorVersion = new AtomicInteger(1);

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir, 50_000_000L, 128, 0L);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 8192);
             ExecutorService mutatorExec = Executors.newSingleThreadExecutor()) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 128.0f, 256.0f, 384.0f, 1024.0f};
            Map<Long, Boolean> liveChunks = new HashMap<>();

            // Background writer randomly updates tagged chunks while main loop pumps & triggers async flushes.
            Future<Map<Long, Integer>> mutatorFuture = mutatorExec.submit(() -> {
                Random bgRng = new Random(0xBEEF_1234L);
                Map<Long, Integer> lastWritten = new HashMap<>(expectedVersionByChunk);
                for (int iter = 0; iter < 60 && !stopMutator.get(); iter++) {
                    int px = bgRng.nextInt(-1, 2);
                    int pz = bgRng.nextInt(-1, 2);
                    int cx = (px << 4) + bgRng.nextInt(4) * 4;
                    int cz = (pz << 4) + bgRng.nextInt(4) * 4;
                    int ver = 2 + (iter % 200);
                    cache.putEntry(taggedLod1Entry(cx, cz, ver), 1_000_000_000L + iter * 10_000_000L);
                    lastWritten.put(VclodRegionDiskCache.packRegionKey(cx, cz), ver);
                    mutatorVersion.set(ver);
                    if ((iter & 7) == 0) {
                        Thread.sleep(2L);
                    }
                }
                return lastWritten;
            });

            double camX = 8.0;
            double camZ = 8.0;
            long frame = 1L;
            for (int tick = 0; tick < 120; tick++) {
                // Simulate rapid wandering + abrupt turns + live LOD 0 churn.
                double angle = tick * 0.25;
                camX += Math.cos(angle) * 24.0;
                camZ += Math.sin(angle) * 24.0;
                camX = Math.clamp(camX, -180.0, 180.0);
                camZ = Math.clamp(camZ, -180.0, 180.0);
                int camCx = Math.floorDiv((int) Math.floor(camX), 16);
                int camCz = Math.floorDiv((int) Math.floor(camZ), 16);
                cache.updateCameraBounds(camCx, camCz, 4);

                // Toggle a live LOD 0 chunk on grid alignment periodically.
                int lod0Cx = (rng.nextInt(-2, 4)) * 4;
                int lod0Cz = (rng.nextInt(-2, 4)) * 4;
                long lod0Col = VclodRegionDiskCache.packRegionKey(lod0Cx, lod0Cz);
                if (rng.nextBoolean()) {
                    liveChunks.put(lod0Col, true);
                    arena.uploadSection(SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(lod0Cx, 4, lod0Cz), frame, _ -> true, _ -> 0)
                            .lodLevel(0)
                            .voxelQuads(ByteBuffer.wrap(quadBytes).order(ByteOrder.LITTLE_ENDIAN), 1)
                            .generalQuads(ByteBuffer.allocate(0), 0)
                            .build());
                } else if (Boolean.TRUE.equals(liveChunks.remove(lod0Col))) {
                    streamer.onLiveChunkUnloaded(lod0Cx, lod0Cz);
                }

                RadialHorizonQuadtreeStreamer.LiveChunkLoadedPredicate fuzzLivePred =
                        (cx, cz) -> Boolean.TRUE.equals(liveChunks.get(VclodRegionDiskCache.packRegionKey(cx, cz)));
                streamer.pump(arena, cache, radii, fuzzLivePred,
                        camX, camZ, 4, 64, 4, frame++, 12, 4L * 1024L * 1024L, null,
                        Math.cos(angle), Math.sin(angle), 96.0, 24);
                // If Urgent LOD 0 Overlap queued an async sibling decode (keeping parent LOD 4 alive until
                // children warm per zero-blank-hole invariant), finish the async decode and pump once more.
                for (int settleTry = 0; settleTry < 4 && cache.hasPendingAsyncLoads(); settleTry++) {
                    long asyncDl = System.nanoTime() + 1_000_000_000L;
                    while (cache.hasPendingAsyncLoads() && System.nanoTime() < asyncDl) {
                        Thread.onSpinWait();
                    }
                    streamer.pump(arena, cache, radii, fuzzLivePred,
                            camX, camZ, 4, 64, 4, frame++, 12, 4L * 1024L * 1024L, null,
                            Math.cos(angle), Math.sin(angle), 96.0, 24);
                }

                assertZeroCrossShiftXzOverlap(arena, "Fuzz tick " + tick);
                if ((tick % 5) == 0) {
                    cache.scheduleDueFlushesAsync(1_000_000_000L + tick * 20_000_000L);
                }
            }

            stopMutator.set(true);
            Map<Long, Integer> finalVersions = mutatorFuture.get();
            cache.flushAllSync();

            // Settle quadtree back at origin with no live chunks and verify 0 stuck fences & exact 1x coverage!
            liveChunks.clear();
            for (int pz = -1; pz <= 1; pz++) {
                for (int px = -1; px <= 1; px++) {
                    for (int lz = 0; lz < 16; lz += 4) {
                        for (int lx = 0; lx < 16; lx += 4) {
                            streamer.onLiveChunkUnloaded((px << 4) + lx, (pz << 4) + lz);
                        }
                    }
                }
            }
            for (int step = 0; step < 80; step++) {
                int swaps = streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 0, 64, 4, frame++, 16, 4L * 1024L * 1024L);
                long dl = System.nanoTime() + 2_000_000_000L;
                while ((cache.hasPendingAsyncLoads() || hasAnyRollupPending(cache)) && System.nanoTime() < dl) {
                    Thread.onSpinWait();
                }
                assertZeroCrossShiftXzOverlap(arena, "Settle step " + step);
                if (swaps == 0 && !cache.hasPendingAsyncLoads() && !hasAnyRollupPending(cache) && step > 10) {
                    break;
                }
            }

            // Every cell across the 3x3 pages MUST be covered exactly once with 0 holes & 0 stuck fences!
            assertEquals(0, cache.pendingDirtyRegionCount());
            for (int pz = -1; pz <= 1; pz++) {
                for (int px = -1; px <= 1; px++) {
                    assertFalse(cache.isPageRollupPending(px, pz),
                            "Page (" + px + "," + pz + ") must not have stuck rollup pending fence");
                }
            }
            // Verify every chunk slot is covered by either shift 0..4 cleanly.
            Map<Long, Integer> cov = new HashMap<>();
            int activeN = arena.activePrimaryCount();
            long[] activeKeys = arena.activePrimaryNodeKeysArray();
            for (int i = 0; i < activeN; i++) {
                long nk = activeKeys[i];
                int span = 1 << PackedNodeKey.nodeShift(nk);
                int ox = PackedNodeKey.originSectionX(nk);
                int oz = PackedNodeKey.originSectionZ(nk);
                for (int dz = 0; dz < span; dz++) {
                    for (int dx = 0; dx < span; dx++) {
                        int cx = ox + dx;
                        int cz = oz + dz;
                        if (cx >= -16 && cx <= 31 && cz >= -16 && cz <= 31 && (cx & 3) == 0 && (cz & 3) == 0) {
                            cov.merge(VclodRegionDiskCache.packRegionKey(cx, cz), 1, Integer::sum);
                        }
                    }
                }
            }
            assertEquals(9 * 16, cov.size(), "Settled 3x3 world must have 0 empty holes");
            for (Integer count : cov.values()) {
                assertEquals(1, count, "Every settled cell must have exact single coverage");
            }
            expectedVersionByChunk.clear();
            expectedVersionByChunk.putAll(finalVersions);
        }

        // Reopen cleanly from disk and verify ZERO stale overwrites across all mutated chunks!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            reopened.switchWorldScope(scopeId);
            for (int pz = -1; pz <= 1; pz++) {
                for (int px = -1; px <= 1; px++) {
                    for (int qz = 0; qz < 2; qz++) {
                        for (int qx = 0; qx < 2; qx++) {
                            int rx = (px << 1) + qx;
                            int rz = (pz << 1) + qz;
                            assertTrue(reopened.pyramidStore().hasPage(1, rx, rz),
                                    "Persisted LOD 1 must be keyed per 128 m quadrant (1," + rx + "," + rz + ")");
                            List<VclodCodec.RegionEntry> entries = reopened.loadRegion(rx, rz);
                            for (VclodCodec.RegionEntry e : entries) {
                                if ((e.lodLevel() & 0xFF) == 1) {
                                    int cx = PackedNodeKey.nx(e.sectionKey());
                                    int cz = PackedNodeKey.nz(e.sectionKey());
                                    Integer expected = expectedVersionByChunk.get(
                                            VclodRegionDiskCache.packRegionKey(cx, cz));
                                    if (expected != null) {
                                        int actualTag = e.packedVoxelQuads()[0] & 0xFF;
                                        assertEquals(expected & 0xFF, actualTag,
                                                "Stale overwrite detected at (" + cx + "," + cz + ")");
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private static boolean hasAnyRollupPending(VclodRegionDiskCache cache) {
        for (int pz = -1; pz <= 1; pz++) {
            for (int px = -1; px <= 1; px++) {
                if (cache.isPageRollupPending(px, pz)) {
                    return true;
                }
            }
        }
        return false;
    }
}
