package dev.voxelc.adapter.storage;

import dev.voxelc.adapter.lod.AdapterHorizonArenaPort;
import dev.voxelc.adapter.lod.VclodPyramidDataSource;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.control.ColumnEmptyMaskTable;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.lod.control.NestedMonotoneResidencyController;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Multi-threaded deterministic lifecycle fuzz &amp; invariant judge:
 * drives concurrent {@code LANE_CODEC} {@code putEntry} mutations, async flushes, disk reads,
 * live {@code L0_LIVE} arrivals/unloads, rapid flight/camera motion, and
 * {@link NestedMonotoneResidencyController} transitions over real {@link VmaRegionArena} +
 * {@link AdapterHorizonArenaPort}, enforcing:
 * <ol>
 *   <li>Zero active cross-LOD spatial overlap (Z-fighting) on EVERY frame;</li>
 *   <li>Zero stuck rollup fences on settle;</li>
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
                            throw new AssertionError(context + ": active 3D cross-LOD/tier overlap at ("
                                    + (ox + dx) + "," + (oy + dy) + "," + (oz + dz) + ") "
                                    + describeKey(prevNk) + " vs " + describeKey(nk));
                        }
                    }
                }
            }
        }
    }

    private static String describeKey(long nk) {
        return "tier=" + PackedNodeKey.residencyTier(nk)
                + ",shift=" + PackedNodeKey.nodeShift(nk)
                + ",origin=(" + PackedNodeKey.originSectionX(nk)
                + "," + PackedNodeKey.originSectionY(nk)
                + "," + PackedNodeKey.originSectionZ(nk) + ")";
    }

    @Test
    void concurrentBakeReadFlushAndNestedMonotoneFlightNeverOverlapOrDropLatestVersion(@TempDir Path tempDir)
            throws Exception {
        String scopeId = "sp_stage4_fuzz__minecraft:overworld";
        Map<Long, Integer> expectedVersionByChunk = new HashMap<>();
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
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

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(
                tempDir, 50_000_000L, 128, 0L, Lz4BlockCompressor.fast());
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 8192);
             ExecutorService mutatorExec = Executors.newSingleThreadExecutor()) {
            cache.switchWorldScope(scopeId);
            VclodPyramidDataSource source = new VclodPyramidDataSource(cache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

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
                    arena.uploadSection(SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(lod0Cx, 4, lod0Cz), frame, _ -> true, _ -> 0)
                            .lodLevel(0)
                            .residencyTier(ResidencyTier.L0_LIVE)
                            .voxelQuads(ByteBuffer.wrap(quadBytes).order(ByteOrder.LITTLE_ENDIAN), 1)
                            .generalQuads(ByteBuffer.allocate(0), 0)
                            .build());
                    l0Mask.setSectionState(lod0Cx, 4, lod0Cz, true, false);
                } else {
                    arena.evictChunkColumn(lod0Cx, lod0Cz);
                    l0Mask.removeColumn(lod0Cx, lod0Cz);
                }

                LodDesiredField.CameraFieldInput cam = new LodDesiredField.CameraFieldInput(
                        camX, 72.0, camZ, Math.cos(angle), 0.0, Math.sin(angle),
                        70.0f, 70.0f, 720, 2.0f, 4, 32, false, 1.0f, 12.0f, 3, 4, 4, true);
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
                    assertFalse(cache.isPageRollupPending(px, pz),
                            "Page (" + px + "," + pz + ") must not have stuck rollup pending fence");
                }
            }
            expectedVersionByChunk.clear();
            expectedVersionByChunk.putAll(finalVersions);
        }

        // Reopen cleanly from disk and verify ZERO stale overwrites across all mutated chunks!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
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
}
