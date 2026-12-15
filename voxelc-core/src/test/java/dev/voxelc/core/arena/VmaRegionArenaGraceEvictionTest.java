package dev.voxelc.core.arena;

import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VmaRegionArenaGraceEvictionTest {

    private static VmaRegionArena createArena(RecordingArenaPoolBackend backend) {
        return new VmaRegionArena(backend, 1024, 64);
    }

    private static void uploadDummySection(VmaRegionArena arena, SectionKey key, long frameIndex) {
        arena.uploadSection(SectionUploadPayload.builder(
                        key,
                        frameIndex,
                        _ -> true,
                        k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                .voxelQuads(ByteBuffer.allocate(0), 0)
                .generalQuads(ByteBuffer.allocate(0), 0)
                .build());
    }

    @Test
    void touchSectionSlotsRefreshesLastUsedFrameWithoutMutatingGpuPools() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = createArena(backend)) {
            SectionKey k0 = new SectionKey(0, 0, 0);
            SectionKey k1 = new SectionKey(1, 0, 0);
            uploadDummySection(arena, k0, 10L);
            uploadDummySection(arena, k1, 10L);

            int slot0 = arena.findSection(k0).orElseThrow().sectionSlot();
            long writesBefore = backend.writes().size();

            arena.touchSectionSlots(new int[]{slot0, 9999, -1}, 3, 50L);

            assertEquals(writesBefore, backend.writes().size(), "touchSectionSlots must not write GPU buffers");
            assertEquals(50L, arena.findSection(k0).orElseThrow().lastUsedFrame());
            assertEquals(10L, arena.findSection(k1).orElseThrow().lastUsedFrame());
        }
    }

    @Test
    void touchSectionSlotsStridedCoversAllSlotsAcrossStridePhases() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = createArena(backend)) {
            int[] slots = new int[8];
            for (int i = 0; i < slots.length; i++) {
                SectionKey k = new SectionKey(i, 0, 0);
                uploadDummySection(arena, k, 1L);
                slots[i] = arena.findSection(k).orElseThrow().sectionSlot();
            }
            for (int phase = 0; phase < 4; phase++) {
                arena.touchSectionSlotsStrided(slots, slots.length, 100L + phase, 4, phase);
            }
            for (int i = 0; i < slots.length; i++) {
                assertEquals(100L + (i & 3), arena.slotLastUsedFrame(slots[i]),
                        "Every slot must be refreshed within one 4-frame stride cycle");
            }
        }
    }

    @Test
    void evictOutOfRetentionWithGraceEnforcesTwoTierDistanceAndFloor() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = createArena(backend)) {
            SectionKey nearBehind = new SectionKey(2, 0, 0);    // dist 2
            SectionKey floorBehind = new SectionKey(5, 0, 0);   // dist 5
            SectionKey midBehind = new SectionKey(8, 0, 0);     // dist 8
            SectionKey midInFrustum = new SectionKey(0, 0, -8); // dist 8, in frustum
            SectionKey farInFrustum = new SectionKey(0, 0, -12);// dist 12 (> maxFrustum 10)

            uploadDummySection(arena, nearBehind, 0L);
            uploadDummySection(arena, floorBehind, 0L);
            uploadDummySection(arena, midBehind, 0L);
            uploadDummySection(arena, midInFrustum, 0L);
            uploadDummySection(arena, farInFrustum, 100L);

            // maxFrustum=10, outOfFrustumRetention=3, minRetentionFloor=6 => effectiveRetention=6, grace=60 frames
            // At frame 30 (< 60 grace): farInFrustum (>10) evicted immediately; midBehind (8) still within grace.
            int evictedAt30 = arena.evictOutOfRetentionWithGrace(
                    10, 3, 6, 30L, 60L,
                    k -> k.sz() < 0,
                    k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz()))
            );
            assertEquals(1, evictedAt30);
            assertFalse(arena.findSection(farInFrustum).isPresent());
            assertTrue(arena.findSection(midBehind).isPresent());

            // Refresh midBehind at frame 40; at frame 70 (70 - 40 = 30 < 60) it must still be kept.
            int midSlot = arena.findSection(midBehind).orElseThrow().sectionSlot();
            arena.touchSectionSlots(new int[]{midSlot}, 1, 40L);

            int evictedAt70 = arena.evictOutOfRetentionWithGrace(
                    10, 3, 6, 70L, 60L,
                    k -> k.sz() < 0,
                    k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz()))
            );
            assertEquals(0, evictedAt70);
            assertTrue(arena.findSection(midBehind).isPresent());

            // At frame 100 (100 - 40 = 60 >= 60): midBehind evicted, while nearBehind, floorBehind (<= floor 6),
            // and midInFrustum (in frustum) are all retained.
            int evictedAt100 = arena.evictOutOfRetentionWithGrace(
                    10, 3, 6, 100L, 60L,
                    k -> k.sz() < 0,
                    k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz()))
            );
            assertEquals(1, evictedAt100);
            assertFalse(arena.findSection(midBehind).isPresent());
            assertTrue(arena.findSection(nearBehind).isPresent());
            assertTrue(arena.findSection(floorBehind).isPresent());
            assertTrue(arena.findSection(midInFrustum).isPresent());
        }
    }

    @Test
    void evictOutOfRetentionWithGracePurgesStaleOutsideRdLod0WhilePreservingMacroHorizon() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = createArena(backend)) {
            SectionKey staleLod0Behind = new SectionKey(11, 0, 0);
            SectionKey staleLod0InFrustum = new SectionKey(0, 0, -11);
            SectionKey liveLod0Behind = new SectionKey(10, 0, 0);
            SectionKey macroLod1Behind = new SectionKey(12, 0, 0);

            uploadDummySection(arena, staleLod0Behind, 100L);
            uploadDummySection(arena, staleLod0InFrustum, 100L);
            uploadDummySection(arena, liveLod0Behind, 100L);
            arena.uploadSection(SectionUploadPayload.builder(
                            macroLod1Behind,
                            100L,
                            _ -> true,
                            k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                    .voxelQuads(ByteBuffer.allocate(0), 0)
                    .generalQuads(ByteBuffer.allocate(0), 0)
                    .lodLevel(1)
                    .build());

            int evicted = arena.evictOutOfRetentionWithGrace(
                    18, 18, 18, 10, 105L, 60L,
                    k -> k.sz() < 0,
                    k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())));
            assertEquals(1, evicted);
            assertFalse(arena.findSection(staleLod0Behind).isPresent());
            assertTrue(arena.findSection(staleLod0InFrustum).isPresent());
            assertTrue(arena.findSection(liveLod0Behind).isPresent());
            assertTrue(arena.findSection(macroLod1Behind).isPresent());
        }
    }

    @Test
    void superNodeSurvivesOriginColumnEvictionAndStraddlingHorizonRetention() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = createArena(backend)) {
            java.util.List<SectionKey> listenerEvictions = new java.util.ArrayList<>();
            arena.setEvictionListener(listenerEvictions::add);

            uploadDummySection(arena, new SectionKey(0, 0, 0), 10L);
            long originSuperKey = dev.voxelc.core.layout.PackedNodeKey.fromSection(4, 0, 0, 0);
            long straddlingSuperKey = dev.voxelc.core.layout.PackedNodeKey.fromSection(4, -24, 0, 0);
            long outsideSuperKey = dev.voxelc.core.layout.PackedNodeKey.fromSection(4, -40, 0, 0);
            arena.uploadSection(SectionUploadPayload.builder(
                            new SectionKey(0, 0, 0), 10L, _ -> true, _ -> 0)
                    .nodeShift(4).lodLevel(4)
                    .voxelQuads(ByteBuffer.allocate(0), 0).generalQuads(ByteBuffer.allocate(0), 0).build());
            arena.uploadSection(SectionUploadPayload.builder(
                            new SectionKey(-24, 0, 0), 10L, _ -> true, _ -> 9)
                    .nodeShift(4).lodLevel(4)
                    .voxelQuads(ByteBuffer.allocate(0), 0).generalQuads(ByteBuffer.allocate(0), 0).build());
            arena.uploadSection(SectionUploadPayload.builder(
                            new SectionKey(-40, 0, 0), 10L, _ -> true, _ -> 25)
                    .nodeShift(4).lodLevel(4)
                    .voxelQuads(ByteBuffer.allocate(0), 0).generalQuads(ByteBuffer.allocate(0), 0).build());

            // 1. evictChunkColumn(0, 0) must evict ONLY nodeShift==0 LOD 0, NEVER the LOD 4 super-node!
            int colEvicted = arena.evictChunkColumn(0, 0);
            assertEquals(1, colEvicted);
            assertFalse(arena.containsSection(0, 0, 0));
            assertTrue(arena.findNodeSlot(originSuperKey) >= 0,
                    "evictChunkColumn(0,0) must never evict a nodeShift=4 super-node sharing origin (0,0)");

            // 2. evictOutOfRetentionWithGrace(maxFrustum=15): [-24..-9] straddles within dist 9 <= 15 (keep!),
            //    while [-40..-25] nearest corner is 25 > 15 (evict!).
            listenerEvictions.clear();
            arena.evictOutOfRetentionWithGrace(
                    15, 15, 15, 10, 100L, 60L,
                    _ -> true,
                    k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())));
            assertTrue(arena.findNodeSlot(straddlingSuperKey) >= 0,
                    "Straddling LOD 4 super-node [-24..-9] (nearest dist 9 <= 15) must survive retention sweep");
            assertEquals(-1, arena.findNodeSlot(outsideSuperKey),
                    "Out-of-range LOD 4 super-node [-40..-25] (nearest dist 25 > 15) must be evicted");
            assertTrue(listenerEvictions.isEmpty(),
                    "Evicting nodeShift>0 super-nodes must not emit LOD 0 evictionListener callbacks");
        }
    }

    @Test
    void superNodeEvictionVersionIgnoresLod0ChurnAndRetentionPrunesDistantOpaqueEmptyMasks() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = createArena(backend)) {
            long v0 = arena.superNodeEvictionVersion();
            uploadDummySection(arena, new SectionKey(0, 4, 0), 1L);
            arena.evictSection(new SectionKey(0, 4, 0));
            assertEquals(v0, arena.superNodeEvictionVersion(),
                    "Pure LOD 0 uploads/evictions must NOT advance superNodeEvictionVersion");

            long superKey = dev.voxelc.core.layout.PackedNodeKey.fromSection(4, 0, 4, 0);
            arena.uploadSection(SectionUploadPayload.builder(new SectionKey(0, 4, 0), 2L, _ -> true, _ -> 0)
                    .nodeShift(4).lodLevel(4)
                    .voxelQuads(ByteBuffer.allocate(0), 0).generalQuads(ByteBuffer.allocate(0), 0).build());
            assertTrue(arena.evictNode(superKey));
            assertTrue(arena.superNodeEvictionVersion() > v0,
                    "Evicting a nodeShift>0 super-node must advance superNodeEvictionVersion");

            // Record distant solid underground opaque-empty masks (e.g. from flying 200 chunks away).
            for (int cx = 100; cx < 140; cx++) {
                arena.recordEmptySection(new SectionKey(cx, 0, 0), (short) 0);
            }
            arena.recordEmptySection(new SectionKey(1, 0, 0), (short) 0);
            assertEquals(41, arena.opaqueEmptyCount());

            arena.evictOutOfRetentionWithGrace(
                    32, 32, 32, 16, 100L, 60L,
                    _ -> true,
                    k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())));
            assertEquals(1, arena.opaqueEmptyCount(),
                    "Retention sweep must prune distant opaqueEmptyIndex entries so flight never leaks RAM/CPU");
        }
    }

    @Test
    void detailedEvictionListenerDistinguishesReasonsAndRetentionSweepAvoidsPressurePingPong() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = createArena(backend)) {
            java.util.List<VmaRegionArena.EvictionReason> reasons = new java.util.ArrayList<>();
            arena.setDetailedEvictionListener((sx, sy, sz, lod, reason) -> reasons.add(reason));

            dev.voxelc.core.streaming.WorldStreamingScheduler scheduler =
                    new dev.voxelc.core.streaming.WorldStreamingScheduler();
            // Camera starts near (20, 4, 0) so section is dispatched and uploaded at LOD 0.
            scheduler.updateCamera(20 * 16.0, 64.0, 0.0, 0.016, new float[]{256.0f, 512.0f, 1024.0f, 2048.0f});
            scheduler.onSectionDirty(20, 4, 0, dev.voxelc.core.streaming.WorldSectionResidencyTable.DIRTY_GEO);
            long[] keys = new long[4];
            byte[] lods = new byte[4];
            int[] flags = new int[4];
            long[] gens = new long[4];
            int polled = scheduler.pollNextBatch(4, keys, lods, flags, gens);
            assertEquals(1, polled);
            assertEquals(0, lods[0]);
            scheduler.onSectionUploadOutcome(20, 4, 0, (byte) 0, true, false);
            assertEquals(1, scheduler.residency().residentCount());

            // Camera moves to (0, 64, 0) while R0 is still wide enough to keep (20,4,0) STATE_RESIDENT,
            // yet evictOutOfRetentionWithGrace sweeps it because dist=20 > maxLod0Dist=16.
            scheduler.updateCamera(0.0, 64.0, 0.0, 0.016, new float[]{400.0f, 512.0f, 1024.0f, 2048.0f});
            uploadDummySection(arena, new SectionKey(20, 4, 0), 10L);
            int swept = arena.evictOutOfRetentionWithGrace(
                    64, 64, 64, 16, 100L, 60L,
                    _ -> false,
                    k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())));
            assertEquals(1, swept);
            assertEquals(java.util.List.of(VmaRegionArena.EvictionReason.RETENTION_SWEEP), reasons);

            // Non-pressure retention sweep must NOT flag STATE_PRESSURE_EVICTED (zero ping-pong readmit!).
            scheduler.onArenaSectionEvicted(20, 4, 0, false);
            assertEquals(0, scheduler.residency().pressureEvictedCount(),
                    "RETENTION_SWEEP must never enqueue STATE_PRESSURE_EVICTED ping-pong churn");
            assertEquals(0, scheduler.residency().dirtyCount());

            // Moving camera back within R0 must automatically re-dirty the section for LOD 0!
            scheduler.updateCamera(20 * 16.0, 64.0, 0.0, 0.016, new float[]{256.0f, 512.0f, 1024.0f, 2048.0f});
            assertTrue(scheduler.residency().dirtyCount() >= 1,
                    "Returning within R0 after RETENTION_SWEEP must re-promote section to LOD 0");
        }
    }
}
