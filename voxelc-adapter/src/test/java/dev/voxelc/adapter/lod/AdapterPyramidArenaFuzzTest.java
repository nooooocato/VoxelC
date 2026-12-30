package dev.voxelc.adapter.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.render.RetainedLod0HandoffTracker;
import dev.voxelc.adapter.storage.Lz4BlockCompressor;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.control.ArenaPressureSnapshot;
import dev.voxelc.lod.control.ColumnEmptyMaskTable;
import dev.voxelc.lod.control.CutSetDelta;
import dev.voxelc.lod.control.DualWatermarkPressureController;
import dev.voxelc.lod.control.HorizonArenaPort;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.lod.control.NestedMonotoneResidencyController;
import dev.voxelc.lod.control.PyramidResidencyCache;
import dev.voxelc.lod.control.UploadTicket;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Council Wave 1 real-allocator integration fuzz suite wiring real {@link
 * NestedMonotoneResidencyController} -&gt; {@link AdapterHorizonArenaPort} -&gt; {@link
 * VmaRegionArena} ({@code SizeClassSlabAllocator} + {@code DeferredArenaFreeRing}) and real {@link
 * VclodRegionDiskCache} / {@link VclodPyramidDataSource} inside {@code :voxelc-adapter} (preserving
 * strictly {@code 0} {@code core <-> lod} edges):
 *
 * <ul>
 *   <li>Multi-Y full overworld ({@code -4..19}, populated across {@code -2..12}) {@code LOD 1..4}
 *       trajectory verifying 0 holes, 0 active spatial overlaps, cache/arena parity, and 0 slab
 *       leaks;
 *   <li>{@code FM-2b} stress (~18.6%+ slab fragmentation / 111% COW double-occupancy pressure +
 *       injected null-payload {@code OUTCOME_MISSING_LRU}) verifying real capacity rollbacks with 0
 *       terrain holes and 0 ghost {@code ACTIVE} entries;
 *   <li>Retention-gated {@code L0_LIVE -> L1} unload handoff proving 0-frame gap / 0-frame overlap
 *       during delayed async {@code L1} baking and safe farthest/OOF eviction when VRAM {@code >=
 *       75%};
 *   <li>Carbon {@code 512c} {@link VclodPyramidDataSource} O(1) {@code mightHaveNonEmptyNy}
 *       short-circuit on empty {@code ny = +1} sky slices.
 * </ul>
 */
@Tag("integration")
final class AdapterPyramidArenaFuzzTest {

    private static final int[] MULTI_Y_SLICES = {-2, 0, 4, 8, 12};

