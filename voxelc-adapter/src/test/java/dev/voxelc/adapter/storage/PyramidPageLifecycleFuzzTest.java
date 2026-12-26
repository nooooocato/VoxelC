package dev.voxelc.adapter.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.lod.AdapterHorizonArenaPort;
import dev.voxelc.adapter.lod.VclodPyramidDataSource;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.control.ColumnEmptyMaskTable;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.lod.control.NestedMonotoneResidencyController;
import dev.voxelc.lod.control.PyramidDataSource;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.ResidencyTier;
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

/**
 * Multi-threaded deterministic lifecycle fuzz &amp; invariant judge: drives concurrent {@code
 * LANE_CODEC} {@code putEntry} mutations, async flushes, disk reads, live {@code L0_LIVE}
 * arrivals/unloads, rapid flight/camera motion, and {@link NestedMonotoneResidencyController}
 * transitions over real {@link VmaRegionArena} + {@link AdapterHorizonArenaPort}, enforcing:
 *
 * <ol>
 *   <li>Zero active cross-LOD spatial overlap (Z-fighting) on EVERY frame;
 *   <li>Zero stuck rollup fences on settle;
 *   <li>Strict monotonic persistence (reopen never observes stale overwritten version).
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
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                quads,
                WHITE_PAL);
    }

    private static void assertZeroActiveCrossShift3dOverlap(VmaRegionArena arena, String context) {
        int n = arena.activePrimaryCount();
        long[] keys = arena.activePrimaryNodeKeysArray();
        Map<Long, Long> seenKeyBySection3d = new HashMap<>();
        for (int i = 0; i < n; i++) {
            long nk = keys[i];
            int slot = arena.findNodeSlot(nk);
            if (slot < 0 || arena.isSlotHidden(slot)) {
                continue;
            }
            int shift = PackedNodeKey.nodeShift(nk);
            int ox = PackedNodeKey.originSectionX(nk);
            int oy = PackedNodeKey.originSectionY(nk);
            int oz = PackedNodeKey.originSectionZ(nk);
            int span = 1 << shift;
            for (int dy = 0; dy < span; dy++) {
                for (int dz = 0; dz < span; dz++) {
                    for (int dx = 0; dx < span; dx++) {
                        long sec3d = PackedNodeKey.packLod0(ox + dx, oy + dy, oz + dz);
                        Long prevNk = seenKeyBySection3d.putIfAbsent(sec3d, nk);
                        if (prevNk != null) {
                            throw new AssertionError(
                                    context
                                            + ": active 3D cross-LOD/tier overlap at ("
                                            + (ox + dx)
                                            + ","
                                            + (oy + dy)
                                            + ","
                                            + (oz + dz)
                                            + ") "
                                            + describeKey(prevNk)
                                            + " vs "
                                            + describeKey(nk));
                        }
                    }
                }
            }
        }
    }

    private static String describeKey(long nk) {
        return "tier="
                + PackedNodeKey.residencyTier(nk)
                + ",shift="
                + PackedNodeKey.nodeShift(nk)
                + ",origin=("
                + PackedNodeKey.originSectionX(nk)
                + ","
                + PackedNodeKey.originSectionY(nk)
                + ","
                + PackedNodeKey.originSectionZ(nk)
                + ")";
    }

    @Test
    void concurrentBakeReadFlushAndNestedMonotoneFlightNeverOverlapOrDropLatestVersion(
            @TempDir Path tempDir) throws Exception {
        String scopeId = "sp_stage4_fuzz__minecraft:overworld";
        Map<Long, Integer> expectedVersionByChunk = new HashMap<>();
        try (VclodRegionDiskCache seeder =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            seeder.switchWorldScope(scopeId);
            for (int pz = -1; pz <= 1; pz++) {
                for (int px = -1; px <= 1; px++) {
                    for (int lz = 0; lz < 16; lz += 4) {
                        for (int lx = 0; lx < 16; lx += 4) {
                            int cx = (px << 4) + lx;
                            int cz = (pz << 4) + lz;
                            expectedVersionByChunk.put(
                                    VclodRegionDiskCache.packRegionKey(cx, cz), 1);
                            seeder.putEntry(taggedLod1Entry(cx, cz, 1), 1L);
                        }
                    }
                }
            }
            seeder.flushAllSync();
        }

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        byte[] quadBytes = new byte[8];
        ByteBuffer.wrap(quadBytes)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt((2 << 20) | (3 << 16) | (3 << 12))
                .putInt(1);

        Random rng = new Random(0x5EED_2026L);
        AtomicBoolean stopMutator = new AtomicBoolean(false);
        AtomicInteger mutatorVersion = new AtomicInteger(1);

        try (VclodRegionDiskCache cache =
                        new VclodRegionDiskCache(
                                tempDir, 50_000_000L, 128, 0L, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 8192);
                ExecutorService mutatorExec = Executors.newSingleThreadExecutor()) {
            cache.switchWorldScope(scopeId);
            VclodPyramidDataSource source = new VclodPyramidDataSource(cache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

            Future<Map<Long, Integer>> mutatorFuture =
                    mutatorExec.submit(() -> {
                        Random bgRng = new Random(0xBEEF_1234L);
                        Map<Long, Integer> lastWritten = new HashMap<>(expectedVersionByChunk);
                        for (int iter = 0; iter < 60 && !stopMutator.get(); iter++) {
                            int px = bgRng.nextInt(-1, 2);
                            int pz = bgRng.nextInt(-1, 2);
                            int cx = (px << 4) + bgRng.nextInt(4) * 4;
                            int cz = (pz << 4) + bgRng.nextInt(4) * 4;
                            int ver = 2 + (iter % 200);
                            cache.putEntry(
                                    taggedLod1Entry(cx, cz, ver),
                                    1_000_000_000L + iter * 10_000_000L);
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
            for (int tick = 0; tick < 80; tick++) {
                double angle = tick * 0.25;
                camX += Math.cos(angle) * 24.0;
                camZ += Math.sin(angle) * 24.0;
                camX = Math.clamp(camX, -180.0, 180.0);
                camZ = Math.clamp(camZ, -180.0, 180.0);
                int camCx = Math.floorDiv((int) Math.floor(camX), 16);
                int camCz = Math.floorDiv((int) Math.floor(camZ), 16);
                cache.updateCameraBounds(camCx, camCz, 4);
                port.updateCameraChunk(camCx, camCz);

                int lod0Cx = (rng.nextInt(-2, 4)) * 4;
                int lod0Cz = (rng.nextInt(-2, 4)) * 4;
                if (rng.nextBoolean()) {
                    arena.uploadSection(
                            SectionUploadPayload.builder(
                                            new VmaRegionArena.SectionKey(lod0Cx, 4, lod0Cz),
                                            frame,
                                            _ -> true,
                                            _ -> 0)
                                    .lodLevel(0)
                                    .residencyTier(ResidencyTier.L0_LIVE)
                                    .voxelQuads(
                                            ByteBuffer.wrap(quadBytes)
                                                    .order(ByteOrder.LITTLE_ENDIAN),
                                            1)
                                    .generalQuads(ByteBuffer.allocate(0), 0)
                                    .build());
                    l0Mask.setSectionState(lod0Cx, 4, lod0Cz, true, false);
                } else {
                    arena.evictChunkColumn(lod0Cx, lod0Cz);
                    l0Mask.removeColumn(lod0Cx, lod0Cz);
                }

                LodDesiredField.CameraFieldInput cam =
                        new LodDesiredField.CameraFieldInput(
                                camX,
                                72.0,
                                camZ,
                                Math.cos(angle),
                                0.0,
                                Math.sin(angle),
                                70.0f,
                                70.0f,
                                720,
                                2.0f,
                                4,
                                32,
                                false,
                                1.0f,
                                12.0f,
                                3,
                                4,
                                4,
                                true);
                controller.stepFrame(frame++, cam, l0Mask, source);
                assertZeroActiveCrossShift3dOverlap(arena, "Fuzz tick " + tick);
                if ((tick % 5) == 0) {
                    cache.scheduleDueFlushesAsync(1_000_000_000L + tick * 20_000_000L);
                }
            }

            stopMutator.set(true);
            Map<Long, Integer> finalVersions = mutatorFuture.get();
            cache.flushAllSync();

            assertEquals(0, cache.pendingDirtyRegionCount());
            for (int pz = -1; pz <= 1; pz++) {
                for (int px = -1; px <= 1; px++) {
                    assertFalse(
                            cache.isPageRollupPending(px, pz),
                            "Page ("
                                    + px
                                    + ","
                                    + pz
                                    + ") must not have stuck rollup pending fence");
                }
            }
            expectedVersionByChunk.clear();
            expectedVersionByChunk.putAll(finalVersions);
        }

        // Reopen cleanly from disk and verify ZERO stale overwrites across all mutated chunks!
        try (VclodRegionDiskCache reopened =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            reopened.switchWorldScope(scopeId);
            for (int pz = -1; pz <= 1; pz++) {
                for (int px = -1; px <= 1; px++) {
                    for (int qz = 0; qz < 2; qz++) {
                        for (int qx = 0; qx < 2; qx++) {
                            int rx = (px << 1) + qx;
                            int rz = (pz << 1) + qz;
                            assertTrue(
                                    reopened.pyramidStore().hasPage(1, rx, rz),
                                    "Persisted LOD 1 must be keyed per 128 m quadrant (1,"
                                            + rx
                                            + ","
                                            + rz
                                            + ")");
                            List<VclodCodec.RegionEntry> entries = reopened.loadRegion(rx, rz);
                            for (VclodCodec.RegionEntry e : entries) {
                                if ((e.lodLevel() & 0xFF) == 1) {
                                    int cx = PackedNodeKey.nx(e.sectionKey());
                                    int cz = PackedNodeKey.nz(e.sectionKey());
                                    Integer expected =
                                            expectedVersionByChunk.get(
                                                    VclodRegionDiskCache.packRegionKey(cx, cz));
                                    if (expected != null) {
                                        int actualTag = e.packedVoxelQuads()[0] & 0xFF;
                                        assertEquals(
                                                expected & 0xFF,
                                                actualTag,
                                                "Stale overwrite detected at ("
                                                        + cx
                                                        + ","
                                                        + cz
                                                        + ")");
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Deterministic reproduction of the concurrent tick-27 race: {@code SUPER(shift=3,
     * origin=(-8,0,-8))} is {@code ACTIVE} while its {@code LOD 2} page {@code (2,-1,-1)} and
     * {@code LOD 1} region {@code (-1,-1)} have not finished async loading yet, and a live {@code
     * L0_LIVE} section arrives at {@code (-4,4,-8)}. Must maintain strictly 0 active 3D cross-LOD
     * overlap on that frame AND on subsequent frames once async pages arrive or {@code L0_LIVE}
     * unloads.
     */
    @Test
    void activeSuper3NeverOverlapsArrivingL0WhenLod2PageNotYetLoaded(@TempDir Path tempDir) {
        String scopeId = "sp_tick27_repro__minecraft:overworld";
        try (VclodRegionDiskCache seeder =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            seeder.switchWorldScope(scopeId);
            for (int lz = 0; lz < 16; lz += 4) {
                for (int lx = 0; lx < 16; lx += 4) {
                    seeder.putEntry(taggedLod1Entry(-16 + lx, -16 + lz, 1), 1L);
                }
            }
            // Ensure shift=2 child (-4,4,-8) is genuinely PARTIAL (contains both L0 (-4,4,-8) and
            // non-L0 (-3,4,-8))
            // just as in real terrain or whenever LOD 1 region (-1,-1) has not finished async
            // loading yet.
            seeder.putEntry(taggedLod1Entry(-3, -8, 1), 1L);
            seeder.flushAllSync();
        }

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        byte[] quadBytes = new byte[8];
        ByteBuffer.wrap(quadBytes)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt((2 << 20) | (3 << 16) | (3 << 12))
                .putInt(1);

        try (VclodRegionDiskCache cache =
                        new VclodRegionDiskCache(
                                tempDir, 50_000_000L, 128, 0L, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 8192)) {
            cache.switchWorldScope(scopeId);
            // Preload ONLY LOD 3 page (-1,-1) so SUPER(shift=3, origin=(-8,0,-8)) admits ACTIVE
            // while LOD 2 page (2,-1,-1) and LOD 1 region (-1,-1) are still unloaded on disk!
            assertFalse(cache.loadSuperNodePageSync(3, -1, -1).isEmpty());
            assertFalse(cache.isSuperNodePageLoaded(2, -1, -1));

            VclodPyramidDataSource source = new VclodPyramidDataSource(cache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

            // Frame 1: Far enough that SUPER(shift=3, origin=(-8,0,-8)) admits ACTIVE without
            // requesting LOD 2.
            LodDesiredField.CameraFieldInput farCam =
                    new LodDesiredField.CameraFieldInput(
                            240.0, 72.0, 240.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 2.0f, 4, 32,
                            false, 1.0f, 12.0f, 3, 4, 4, true);
            controller.stepFrame(1L, farCam, l0Mask, source);
            long super3Key =
                    PackedNodeKey.withTier(
                            PackedNodeKey.fromSection(3, -8, 0, -8), ResidencyTier.SUPER);
            int super3Slot = arena.findNodeSlot(super3Key);
            assertTrue(
                    super3Slot >= 0 && !arena.isSlotHidden(super3Slot),
                    "Precondition: SUPER(shift=3, origin=(-8,0,-8)) must be ACTIVE before L0 arrival");
            assertFalse(
                    cache.isSuperNodePageLoaded(2, -1, -1),
                    "Precondition: LOD 2 page (-1,-1) must still be unloaded before L0 arrival");

            // Frame 2 (exact tick-27 state): L0_LIVE arrives at (-4,4,-8) while LOD 2 page (-1,-1)
            // is unloaded!
            arena.uploadSection(
                    SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(-4, 4, -8), 2L, _ -> true, _ -> 0)
                            .lodLevel(0)
                            .residencyTier(ResidencyTier.L0_LIVE)
                            .voxelQuads(
                                    ByteBuffer.wrap(quadBytes).order(ByteOrder.LITTLE_ENDIAN), 1)
                            .generalQuads(ByteBuffer.allocate(0), 0)
                            .build());
            l0Mask.setSectionState(-4, 4, -8, true, false);

            LodDesiredField.CameraFieldInput tick27Cam =
                    new LodDesiredField.CameraFieldInput(
                            73.7, 72.0, 3.9, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 2.0f, 4, 32, false,
                            1.0f, 12.0f, 3, 4, 4, true);
            // Deterministically simulate ioWorker still busy flushing/decoding so LOD 2 page
            // (2,-1,-1)
            // has not landed in RAM yet when Frame 2 steps (the exact tick-27 concurrent race
            // condition).
            controller.stepFrame(2L, tick27Cam, l0Mask, withDelayedLod2(source, true));
            assertZeroActiveCrossShift3dOverlap(arena, "Deterministic tick-27 L0 arrival");

            // Frame 3..10: Once LOD 2 & LOD 1 pages load into RAM and settle, still 0 overlap AND 0
            // cache holes!
            // Note: loadRegion() is a read-only direct disk decode into a temp buffer and does NOT
            // populate cache RAM;
            // collectColumnBestLodEntries() synchronously loads page (-1,-1) into RAM (serialized
            // on page.ioMonitor).
            cache.loadSuperNodePageSync(2, -1, -1);
            cache.collectColumnBestLodEntries(-4, -8, (byte) 1, new java.util.ArrayList<>());
            long asyncDeadlineNs =
                    System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (cache.hasPendingAsyncLoads() && System.nanoTime() < asyncDeadlineNs) {
                Thread.onSpinWait();
            }
            assertTrue(
                    cache.isSuperNodePageLoaded(2, -1, -1),
                    "LOD 2 page (-1,-1) must be loaded in RAM");
            assertTrue(
                    cache.isRegionLoadedInRam(-1, -1),
                    "LOD 1 region (-1,-1) must be loaded in RAM");
            for (long f = 3L; f <= 8L; f++) {
                controller.stepFrame(f, tick27Cam, l0Mask, source);
                assertZeroActiveCrossShift3dOverlap(arena, "Post-load settle frame " + f);
            }
            var audit = controller.cache().auditInvariants(l0Mask, source);
            assertEquals(0, audit.overlapCount(), "Settled cache must have 0 overlaps");
            assertEquals(0, audit.holeCount(), "Settled cache must have 0 holes");

            // Frame 9: Evict L0_LIVE -> horizon recovers cleanly with 0 overlaps & 0 holes!
            arena.evictChunkColumn(-4, -8);
            l0Mask.removeColumn(-4, -8);
            for (long f = 9L; f <= 12L; f++) {
                controller.stepFrame(f, tick27Cam, l0Mask, source);
                assertZeroActiveCrossShift3dOverlap(arena, "Post-L0-evict frame " + f);
            }
            var postEvictAudit = controller.cache().auditInvariants(l0Mask, source);
            assertEquals(0, postEvictAudit.overlapCount());
            assertEquals(0, postEvictAudit.holeCount());

            // Also verify Layer 2 (cachedParentEntry == null while LOD 2 is unloaded): still 0
            // active 3D overlap!
            controller.resetForEpoch(1L);
            arena.reset();
            l0Mask.clear();
            controller.stepFrame(20L, farCam, l0Mask, source);
            assertTrue(arena.findNodeSlot(super3Key) >= 0 && !arena.isNodeHidden(super3Key));
            arena.uploadSection(
                    SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(-4, 4, -8),
                                    21L,
                                    _ -> true,
                                    _ -> 0)
                            .lodLevel(0)
                            .residencyTier(ResidencyTier.L0_LIVE)
                            .voxelQuads(
                                    ByteBuffer.wrap(quadBytes).order(ByteOrder.LITTLE_ENDIAN), 1)
                            .generalQuads(ByteBuffer.allocate(0), 0)
                            .build());
            l0Mask.setSectionState(-4, 4, -8, true, false);
            controller.stepFrame(21L, tick27Cam, l0Mask, withDelayedLod2(source, false));
            assertZeroActiveCrossShift3dOverlap(
                    arena, "Deterministic tick-27 L0 arrival (null cachedParentEntry)");
        }
    }

    private static PyramidDataSource withDelayedLod2(
            VclodPyramidDataSource source, boolean allowCachedParent) {
        return new PyramidDataSource() {
            @Override
            public boolean hasNodeData(long k, ResidencyTier t) {
                return !(PackedNodeKey.nodeShift(k) == 2 && t == ResidencyTier.SUPER)
                        && source.hasNodeData(k, t);
            }

            @Override
            public boolean isDataLoadPending(long k, ResidencyTier t) {
                return (PackedNodeKey.nodeShift(k) == 2 && t == ResidencyTier.SUPER)
                        || source.isDataLoadPending(k, t);
            }

            @Override
            public int deltaXzU8(long k) {
                return source.deltaXzU8(k);
            }

            @Override
            public int deltaYU8(long k) {
                return source.deltaYU8(k);
            }

            @Override
            public int estimatedVoxelQuads(long k, ResidencyTier t) {
                return source.estimatedVoxelQuads(k, t);
            }

            @Override
            public int estimatedGeneralQuads(long k, ResidencyTier t) {
                return source.estimatedGeneralQuads(k, t);
            }

            @Override
            public VclodV5Codec.PageNodeEntry cachedParentEntry(long k) {
                return allowCachedParent ? source.cachedParentEntry(k) : null;
            }

            @Override
            public boolean hasNonEmptyTerrainInBounds(long k) {
                return source.hasNonEmptyTerrainInBounds(k);
            }

            @Override
            public long dataRevision() {
                return source.dataRevision();
            }

            @Override
            public boolean hasAnyLod1InColumn(int sx, int sz) {
                return source.hasAnyLod1InColumn(sx, sz);
            }

            @Override
            public boolean hasAnyDataInPage(int px, int pz) {
                return source.hasAnyDataInPage(px, pz);
            }

            @Override
            public boolean hasAnyLod1InRegion(int rx, int rz) {
                return source.hasAnyLod1InRegion(rx, rz);
            }

            @Override
            public long[] knownDataPageCoordsSnapshot() {
                return source.knownDataPageCoordsSnapshot();
            }
        };
    }
}
