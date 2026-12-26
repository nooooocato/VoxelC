package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.visibility.CameraView;
import dev.voxelc.core.visibility.SectionVisibilityTraverser;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.runtime.RingStagingBelt;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.AllocationAssertions;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L0/L2 tests for Track {@code L-1b} Phase 1 FR-2: idempotent {@link ArenaRegionBuckets}
 * hide/unhide + {@code mutationVersion} bump, active-only {@code uSectionOrder}, dormant nested
 * parent pinning (4-frame GPU occlusion + 180-frame cold + retention sweep), ascending-{@code
 * ownerSlot} sorted {@code N+3} quarantine writes triggering {@code 0} {@link RingStagingBelt}
 * {@code carveOutOverlap} scans, and {@code 0 B} hot-path allocs.
 */
final class DormantParentHideAndQuarantineSortTest {

    private static float[] allPassFrustumPlanes() {
        float[] planes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
        for (int i = 0; i < 6; i++) {
            planes[i * 4 + 3] = 1_000_000.0f;
        }
        return planes;
    }

    private static SectionUploadPayload payload(
            int sx,
            int sy,
            int sz,
            int nodeShift,
            int lodLevel,
            ResidencyTier tier,
            int voxelQuads,
            long frameIndex) {
        return SectionUploadPayload.builder(
                        new VmaRegionArena.SectionKey(sx, sy, sz),
                        frameIndex,
                        k -> k.sx() >= 0,
                        k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                .voxelQuads(ByteBuffer.allocate(voxelQuads * QuadData.BYTE_SIZE), voxelQuads)
                .lodLevel(lodLevel)
                .nodeShift(nodeShift)
                .fine1mCells(tier == ResidencyTier.L1_1M)
                .residencyTier(tier)
                .build();
    }

    @Test
    void arenaRegionBucketsHideAndUnhideAreIdempotentAndCompactActiveBuckets() {
        ArenaRegionBuckets buckets = new ArenaRegionBuckets(32);
        long nk = ArenaTierKeys.packTieredKey(1, 0, 0, 0, ResidencyTier.SUPER);
        long packed = ArenaResidentTracker.packPosLod(0, 0, 0, 2);

        buckets.addPrimarySlot(5, packed, nk, 0, 0, 0, true);
        assertEquals(1, buckets.activeBucketCount());
        assertEquals(0, buckets.hiddenSlotCount());
        assertFalse(buckets.isSlotHidden(5));

        // First hide detaches slot and removes empty bucket.
        assertTrue(buckets.hideSlot(5));
        assertEquals(0, buckets.activeBucketCount());
        assertEquals(1, buckets.hiddenSlotCount());
        assertTrue(buckets.isSlotHidden(5));

        // Second hide is a strict no-op.
        assertFalse(buckets.hideSlot(5));
        assertEquals(1, buckets.hiddenSlotCount());

        // First unhide re-attaches slot and restores continuationOwnerCount + bounds.
        assertTrue(buckets.unhideSlot(5));
        assertEquals(1, buckets.activeBucketCount());
        assertEquals(0, buckets.hiddenSlotCount());
        assertFalse(buckets.isSlotHidden(5));
        assertEquals(1, buckets.bucketForSlot(5).continuationOwnerCount);
        assertEquals(32, buckets.bucketForSlot(5).nodeExtentMeters(0));

        // Second unhide is a strict no-op; hiding/unhiding absent slot is also a no-op.
        assertFalse(buckets.unhideSlot(5));
        assertFalse(buckets.hideSlot(12));
        assertFalse(buckets.unhideSlot(12));
    }

    @Test
    void hideAndUnhideBumpMutationVersionIffStateChangesAndEmitStrictlyActiveSectionOrder() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cfg =
                new VmaBufferFactory.ArenaCapacityConfig(262_144, 4_096, 64, 64, 64);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cfg)) {
            // Upload a multi-slice dormant parent (> 65,535 quads => 1 primary + 1 continuation
            // slot)
            // and two active children so we verify BOTH primary and continuation slices leave
            // uSectionOrder.
            int multiSliceQuads = SectionMetaLayout.MAX_QUADS_PER_SLICE + 16;
            var parent =
                    arena.uploadSection(
                            payload(0, 0, 0, 1, 2, ResidencyTier.SUPER, multiSliceQuads, 1L));
            var childA = arena.uploadSection(payload(0, 0, 0, 0, 1, ResidencyTier.L1_1M, 32, 1L));
            var childB = arena.uploadSection(payload(1, 0, 0, 0, 0, ResidencyTier.L0_LIVE, 32, 1L));
            assertNotNull(parent);
            assertNotNull(childA);
            assertNotNull(childB);
            assertEquals(1, arena.continuationSlots(parent.sectionSlot()).length);
            int parentContSlot = arena.continuationSlots(parent.sectionSlot())[0];

            long parentKey = ArenaTierKeys.packTieredKey(1, 0, 0, 0, ResidencyTier.SUPER);
            long childAKey = ArenaTierKeys.packTieredKey(0, 0, 0, 0, ResidencyTier.L1_1M);
            int quadsBeforeHide = arena.allocatedVoxelQuadSlots();

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] out = new int[64];
            CameraView view = CameraView.of(8.0, 8.0, 8.0, allPassFrustumPlanes(), 12, 64);

            // Initially all 3 primaries + parent's continuation slice are emitted.
            int c0 = traverser.traverse(arena, view, out);
            assertTrue(contains(out, c0, parent.sectionSlot()));
            assertTrue(contains(out, c0, parentContSlot));
            assertTrue(contains(out, c0, childA.sectionSlot()));
            assertTrue(contains(out, c0, childB.sectionSlot()));

            // Hide parent: state changes -> mutationVersion increments by 1, VRAM slabs remain
            // intact!
            long v0 = arena.mutationVersion();
            assertTrue(arena.hideNode(parentKey));
            assertEquals(
                    v0 + 1L,
                    arena.mutationVersion(),
                    "State-changing hide must bump mutationVersion");
            assertTrue(arena.isNodeHidden(parentKey));
            assertEquals(1, arena.hiddenSlotCount());
            assertEquals(
                    quadsBeforeHide,
                    arena.allocatedVoxelQuadSlots(),
                    "Hide must not free VRAM slabs");

            // Repeated hide on already-hidden parent: strict no-op, ZERO spurious mutationVersion
            // bump!
            assertFalse(arena.hideNode(parentKey));
            assertEquals(
                    v0 + 1L,
                    arena.mutationVersion(),
                    "Repeated hide must NOT bump mutationVersion");

            // Unhide on active child: strict no-op, ZERO spurious mutationVersion bump!
            assertFalse(arena.unhideNode(childAKey));
            assertEquals(
                    v0 + 1L,
                    arena.mutationVersion(),
                    "Unhide on active slot must NOT bump mutationVersion");

            // Active-only uSectionOrder MUST exclude both parent primary AND continuation slice!
            int cHidden = traverser.traverse(arena, view, out);
            assertFalse(
                    contains(out, cHidden, parent.sectionSlot()),
                    "Hidden parent must not enter uSectionOrder");
            assertFalse(
                    contains(out, cHidden, parentContSlot),
                    "Hidden parent continuation slice must not enter uSectionOrder");
            assertTrue(contains(out, cHidden, childA.sectionSlot()));
            assertTrue(contains(out, cHidden, childB.sectionSlot()));

            // Unhide parent: state changes -> mutationVersion increments by 1, parent returns with
            // 0 VRAM alloc!
            assertTrue(arena.unhideNode(parentKey));
            assertEquals(
                    v0 + 2L,
                    arena.mutationVersion(),
                    "State-changing unhide must bump mutationVersion");
            assertFalse(arena.isNodeHidden(parentKey));
            assertEquals(0, arena.hiddenSlotCount());

            // Repeated unhide: strict no-op!
            assertFalse(arena.unhideNode(parentKey));
            assertEquals(
                    v0 + 2L,
                    arena.mutationVersion(),
                    "Repeated unhide must NOT bump mutationVersion");

            int cUnhidden = traverser.traverse(arena, view, out);
            assertTrue(contains(out, cUnhidden, parent.sectionSlot()));
            assertTrue(contains(out, cUnhidden, parentContSlot));

            // reset() must clear hidden state cleanly
            assertTrue(arena.hideNode(parentKey));
            assertEquals(1, arena.hiddenSlotCount());
            arena.reset();
            assertEquals(0, arena.hiddenSlotCount());
        }
    }

    @Test
    void
            dormantHiddenParentIsPinnedAgainst4FrameGpuOcclusion180FrameColdEvictionAndRetentionSweep() {
        // 8 section slots: 7 slots = 87.5% >= 85% triggers pressure eviction.
        VmaBufferFactory.ArenaCapacityConfig cfg =
                new VmaBufferFactory.ArenaCapacityConfig(1_024, 1_024, 8, 8, 8);
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, cfg)) {
            // Upload dormant parent (SUPER, out-of-frustum x=-20 so it would normally be #1
            // victim!)
            // plus 6 other slots (out-of-frustum L1_2M and in-frustum L0_LIVE).
            var dormantParent =
                    arena.uploadSection(payload(-20, 0, 0, 1, 2, ResidencyTier.SUPER, 32, 10L));
            var victimA =
                    arena.uploadSection(payload(-10, 0, 0, 0, 1, ResidencyTier.L1_2M, 32, 10L));
            var victimB =
                    arena.uploadSection(payload(-12, 0, 0, 0, 1, ResidencyTier.L1_2M, 32, 10L));
            var l0A = arena.uploadSection(payload(1, 0, 0, 0, 0, ResidencyTier.L0_LIVE, 32, 10L));
            var l0B = arena.uploadSection(payload(2, 0, 0, 0, 0, ResidencyTier.L0_LIVE, 32, 10L));
            var l0C = arena.uploadSection(payload(3, 0, 0, 0, 0, ResidencyTier.L0_LIVE, 32, 10L));
            var l0D = arena.uploadSection(payload(4, 0, 0, 0, 0, ResidencyTier.L0_LIVE, 32, 10L));
            assertNotNull(dormantParent);
            assertNotNull(victimA);
            assertNotNull(victimB);
            assertNotNull(l0A);
            assertNotNull(l0B);
            assertNotNull(l0C);
            assertNotNull(l0D);

            long parentKey = ArenaTierKeys.packTieredKey(1, -20, 0, 0, ResidencyTier.SUPER);
            assertTrue(arena.hideNode(parentKey));

            // 1. Enable GPU visibility feedback and advance 250 frames (> warmup 6, > 4f occlusion,
            // > 180f cold!)
            //    Mark only L0 slots GPU-visible; dormantParent receives ZERO GPU visibility bits.
            arena.setGpuVisibilityFeedbackActive(true);
            long frame = 260L;
            arena.markGpuSectionVisible(l0A.sectionSlot(), frame - 1);
            arena.markGpuSectionVisible(l0B.sectionSlot(), frame - 1);
            arena.markGpuSectionVisible(l0C.sectionSlot(), frame - 1);
            arena.markGpuSectionVisible(l0D.sectionSlot(), frame - 1);
            assertFalse(
                    arena.isGpuOccluded(dormantParent.sectionSlot(), frame),
                    "Dormant hidden parent must never be classified as GPU-occluded");

            // 2. Pressure eviction (covers 4f GPU-occlusion AND 180f cold-idle tiers): must skip
            // dormantParent!
            int evicted =
                    arena.evictPressureVictimsByNode(
                            frame,
                            8,
                            nk -> PackedNodeKey.originSectionX(nk) >= 0,
                            (sx, sy, sz) -> Math.abs(sx));
            assertTrue(evicted >= 1);
            assertEquals(
                    dormantParent.sectionSlot(),
                    arena.findNodeSlot(parentKey),
                    "Dormant hidden parent must survive 4-frame GPU-occlusion and 180-frame cold pressure eviction");
            assertTrue(arena.isNodeHidden(parentKey));

            // 3. Retention sweep with grace (far beyond maxFrustumDist & >180 idle frames): must
            // skip dormantParent!
            arena.evictOutOfRetentionWithGraceByNode(
                    5,
                    5,
                    5,
                    5,
                    frame + 200L,
                    10L,
                    nk -> PackedNodeKey.originSectionX(nk) >= 0,
                    (sx, sy, sz) -> Math.abs(sx));
            assertEquals(
                    dormantParent.sectionSlot(),
                    arena.findNodeSlot(parentKey),
                    "Dormant hidden parent must survive retention sweeps");

            // 4. Fill remaining slots and trigger allocatePoolWithEviction (clock + buddy-block):
            // dormantParent stays pinned!
            arena.drainDeferredFrees(frame + 210L);
            for (int x = 5; x < 12; x++) {
                arena.uploadSection(
                        payload(x, 0, 0, 0, 0, ResidencyTier.L0_LIVE, 32, frame + 220L + x));
            }
            assertEquals(
                    dormantParent.sectionSlot(),
                    arena.findNodeSlot(parentKey),
                    "Dormant hidden parent must remain pinned during allocatePoolWithEviction clock & buddy eviction");

            // 5. Unhide succeeds with zero re-upload
            assertTrue(arena.unhideNode(parentKey));
            assertFalse(arena.isNodeHidden(parentKey));
        }
    }

    @Test
    void ascendingOwnerSlotQuarantineWritesTriggerZeroRingStagingBeltOverlapScans() {
        Map<ArenaPoolId, Long> poolHandles = new EnumMap<>(ArenaPoolId.class);
        Map<Long, byte[]> dstMemory = new java.util.HashMap<>();
        List<RingStagingBelt.CopyRegion> sectionMetaCopies = new ArrayList<>();
        ByteBuffer[] activeSlab = new ByteBuffer[1];
        long nextHandle = 1L;
        for (ArenaPoolId id : ArenaPoolId.values()) {
            poolHandles.put(id, nextHandle++);
        }
        long sectionMetaHandle = poolHandles.get(ArenaPoolId.SECTION_META);

        RingStagingBelt.SlabOps slabOps =
                new RingStagingBelt.SlabOps() {
                    @Override
                    public RingStagingBelt.SlabBuffer createSlab(long byteSize) {
                        ByteBuffer mem =
                                ByteBuffer.allocate((int) byteSize).order(ByteOrder.LITTLE_ENDIAN);
                        return new RingStagingBelt.SlabBuffer(0x1000L, 0x2000L, mem, byteSize);
                    }

                    @Override
                    public RingStagingBelt.SlabBuffer createOverflowBuffer(ByteBuffer src) {
                        throw new AssertionError("Quarantine test should fit in ring slab");
                    }

                    @Override
                    public void destroyBuffer(RingStagingBelt.SlabBuffer buffer) {}

                    @Override
                    public void flushSlabRange(
                            RingStagingBelt.SlabBuffer slab, long offset, long size) {
                        activeSlab[0] = slab.mapped();
                    }

                    @Override
                    public void cmdCopyRegions(
                            long srcBuffer,
                            long dstBuffer,
                            List<RingStagingBelt.CopyRegion> regions) {
                        byte[] dst = dstMemory.get(dstBuffer);
                        if (dstBuffer == sectionMetaHandle) {
                            sectionMetaCopies.addAll(regions);
                        }
                        for (RingStagingBelt.CopyRegion r : regions) {
                            for (int i = 0; i < r.size(); i++) {
                                dst[(int) r.dstOffset() + i] =
                                        activeSlab[0].get((int) r.srcOffset() + i);
                            }
                        }
                    }
                };

        try (RingStagingBelt belt =
                new RingStagingBelt(RingStagingBelt.DEFAULT_SLAB_BYTES, slabOps)) {
            ArenaPoolBackend stagingBackend =
                    new ArenaPoolBackend() {
                        @Override
                        public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {
                            dstMemory.put(poolHandles.get(pool), new byte[(int) byteSize]);
                        }

                        @Override
                        public void writePool(
                                ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {
                            belt.stage(poolHandles.get(pool), dstByteOffset, src);
                        }

                        @Override
                        public void destroyAll() {}
                    };

            VmaBufferFactory.ArenaCapacityConfig cfg =
                    new VmaBufferFactory.ArenaCapacityConfig(32_768, 4_096, 128, 128, 128);
            try (VmaRegionArena arena = new VmaRegionArena(stagingBackend, cfg)) {
                int total = 64;
                long[] keys = new long[total];
                int[] slots = new int[total];
                for (int i = 0; i < total; i++) {
                    var res =
                            arena.uploadSection(
                                    payload(i, 0, 0, 0, 1, ResidencyTier.L1_2M, 16, 1L));
                    assertNotNull(res);
                    keys[i] = ArenaTierKeys.packTieredKey(0, i, 0, 0, ResidencyTier.L1_2M);
                    slots[i] = res.sectionSlot();
                }
                belt.flush(1L);
                sectionMetaCopies.clear();

                // Retire 48 slots in deliberately scrambled (descending + interleaved) ownerSlot
                // order!
                long[] scrambledRetires = new long[48];
                int idx = 0;
                for (int i = 63; i >= 16; i -= 2) {
                    scrambledRetires[idx++] = keys[i];
                }
                for (int i = 62; i >= 16; i -= 2) {
                    scrambledRetires[idx++] = keys[i];
                }
                arena.drainDeferredFrees(10L); // advance currentFrameIndex to 10
                assertEquals(48, arena.retireNodes(scrambledRetires));
                assertEquals(48, arena.deferredFreePendingCount());

                // Drain N+3 quarantine at frame 13 and flush RingStagingBelt!
                assertEquals(48, arena.drainDeferredFrees(13L));
                belt.flush(13L);

                assertEquals(
                        0L,
                        belt.lastFlushedOverlapScanCount(),
                        "Ascending-ownerSlot sorted N+3 quarantine writes MUST trigger 0 RingStagingBelt carveOutOverlap scans");
                assertFalse(sectionMetaCopies.isEmpty());

                // Verify regions are strictly ascending in dstOffset
                long prevEnd = 0L;
                for (RingStagingBelt.CopyRegion r : sectionMetaCopies) {
                    assertTrue(
                            r.dstOffset() >= prevEnd,
                            "Quarantine SectionMeta CopyRegions must be strictly ascending: prevEnd="
                                    + prevEnd
                                    + ", r="
                                    + r);
                    prevEnd = r.dstOffset() + r.size();
                }

                // Verify destination SECTION_META bytes: 48 retired slots have FLAG_ACTIVE == 0, 16
                // survivors have FLAG_ACTIVE != 0
                ByteBuffer metaBuf =
                        ByteBuffer.wrap(dstMemory.get(sectionMetaHandle))
                                .order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < 16; i++) {
                    SectionMetaLayout.SectionMeta m =
                            SectionMetaLayout.readFrom(
                                    metaBuf, slots[i] * SectionMetaLayout.BYTE_SIZE);
                    assertTrue(
                            (m.lodAndFlags() & SectionMetaLayout.FLAG_ACTIVE) != 0,
                            "Surviving slot " + slots[i] + " must retain FLAG_ACTIVE");
                }
                for (int i = 16; i < 64; i++) {
                    SectionMetaLayout.SectionMeta m =
                            SectionMetaLayout.readFrom(
                                    metaBuf, slots[i] * SectionMetaLayout.BYTE_SIZE);
                    assertEquals(
                            0,
                            m.lodAndFlags() & SectionMetaLayout.FLAG_ACTIVE,
                            "Retired slot "
                                    + slots[i]
                                    + " must have FLAG_ACTIVE == 0 after N+3 drain");
                }
            }
        }
    }

    @Test
    @Tag("integration")
    void hideUnhideAndQuarantineSorterAndUnderRoofTraverseAllocateZeroBytes() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 4_096, 64)) {
            // Build solid L0_LIVE roof at sy=1 and coexisting L1_1M + SUPER parent
            arena.uploadSection(
                    SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(0, 1, 0), 1L, _ -> true, _ -> 0)
                            .voxelQuads(ByteBuffer.allocate(QuadData.BYTE_SIZE), 1)
                            .visibilityMask(SectionVisibilityBuilder.NONE_VISIBLE)
                            .residencyTier(ResidencyTier.L0_LIVE)
                            .build());
            arena.uploadSection(payload(0, 0, 0, 0, 0, ResidencyTier.L0_LIVE, 8, 1L));
            arena.uploadSection(payload(0, 0, 0, 0, 1, ResidencyTier.L1_1M, 8, 1L));
            arena.uploadSection(payload(0, 0, 0, 1, 2, ResidencyTier.SUPER, 8, 1L));

            // Also upload a solo dormant parent in its own 8x8 region (64,0,0) to prove
            // empty-bucket
            // hide/unhide recycles RegionBucket objects with strictly 0 B heap allocation.
            arena.uploadSection(payload(64, 0, 0, 1, 2, ResidencyTier.SUPER, 8, 1L));
            long parentKey = ArenaTierKeys.packTieredKey(1, 0, 0, 0, ResidencyTier.SUPER);
            long soloParentKey = ArenaTierKeys.packTieredKey(1, 64, 0, 0, ResidencyTier.SUPER);
            int[] sink = {0};

            // Warm bucket table & pool once before measuring 0 B allocations
            arena.hideNode(parentKey);
            arena.unhideNode(parentKey);
            arena.hideNode(soloParentKey);
            arena.unhideNode(soloParentKey);

            AllocationAssertions.assertZeroAllocations(
                    30_000,
                    2_000,
                    () -> {
                        if (arena.hideNode(parentKey)) {
                            sink[0]++;
                        }
                        if (arena.hideNode(parentKey)) {
                            sink[0]++;
                        }
                        if (arena.unhideNode(parentKey)) {
                            sink[0]++;
                        }
                        if (arena.unhideNode(parentKey)) {
                            sink[0]++;
                        }
                        if (arena.hideNode(soloParentKey)) {
                            sink[0]++;
                        }
                        if (arena.unhideNode(soloParentKey)) {
                            sink[0]++;
                        }
                    },
                    "VmaRegionArena.hideNode/unhideNode");

            int[] scrambled = new int[256];
            int[] template = new int[256];
            for (int i = 0; i < 256; i++) {
                template[i] = ((i * 73) ^ 0x5A) & 0xFF;
            }
            AllocationAssertions.assertZeroAllocations(
                    5_000,
                    1_000,
                    () -> {
                        System.arraycopy(template, 0, scrambled, 0, 256);
                        QuarantineMetaBatchSorter.sortAscending(scrambled, 256);
                        sink[0] += scrambled[0] + scrambled[255];
                    },
                    "QuarantineMetaBatchSorter.sortAscending(256)");

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] outSlots = new int[64];
            CameraView underRoofView = CameraView.of(8.0, 8.0, 8.0, allPassFrustumPlanes(), 8, 32);
            AllocationAssertions.assertZeroAllocations(
                    10_000,
                    500,
                    () -> sink[0] += traverser.traverse(arena, underRoofView, outSlots),
                    "SectionVisibilityTraverser.traverse(underRoofL1Suppression)");
        }
    }

    private static boolean contains(int[] arr, int count, int target) {
        for (int i = 0; i < count; i++) {
            if (arr[i] == target) {
                return true;
            }
        }
        return false;
    }
}