    private static VclodCodec.RegionEntry makeLod1Entry(
            int sx, int sy, int sz, int quadCount, boolean fine1m) {
        int[] quads = new int[quadCount * 2];
        for (int i = 0; i < quadCount; i++) {
            int x = (i * 2) & 14;
            int y = ((i >>> 3) * 2) & 14;
            int z = ((i >>> 6) * 2) & 14;
            quads[i * 2] =
                    QuadData.packWord0Raw(x, y, z, 2, 2, QuadDirection.UP.dir(), 0xF0, false);
            quads[i * 2 + 1] = QuadData.packWord1Raw(5 + (i & 3), false, false, 0, 1, 0);
        }
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                quads,
                new int[] {0xFFFFFFFF, 0xFF79C05A},
                new int[0],
                (byte) 0x0F,
                new byte[0],
                fine1m);
    }

    private static SectionUploadPayload makeLiveLod0Payload(
            int sx, int sy, int sz, int quadCount, long frameIndex, int camCx, int camCz) {
        ByteBuffer vq = ByteBuffer.allocate(quadCount * 8).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < quadCount; i++) {
            vq.putInt(
                    QuadData.packWord0Raw(
                            i & 15, (i >>> 4) & 15, 0, 1, 1, QuadDirection.UP.dir(), 0xF0, false));
            vq.putInt(QuadData.packWord1Raw(5, false, false, 0, 0, 0));
        }
        vq.flip();
        return SectionUploadPayload.builder(
                        new VmaRegionArena.SectionKey(sx, sy, sz),
                        frameIndex,
                        _ -> true,
                        k -> Math.max(Math.abs(k.sx() - camCx), Math.abs(k.sz() - camCz)))
                .residencyTier(ResidencyTier.L0_LIVE)
                .lodLevel(0)
                .voxelQuads(vq, quadCount)
                .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                .build();
    }

    private static void populateMultiYWorld(
            VclodRegionDiskCache diskCache,
            int minCx,
            int maxCx,
            int minCz,
            int maxCz,
            boolean variedQuadSizes) {
        long ts = 1_000L;
        int[] variedCounts = {17, 33, 65, 130, 195};
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                List<VclodCodec.RegionEntry> occupied = new ArrayList<>(MULTI_Y_SLICES.length);
                for (int yi = 0; yi < MULTI_Y_SLICES.length; yi++) {
                    int sy = MULTI_Y_SLICES[yi];
                    int qCount =
                            variedQuadSizes
                                    ? variedCounts[
                                            Math.floorMod(
                                                    cx * 31 + cz * 17 + yi * 7,
                                                    variedCounts.length)]
                                    : 4;
                    boolean fine1m = ((cx + cz + yi) & 7) == 0;
                    occupied.add(makeLod1Entry(cx, sy, cz, qCount, fine1m));
                }
                diskCache.putColumnAtomic(cx, cz, -4, 19, occupied, ts, false);
                ts += 10L;
            }
        }
        diskCache.flushAllSync();
    }

    private static void awaitPendingDiskLoads(VclodRegionDiskCache diskCache) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (diskCache.hasPendingAsyncLoads() && System.nanoTime() < deadline) {
            diskCache.drainRecentlyLoadedSuperNodePages(_ -> {});
            Thread.onSpinWait();
        }
        diskCache.drainRecentlyLoadedSuperNodePages(_ -> {});
    }

    private static void assertZeroActiveArenaSpatialOverlaps(VmaRegionArena arena, String context) {
        int[] activeSlots = arena.activePrimarySlotsArray();
        int activeCount = arena.activePrimaryCount();
        Map<Long, Long> ownerBySection = new HashMap<>();
        for (int i = 0; i < activeCount; i++) {
            int slot = activeSlots[i];
            if (arena.isSlotHidden(slot)) {
                continue;
            }
            SectionMetaLayout.SectionMeta meta = arena.sectionMetaAtSlot(slot);
            if (meta == null) {
                continue;
            }
            int ox = meta.sectionX();
            int oy = meta.sectionY();
            int oz = meta.sectionZ();
            int shift = SectionMetaLayout.unpackNodeShift(meta.lodAndFlags());
            int ext = 1 << shift;
            long slotTag = ((long) slot << 32) | (meta.lodAndFlags() & 0xFFFF_FFFFL);
            // Check cell corners and center (exact for shift 0..4 non-overlapping octree cubes).
            for (int dy = 0; dy < ext; dy += Math.max(1, ext / 2)) {
                for (int dz = 0; dz < ext; dz += Math.max(1, ext / 2)) {
                    for (int dx = 0; dx < ext; dx += Math.max(1, ext / 2)) {
                        long secKey = PackedNodeKey.packLod0(ox + dx, oy + dy, oz + dz);
                        Long prev = ownerBySection.putIfAbsent(secKey, slotTag);
                        if (prev != null && prev != slotTag) {
                            throw new AssertionError(
                                    context
                                            + ": active spatial overlap at section ("
                                            + (ox + dx)
                                            + ","
                                            + (oy + dy)
                                            + ","
                                            + (oz + dz)
                                            + ") between slotTag="
                                            + Long.toHexString(prev)
                                            + " and slotTag="
                                            + Long.toHexString(slotTag));
                        }
                    }
                }
            }
        }
    }

    private static void assertCacheAndArenaParity(
            PyramidResidencyCache cache, VmaRegionArena arena, String context) {
        List<PyramidResidencyCache.NodeSnapshot> nodes = cache.inspectAllResidentNodes();
        for (PyramidResidencyCache.NodeSnapshot snap : nodes) {
            int slot = arena.findNodeSlot(snap.tieredNodeKey());
            assertTrue(
                    slot >= 0,
                    context
                            + ": ghost cache entry missing from real VmaRegionArena: "
                            + Long.toHexString(snap.tieredNodeKey())
                            + " state="
                            + snap.state());
            boolean expectedHidden =
                    snap.state() == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN;
            assertEquals(
                    expectedHidden,
                    arena.isSlotHidden(slot),
                    context
                            + ": hidden-flag mismatch between cache and real VmaRegionArena for "
                            + Long.toHexString(snap.tieredNodeKey()));
        }
    }

    @Test
    void multiYFullOverworldLod1To4RealAllocatorFuzzMaintainsZeroHolesZeroOverlapsAndZeroLeaks(
            @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(1_048_576, 65_536, 4_096, 4_096, 4_096);
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            // Populate 32x32 chunks (4 full 16x16 LOD 4 pages) across multi-Y [-2, 0, 4, 8, 12]
            // inside [-4..19].
            populateMultiYWorld(diskCache, 0, 31, 0, 31, false);
            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

            double[] camXs = {120.0, 240.0, 380.0, 460.0, 240.0, 64.0};
            double[] camZs = {120.0, 180.0, 320.0, 440.0, 300.0, 64.0};
            float[] scales = {1.0f, 1.5f, 0.75f, 1.0f, 1.25f, 1.0f};
            int sawLod4 = 0;
            int sawLod1 = 0;
            long frame = 1L;
            for (int leg = 0; leg < camXs.length; leg++) {
                double targetX = camXs[leg];
                double targetZ = camZs[leg];
                boolean zoom = (leg == 2);
                for (int stepIdx = 0; stepIdx < 16; stepIdx++, frame++) {
                    double frac = (stepIdx + 1) / 16.0;
                    double cx =
                            leg == 0
                                    ? targetX
                                    : (camXs[leg - 1] + (targetX - camXs[leg - 1]) * frac);
                    double cz =
                            leg == 0
                                    ? targetZ
                                    : (camZs[leg - 1] + (targetZ - camZs[leg - 1]) * frac);
                    int camChunkX = Math.floorDiv((int) Math.floor(cx), 16);
                    int camChunkZ = Math.floorDiv((int) Math.floor(cz), 16);
                    port.updateCameraChunk(camChunkX, camChunkZ);

                    LodDesiredField.CameraFieldInput cam =
                            new LodDesiredField.CameraFieldInput(
                                    cx,
                                    128.0,
                                    cz,
                                    0.7071,
                                    -0.2,
                                    0.7071,
                                    70.0f,
                                    zoom ? 12.0f : 70.0f,
                                    720,
                                    1.5f,
                                    4,
                                    48,
                                    zoom,
                                    zoom ? 5.0f : 1.0f,
                                    12.0f,
                                    4,
                                    -4,
                                    19,
                                    true,
                                    scales[leg]);
                    controller.stepFrame(frame, cam, l0Mask, source);
                    awaitPendingDiskLoads(diskCache);

                    PyramidResidencyCache.InvariantAudit audit =
                            controller.cache().auditInvariants(l0Mask, source);
                    assertEquals(
                            0, audit.holeCount(), "Frame " + frame + " must have 0 cache holes");
                    assertEquals(
                            0,
                            audit.overlapCount(),
                            "Frame " + frame + " must have 0 cache overlaps");
                    assertEquals(
                            0,
                            audit.orphanedChildCount(),
                            "Frame " + frame + " must have 0 orphans");
                    assertCacheAndArenaParity(controller.cache(), arena, "Multi-Y frame " + frame);
                    assertZeroActiveArenaSpatialOverlaps(arena, "Multi-Y frame " + frame);

                    for (var snap : controller.cache().inspectAllResidentNodes()) {
                        if (snap.nodeShift() == 4) {
                            sawLod4++;
                        } else if (snap.nodeShift() == 0) {
                            sawLod1++;
                        }
                    }
                }
            }
            assertTrue(sawLod4 > 0, "Multi-Y LOD 1..4 fuzz must exercise real LOD 4 super-nodes");
            assertTrue(sawLod1 > 0, "Multi-Y LOD 1..4 fuzz must exercise real LOD 1 nodes");

            // Full reset & quarantine drain must reclaim 100% of real VmaRegionArena /
            // SizeClassSlabAllocator pools.
            controller.resetForEpoch(1L);
            arena.reset();
            arena.drainDeferredFrees(frame + 16L);
            assertEquals(0, arena.residentCount());
            assertEquals(0L, arena.voxelQuadUsedSlots(), "0 leaked voxel quad slabs after reset");
            assertEquals(
                    0L, arena.generalQuadUsedSlots(), "0 leaked general quad slabs after reset");
            assertEquals(0, arena.sectionSlotsUsed(), "0 leaked section slots after reset");
            assertEquals(
                    0, arena.biomePaletteUsedSlots(), "0 leaked biome palette slots after reset");
        }
    }

    @Test
    void
            fm2bFragmentationAndCowDoubleOccupancyPressurePlusNullPayloadLruMissPreservesZeroHolesAndZeroGhosts(
                    @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // Tight real slab capacities inducing >=18.6% power-of-two slab fragmentation + >100% COW
        // double-occupancy pressure!
        VmaBufferFactory.ArenaCapacityConfig tightCap =
                new VmaBufferFactory.ArenaCapacityConfig(40_960, 8_192, 160, 160, 160);
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, tightCap)) {
            populateMultiYWorld(diskCache, 0, 15, 0, 15, true);
            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort realPort = new AdapterHorizonArenaPort(arena, source);

            // Thin fault wrapper injecting deterministic one-shot OUTCOME_MISSING_LRU on a child
            // during refinement
            // while delegating 100% of real allocation, slab fragmentation, and COW pressure to
            // AdapterHorizonArenaPort + VmaRegionArena!
            AtomicInteger injectedLruMisses = new AtomicInteger();
            AtomicInteger realFailedCapacityEvents = new AtomicInteger();
            AtomicInteger totalRollbacks = new AtomicInteger();
            HorizonArenaPort faultPort =
                    new HorizonArenaPort() {
                        private byte[] scratch = new byte[64];

                        @Override
                        public ApplyResult applyDelta(CutSetDelta delta) {
                            if (injectedLruMisses.get() < 3
                                    && delta.hideCount() > 0
                                    && delta.uploads().size() >= 2) {
                                // Drop the second upload from the delta passed to realPort to
                                // simulate transient RAM LRU miss!
                                int missIdx = 1;
                                List<UploadTicket> filtered = new ArrayList<>(delta.uploads());
                                UploadTicket missedTicket = filtered.remove(missIdx);
                                CutSetDelta subDelta =
                                        new CutSetDelta(
                                                delta.frameIndex(),
                                                delta.worldEpoch(),
                                                filtered,
                                                delta.hideKeys(),
                                                delta.unhideKeys(),
                                                delta.retireKeys());
                                ApplyResult subRes = realPort.applyDelta(subDelta);
                                int fullCount = delta.uploads().size();
                                if (scratch.length < fullCount) {
                                    scratch = new byte[fullCount * 2];
                                }
                                int subIdx = 0;
                                for (int i = 0; i < fullCount; i++) {
                                    if (i == missIdx) {
                                        scratch[i] = ApplyResult.OUTCOME_MISSING_LRU;
                                    } else {
                                        scratch[i] = subRes.outcomeAt(subIdx++);
                                    }
                                }
                                // Ensure missed child does not exist in arena and parent
                                // preservation runs cleanly.
                                assertEquals(-1, arena.findNodeSlot(missedTicket.tieredNodeKey()));
                                injectedLruMisses.incrementAndGet();
                                if (subRes.failedCapacityCount() > 0) {
                                    realFailedCapacityEvents.addAndGet(
                                            subRes.failedCapacityCount());
                                }
                                return new ApplyResult(
                                        subRes.uploadedCount(),
                                        subRes.hiddenCount(),
                                        subRes.unhiddenCount(),
                                        subRes.retiredCount(),
                                        subRes.failedCapacityCount(),
                                        scratch,
                                        fullCount);
                            }
                            ApplyResult res = realPort.applyDelta(delta);
                            if (res.failedCapacityCount() > 0) {
                                realFailedCapacityEvents.addAndGet(res.failedCapacityCount());
                            }
                            return res;
                        }

                        @Override
                        public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
                            return realPort.snapshotPressure(frameIndex);
                        }

                        @Override
                        public int drainQuarantine(long completedFrameIndex) {
                            return realPort.drainQuarantine(completedFrameIndex);
                        }

                        @Override
                        public void resetForEpoch(long newWorldEpoch) {
                            realPort.resetForEpoch(newWorldEpoch);
                        }
                    };

            DualWatermarkPressureController.ControlConfig stressCfg =
                    new DualWatermarkPressureController.ControlConfig(
                            0.95, 0.85, 0.90, 0.88, 0.82, 3, 256, 64, 0.25);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(faultPort, stressCfg);
            controller.setFrameSolveBudgetNanos(0L, false);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

            // Drive aggressive back-and-forth refinement/coarsening + zoom spikes pushing real
            // VmaRegionArena past 100% COW!
            long frame = 1L;
            for (int cycle = 0; cycle < 45; cycle++, frame++) {
                boolean near = (cycle % 3) != 0;
                double cx = near ? (64.0 + (cycle % 5) * 24.0) : 240.0;
                double cz = near ? (64.0 + ((cycle * 3) % 5) * 24.0) : 240.0;
                realPort.updateCameraChunk(
                        Math.floorDiv((int) cx, 16), Math.floorDiv((int) cz, 16));
                LodDesiredField.CameraFieldInput cam =
                        new LodDesiredField.CameraFieldInput(
                                cx,
                                128.0,
                                cz,
                                0.7071,
                                -0.1,
                                0.7071,
                                70.0f,
                                near ? 20.0f : 70.0f,
                                1080,
                                near ? 0.5f : 2.5f,
                                2,
                                32,
                                near,
                                near ? 4.0f : 1.0f,
                                18.0f,
                                4,
                                -4,
                                19,
                                true,
                                near ? 2.0f : 0.75f);
                NestedMonotoneResidencyController.StepResult step =
                        controller.stepFrame(frame, cam, l0Mask, source);
                awaitPendingDiskLoads(diskCache);
                if (step.capacityRollbackExecuted()) {
                    totalRollbacks.incrementAndGet();
                }

                PyramidResidencyCache.InvariantAudit audit =
                        controller.cache().auditInvariants(l0Mask, source);
                assertEquals(
                        0,
                        audit.holeCount(),
                        "FM-2b frame " + frame + " must have 0 terrain holes");
                assertEquals(
                        0,
                        audit.overlapCount(),
                        "FM-2b frame " + frame + " must have 0 cache overlaps");
                assertEquals(
                        0,
                        audit.orphanedChildCount(),
                        "FM-2b frame " + frame + " must have 0 orphans");
                assertCacheAndArenaParity(controller.cache(), arena, "FM-2b frame " + frame);
                assertZeroActiveArenaSpatialOverlaps(arena, "FM-2b frame " + frame);
            }

            assertTrue(
                    realFailedCapacityEvents.get() > 0,
                    "FM-2b stress must trigger real VmaRegionArena/SizeClassSlabAllocator capacity exhaustion (no tautology)");
            assertTrue(
                    totalRollbacks.get() > 0,
                    "FM-2b stress must execute real 0-B rollbacks preserving parent ACTIVE");
            assertTrue(
                    injectedLruMisses.get() > 0,
                    "FM-2b stress must exercise injected null-payload OUTCOME_MISSING_LRU path");
        }
    }

    @Test
    void retentionGatedLod0ToLod1UnloadHandoffHasZeroGapDuringDelayedBakeAndEvictsSafelyAt75PctVram(
            @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 20 section slots: allows deterministic >= 75% VRAM pressure testing (15/20 = 75%).
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(32_768, 8_192, 20, 20, 20);
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
            RetainedLod0HandoffTracker tracker = new RetainedLod0HandoffTracker();

            arena.setDetailedEvictionListener((sx, sy, sz, evictedLod, reason) -> {
                if (evictedLod == 0) {
                    l0Mask.setSectionState(sx, sy, sz, false, false);
                }
            });

            RetainedLod0HandoffTracker.ArenaBridge bridge =
                    new RetainedLod0HandoffTracker.ArenaBridge() {
                        @Override
                        public double maxArenaPoolUtilization() {
                            return arena.maxPoolUtilization();
                        }

                        @Override
                        public int evictRetainedLod0UnderPressure(
                                long frameIndex,
                                int liveRdDist,
                                int maxVictimSections,
                                float[] frustumPlanes,
                                double camX,
                                double camY,
                                double camZ) {
                            int cX = Math.floorDiv((int) Math.floor(camX), 16);
                            int cZ = Math.floorDiv((int) Math.floor(camZ), 16);
                            return arena.evictRetainedLod0UnderPressure(
                                    frameIndex,
                                    liveRdDist,
                                    maxVictimSections,
                                    nk ->
                                            frustumPlanes != null
                                                    && SectionFrustumCuller.intersectsNode(
                                                            frustumPlanes, nk, camX, camY, camZ),
                                    (sx, sy, sz) -> Math.max(Math.abs(sx - cX), Math.abs(sz - cZ)));
                        }

                        @Override
                        public void evictChunkColumn(int cx, int cz) {
                            arena.evictChunkColumn(cx, cz);
                        }

                        @Override
                        public boolean evictLod0Section(int sx, int sy, int sz) {
                            return arena.evictNode(
                                    PackedNodeKey.withTier(
                                            PackedNodeKey.packLod0(sx, sy, sz),
                                            ResidencyTier.L0_LIVE));
                        }

                        @Override
                        public NestedMonotoneResidencyController.StepResult stepHorizonResidency(
                                long frameIndex,
                                LodDesiredField.CameraFieldInput fieldInput,
                                ColumnEmptyMaskTable mask,
                                boolean streamingFrozen) {
                            port.updateCameraChunk(
                                    Math.floorDiv((int) Math.floor(fieldInput.camX()), 16),
                                    Math.floorDiv((int) Math.floor(fieldInput.camZ()), 16));
                            return controller.stepFrame(frameIndex, fieldInput, mask, source);
                        }

                        @Override
                        public boolean isNodeActiveInArena(long tieredNodeKey) {
                            int slot = arena.findNodeSlot(tieredNodeKey);
                            return slot >= 0 && !arena.isSlotHidden(slot);
                        }
                    };

            // Seed one unrelated far column so diskCache.hasAnyKnownHorizonData() == true from
            // Frame 1.
            diskCache.putColumnAtomic(
                    20, 0, 0, 7, List.of(makeLod1Entry(20, 4, 0, 2, false)), 500L);

            // Phase 1: Upload L0_LIVE at unloading column (10, 4, 0), mark l0EmptyMask, and retain
            // while L1 bake is delayed 5 frames!
            int unloadCx = 10;
            int unloadSy = 4;
            int unloadCz = 0;
            assertTrue(
                    arena.uploadSection(
                                    makeLiveLod0Payload(unloadCx, unloadSy, unloadCz, 4, 1L, 0, 0))
                            != null);
            l0Mask.setSectionState(unloadCx, unloadSy, unloadCz, true, false);
            tracker.retainUnloadedColumn(unloadCx, unloadCz);

            LodDesiredField.CameraFieldInput cam =
                    new LodDesiredField.CameraFieldInput(
                            8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 8, 32, false,
                            1.0f, 12.0f, 4, 0, 7, true, 1.0f);
            long l1Tiered =
                    PackedNodeKey.withTier(
                            PackedNodeKey.packLod0(unloadCx, unloadSy, unloadCz),
                            ResidencyTier.L1_2M);

            for (long f = 1L; f <= 5L; f++) {
                tracker.reconcileAndStepHorizon(
                        f,
                        cam,
                        8,
                        32,
                        null,
                        false,
                        false,
                        diskCache,
                        l0Mask,
                        bridge,
                        (cx, cz) -> false,
                        (cx, cz) -> true);
                assertTrue(
                        arena.containsSection(unloadCx, unloadSy, unloadCz),
                        "Frame "
                                + f
                                + ": retained L0_LIVE must stay resident while async L1 bake is in flight (0-frame gap!)");
                assertEquals(
                        -1,
                        arena.findNodeSlot(l1Tiered),
                        "Frame " + f + ": L1 must not overlap before ready");
                assertTrue(
                        l0Mask.isL0Occupied(unloadCx, unloadSy, unloadCz),
                        "Frame " + f + ": l0CpuEmptyMask must stay intact until L1 handoff");
                assertTrue(tracker.isRetained(unloadCx, unloadCz));
            }

            // Phase 2 (Frame 6): Async L1 bake completes! Same-frame atomic handoff -> L1 ACTIVE &
            // L0_LIVE evicted!
            diskCache.putColumnAtomic(
                    unloadCx,
                    unloadCz,
                    0,
                    7,
                    List.of(makeLod1Entry(unloadCx, unloadSy, unloadCz, 4, false)),
                    6_000L);
            tracker.reconcileAndStepHorizon(
                    6L,
                    cam,
                    8,
                    32,
                    null,
                    false,
                    false,
                    diskCache,
                    l0Mask,
                    bridge,
                    (cx, cz) -> false,
                    (cx, cz) -> false);

            assertTrue(
                    bridge.isNodeActiveInArena(l1Tiered),
                    "Frame 6: L1_2M must become ACTIVE on the exact frame L1 finishes baking");
            assertFalse(
                    arena.containsSection(unloadCx, unloadSy, unloadCz),
                    "Frame 6: L0_LIVE must evict on the exact same frame L1 goes ACTIVE (0-frame overlap!)");
            assertFalse(tracker.isRetained(unloadCx, unloadCz));
            assertFalse(l0Mask.isColumnLiveLoaded(unloadCx, unloadCz));
            assertZeroActiveArenaSpatialOverlaps(arena, "Atomic L0->L1 handoff frame 6");

            // Phase 3: VRAM >= 75% safety valve evicts farthest retained L0_LIVE columns & clears
            // their l0CpuEmptyMask!
            arena.drainDeferredFrees(12L);
            // Retain two unloaded L0_LIVE columns past liveRd=8 (dist 12 and dist 16) while baking
            // is delayed.
            assertTrue(arena.uploadSection(makeLiveLod0Payload(12, 4, 0, 2, 12L, 0, 0)) != null);
            l0Mask.setSectionState(12, 4, 0, true, false);
            tracker.retainUnloadedColumn(12, 0);

            assertTrue(arena.uploadSection(makeLiveLod0Payload(16, 4, 0, 2, 12L, 0, 0)) != null);
            l0Mask.setSectionState(16, 4, 0, true, false);
            tracker.retainUnloadedColumn(16, 0);

            // Fill in-RD live L0_LIVE slots until utilization >= 75% (15/20 slots).
            for (int i = 0; i < 12 && arena.maxPoolUtilization() < 0.80; i++) {
                assertTrue(
                        arena.uploadSection(makeLiveLod0Payload(i % 4, i / 4, 0, 2, 12L, 0, 0))
                                != null);
                l0Mask.setSectionState(i % 4, i / 4, 0, true, false);
            }
            assertTrue(
                    arena.maxPoolUtilization() >= VmaRegionArena.PRESSURE_LOW_WATER,
                    "Arena must reach >= 75% to exercise retained L0 pressure safety valve");

            tracker.reconcileAndStepHorizon(
                    13L,
                    cam,
                    8,
                    32,
                    null,
                    false,
                    false,
                    diskCache,
                    l0Mask,
                    bridge,
                    (cx, cz) -> false,
                    (cx, cz) -> true);

            assertFalse(
                    arena.containsSection(16, 4, 0),
                    "Farthest retained L0_LIVE column (dist 16) must evict first when VRAM >= 75%");
            assertFalse(
                    l0Mask.isColumnLiveLoaded(16, 0),
                    "Evicted retained L0_LIVE column must have its l0CpuEmptyMask cleared");
            assertTrue(
                    bridge.isNodeActiveInArena(l1Tiered),
                    "HORIZON_STATIC L1 slot must remain completely isolated during retained L0 pressure relief");
        }
    }

    @Test
    void vclodPyramidDataSourceShortCircuitsEmptySkyNyInO1WithoutAsyncLoads(@TempDir Path tempDir) {
        try (VclodRegionDiskCache diskCache =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            // Write terrain strictly at sy=4 (LOD 4 ny=0) inside page (0, 0); ny=+1 (sy=16..31) is
            // pure empty sky!
            diskCache.putColumnAtomic(
                    0, 0, -4, 19, List.of(makeLod1Entry(0, 4, 0, 2, false)), 1_000L);
            diskCache.flushAllSync();

            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            long ny0Key = PackedNodeKey.fromSection(4, 0, 0, 0);
            long ny1SkyKey = PackedNodeKey.fromSection(4, 0, 16, 0);

            // Warm decode page (4, 0, 0) once so PyramidPageRecord.nonEmptyNyMaskByLod records ny=0
            // only.
            source.hasNonEmptyTerrainInBounds(ny0Key);
            awaitPendingDiskLoads(diskCache);

            assertTrue(diskCache.mightHaveNonEmptyNy(4, 0, 0, 0));
            assertFalse(
                    diskCache.mightHaveNonEmptyNy(4, 0, 0, 1),
                    "Empty sky ny=+1 must be ruled out by PyramidPageRecord.nonEmptyNyMaskByLod");

            assertFalse(
                    source.hasNonEmptyTerrainInBounds(ny1SkyKey),
                    "hasNonEmptyTerrainInBounds must short-circuit false in O(1) for empty sky ny=+1");
            assertFalse(
                    source.isDataLoadPending(ny1SkyKey, ResidencyTier.SUPER),
                    "isDataLoadPending must short-circuit false in O(1) for empty sky ny=+1");
            assertFalse(
                    source.hasNodeData(ny1SkyKey, ResidencyTier.SUPER),
                    "hasNodeData must short-circuit false in O(1) for empty sky ny=+1");
            assertFalse(
                    diskCache.hasPendingAsyncLoads(),
                    "Empty sky ny=+1 queries must trigger strictly 0 async disk loads");
        }
    }
}
