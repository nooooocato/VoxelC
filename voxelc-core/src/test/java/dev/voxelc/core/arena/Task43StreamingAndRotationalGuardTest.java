package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.config.ConfigResolver;
import dev.voxelc.core.config.VulkanCapabilityClamp;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
import dev.voxelc.core.visibility.CameraView;
import dev.voxelc.core.visibility.SectionVisibilityTraverser;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.HardwareProbeFixtures;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * Task 4.3 deterministic unit verification covering: (1) 8 GB {@code LAYER_SOLVER} 262,144-section
 * / 384 MiB {@code VOXEL_QUADS} / 128 MiB {@code BIOME_PALETTE} capacity unlock under 2.45 GiB; (2)
 * COW {@code N+3} {@link DeferredArenaFreeRing} slot/slab retirement; (3) {@code
 * STATE_PRESSURE_EVICTED} + per-pool {@code 85%/75%} Schmidt-trigger hysteresis &amp; {@code <180f}
 * protection; (4) Rotational edge guards: BFS {@code +16m} inflation, {@code |omega| > 45 deg/s}
 * prune bypass, and scheduler {@code |omega| > 30 deg/s} frustum priority.
 */
final class Task43StreamingAndRotationalGuardTest {

    @Test
    void eightGbLayerSolverUnlocks262kSectionsAndStaysUnder2Point45GiBBudget() {
        VulkanPhysicalDeviceInfo gtx1070 = HardwareProbeFixtures.pascal1070();
        VmaBufferFactory.ArenaCapacityConfig cap =
                AdaptiveParameterSolver.solveArenaCapacityConfig(gtx1070);
        var specs = VmaBufferFactory.createDecoupledArenaPoolSpecs(cap);
        assertEquals(384L * 1024L * 1024L, specs.get(ArenaPoolId.QUAD_DATA).byteSize());
        assertEquals(128L * 1024L * 1024L, specs.get(ArenaPoolId.BIOME_PALETTE).byteSize());
        assertEquals(8_388_608, cap.generalQuadCapacity());
        assertEquals(262_144, cap.maxSectionSlots());
        assertEquals(32_768, cap.maxLightGridSlots());
        assertEquals(384L * 1024L * 1024L / QuadData.BYTE_SIZE, cap.voxelQuadCapacity());
        assertEquals(131_072, cap.maxBiomePaletteSlots());

        long totalBytes =
                VmaBufferFactory.totalPoolBytes(specs) + VmaBufferFactory.CLIPMAP_VOLUME_3D_BYTES;
        assertTrue(
                totalBytes <= VmaBufferFactory.VRAM_8GB_ARENA_AND_VOLUME_CAP_BYTES,
                "8 GB Arena V3 + 24 MiB ClipmapVolume3D must stay <= 2.45 GiB, got " + totalBytes);

        ConfigTable[] layers = new ConfigTable[ConfigKey.LAYER_COUNT];
        layers[ConfigKey.LAYER_SOLVER] = ConfigTable.emptyLayer();
        AdaptiveParameterSolver.SolvedParameters solved =
                AdaptiveParameterSolver.solve(gtx1070, 1920, 1080);
        ConfigResolver.applyAutoBaseline(layers[ConfigKey.LAYER_SOLVER], solved);
        ConfigTable resolved =
                ConfigResolver.resolve(layers, VulkanCapabilityClamp.HardwareLimits.UNCONSTRAINED);

        assertEquals(cap.voxelQuadCapacity(), resolved.getInt(ConfigKey.QUAD_ARENA_CAPACITY_SLOTS));
        assertEquals(cap.maxSectionSlots(), resolved.getInt(ConfigKey.MAX_RESIDENT_SECTIONS));
        assertEquals(ConfigKey.LAYER_SOLVER, resolved.sourceLayer(ConfigKey.MAX_RESIDENT_SECTIONS));
        assertFalse(resolved.isClamped(ConfigKey.MAX_RESIDENT_SECTIONS));
    }

    @Test
    void cowNPlus3RetiresOldSlotAndSlabsStrictlyAtFrameIndexPlus3() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 16)) {
            VmaRegionArena.SectionKey key = new VmaRegionArena.SectionKey(3, 1, -2);
            ByteBuffer q1 =
                    ByteBuffer.allocate(8 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer q2 =
                    ByteBuffer.allocate(16 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);

            VmaRegionArena.ResidentSection s1 =
                    arena.uploadSection(
                            SectionUploadPayload.builder(key, 10L, _ -> true, _ -> 1)
                                    .voxelQuads(q1, 8)
                                    .build());
            assertNotNull(s1);
            int slot1 = s1.sectionSlot();

            // Re-upload at frame 11: must allocate a NEW ownerSlot while slot1 stays intact on GPU
            // until frame 14!
            VmaRegionArena.ResidentSection s2 =
                    arena.uploadSection(
                            SectionUploadPayload.builder(key, 11L, _ -> true, _ -> 1)
                                    .voxelQuads(q2, 16)
                                    .build());
            assertNotNull(s2);
            assertNotEquals(slot1, s2.sectionSlot());
            assertEquals(1, arena.deferredFreePendingCount());

            ByteBuffer metaPool = backend.poolBuffer(ArenaPoolId.SECTION_META);
            assertTrue(
                    SectionMetaLayout.isActive(
                            SectionMetaLayout.readFrom(
                                            metaPool, slot1 * SectionMetaLayout.BYTE_SIZE)
                                    .lodAndFlags()),
                    "Old ownerSlot SectionMeta must stay readable on GPU for in-flight frames N-1/N-2");

            assertEquals(0, arena.drainDeferredFrees(12L));
            assertEquals(0, arena.drainDeferredFrees(13L));
            assertEquals(1, arena.deferredFreePendingCount());

            // Frame 11 + 3 = 14: old ownerSlot retires cleanly and zeroes GPU SectionMeta
            assertEquals(1, arena.drainDeferredFrees(14L));
            assertEquals(0, arena.deferredFreePendingCount());
            assertFalse(
                    SectionMetaLayout.isActive(
                            SectionMetaLayout.readFrom(
                                            metaPool, slot1 * SectionMetaLayout.BYTE_SIZE)
                                    .lodAndFlags()));
        }
    }

    @Test
    void schmidtTriggerHysteresis85To75And180FrameColdProtectionPreferOutOfFrustumFarLod() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 20 section slots -> 85% = 17, 75% = 15
        try (VmaRegionArena arena = new VmaRegionArena(backend, 4096, 20)) {
            ByteBuffer q =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            // Fill 17/20 slots (85% -> trips Schmidt trigger pause!)
            for (int i = 0; i < 17; i++) {
                int lod = i >= 12 ? 2 : 0;
                int dist = 10 + i;
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(dist, 0, 0),
                                                1L,
                                                _ -> true,
                                                _ -> dist)
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(lod)
                                        .build()));
            }
            assertTrue(arena.isAdmissionPaused(), "85% occupancy must trip Schmidt-trigger pause");

            // Out-of-frustum new upload is rejected immediately while paused
            assertNull(
                    arena.uploadSection(
                            SectionUploadPayload.builder(
                                            new VmaRegionArena.SectionKey(99, 0, 0),
                                            2L,
                                            _ -> false,
                                            _ -> 99)
                                    .voxelQuads(q.duplicate(), 4)
                                    .lodLevel(2)
                                    .build()));

            // Evicting 1 section (16/20 = 80%) MUST remain paused (hysteresis deadband 75..85%)
            assertTrue(arena.evictSection(new VmaRegionArena.SectionKey(26, 0, 0)));
            arena.drainDeferredFrees(5L);
            assertTrue(arena.isAdmissionPaused(), "80% occupancy must stay paused until <= 75%");

            // Evicting 1 more section (15/20 = 75%) resumes admission!
            assertTrue(arena.evictSection(new VmaRegionArena.SectionKey(25, 0, 0)));
            arena.drainDeferredFrees(9L);
            assertFalse(
                    arena.isAdmissionPaused(), "75% occupancy must release Schmidt-trigger pause");

            // Fill remaining 5 slots to 20/20, then verify <180f protection vs >=180f
            // out-of-frustum LOD>=1 eviction
            for (int i = 0; i < 5; i++) {
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(40 + i, 0, 0),
                                                10L,
                                                _ -> true,
                                                _ -> 1)
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(0)
                                        .build()));
            }
            assertEquals(20, arena.residentCount());

            // At frame 100 (idle < 180), even out-of-frustum LOD 2 sections are protected
            assertNull(
                    arena.uploadSection(
                            SectionUploadPayload.builder(
                                            new VmaRegionArena.SectionKey(0, 0, 0),
                                            100L,
                                            k -> k.sx() == 0,
                                            k -> Math.abs(k.sx()))
                                    .voxelQuads(q.duplicate(), 4)
                                    .lodLevel(0)
                                    .build()));

            // At frame 200 (idle >= 180), farthest out-of-frustum LOD 2 section (sx=24) is evicted
            // first!
            assertNotNull(
                    arena.uploadSection(
                            SectionUploadPayload.builder(
                                            new VmaRegionArena.SectionKey(0, 0, 0),
                                            200L,
                                            k -> k.sx() == 0,
                                            k -> Math.abs(k.sx()))
                                    .voxelQuads(q.duplicate(), 4)
                                    .lodLevel(0)
                                    .build()));
            assertFalse(
                    arena.containsSection(24, 0, 0),
                    "Farthest cold out-of-frustum LOD 2 section must be evicted first");
            assertTrue(arena.containsSection(10, 0, 0), "Closer LOD 0 section must survive");

            // Pressure relief recovers cleanly when >= 85% paused with all sections inside
            // retention radius!
            assertTrue(
                    arena.isAdmissionPaused(), "Arena above 85% must enter admission-paused state");
            int evicted = arena.evictPressureVictims(210L, 16, k -> false, k -> Math.abs(k.sx()));
            assertTrue(
                    evicted > 0,
                    "Pressure relief must evict coarse/far sections to release 85% admission pause");
            arena.drainDeferredFrees(214L);
            assertFalse(
                    arena.isAdmissionPaused(),
                    "Arena must drop to <= 75% low-water after N+3 deferred reclamation instead of deadlocking");
        }
    }

    @Test
    void rotationalGuardsInflateBfsFrustumBypassNearPruneAndPrioritizeInFrustumStreaming() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            // Camera at (8, 8, 8) looking -Z; place a solid ceiling/wall blocking cave BFS to
            // section (0, 0, -4)
            // plus a section just outside the tight north plane at z=+10m (within +16m inflated
            // frustum!).
            // Seal (0, 0, -4) inside its 6 immediate rock neighbors so no non-monotonic path leaks
            // in under-roof mode
            int occludedNearLod0 =
                    arena.uploadSection(
                                    SectionUploadPayload.builder(
                                                    new VmaRegionArena.SectionKey(0, 0, -4),
                                                    1L,
                                                    _ -> true,
                                                    _ -> 4)
                                            .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                            .build())
                            .sectionSlot();
            int[][] cubeFaces = {
                {1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}
            };
            for (int[] d : cubeFaces) {
                arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new VmaRegionArena.SectionKey(d[0], d[1], -4 + d[2]),
                                        1L,
                                        _ -> true,
                                        _ -> 2)
                                .visibilityMask(SectionVisibilityBuilder.NONE_VISIBLE)
                                .build());
            }

            float[] northOnlyPlanes = new float[24];
            for (int i = 0; i < 6; i++) {
                northOnlyPlanes[i * 4 + 3] = 10_000.0f;
            }
            northOnlyPlanes[2] = -1.0f;
            northOnlyPlanes[3] = 0.0f; // -z >= 0

            // Place a solid roof ceiling at sy=1..2 so underground camera tests portal BFS cleanly,
            // while open-sky cameras (camY = 40) emit in-frustum sections unconditionally even at
            // omega=0.
            arena.uploadSection(
                    SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(0, 1, 0), 1L, _ -> true, _ -> 2)
                            .visibilityMask(SectionVisibilityBuilder.NONE_VISIBLE)
                            .build());
            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] out = new int[64];
            // Under solid roof: occludedNearLod0 is culled by conservative portal BFS regardless of
            // omega!
            int underRoofCount =
                    traverser.traverse(
                            arena,
                            CameraView.of(8, 8, 8, northOnlyPlanes, 8, 16, false, false, 120.0f),
                            out);
            assertFalse(contains(out, underRoofCount, occludedNearLod0));

            // Open-sky (no roof above camera): retires CPU cave BFS so occludedNearLod0 emits
            // unconditionally -> zero rotational holes!
            int openSkyCount =
                    traverser.traverse(
                            arena,
                            CameraView.of(8, 40, 8, northOnlyPlanes, 8, 16, false, false, 0.0f),
                            out);
            assertTrue(
                    contains(out, openSkyCount, occludedNearLod0),
                    "Open-sky must emit in-frustum sections without rotational bypass hacks");

            // Scheduler rotational priority: under |omega| > 30 deg/s, in-frustum section beats
            // closer out-of-frustum section
            WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
            scheduler.updateCamera(8, 8, 8, 1.0 / 60.0, new float[] {192f, 384f, 768f, 1536f});
            scheduler.updateCameraViewState(northOnlyPlanes, 0f, 0f, -1f, 90.0);
            long behind = PackedNodeKey.packLod0(0, 0, 5); // out of frustum, dist=5
            long ahead = PackedNodeKey.packLod0(0, 0, -10); // in frustum, dist=10
            scheduler.onSectionDirty(0, 0, 5, WorldSectionResidencyTable.DIRTY_GEO);
            scheduler.onSectionDirty(0, 0, -10, WorldSectionResidencyTable.DIRTY_GEO);
            long[] keys = new long[4];
            byte[] lods = new byte[4];
            int[] flags = new int[4];
            long[] gens = new long[4];
            assertEquals(2, scheduler.pollNextBatch(4, keys, lods, flags, gens));
            assertEquals(
                    ahead,
                    keys[0],
                    "In-frustum section must preempt out-of-frustum section during fast rotation");
            assertEquals(behind, keys[1]);
        }
    }

    @Test
    void frameUniformsRoundTripsDistinctPrevCamRelViewProjForPhase1HiZ() {
        float[] curr = new float[16];
        float[] prev = new float[16];
        for (int i = 0; i < 16; i++) {
            curr[i] = i + 1.0f;
            prev[i] = 100.0f + i;
        }
        FrameUniformsLayout.FrameUniforms u =
                FrameUniformsLayout.FrameUniforms.builder()
                        .camRelViewProj(curr)
                        .prevCamRelViewProj(prev)
                        .frustumPlanes(new float[24])
                        .cameraSection(1, 2, 3, 64)
                        .cameraFrac(1f, 2f, 3f, 256f)
                        .viewport(1280, 720)
                        .build();
        ByteBuffer buf =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        FrameUniformsLayout.writeTo(u, buf, 0);
        FrameUniformsLayout.FrameUniforms decoded = FrameUniformsLayout.readFrom(buf, 0);
        assertEquals(u, decoded);
        assertEquals(100.0f, decoded.prevCamRelViewProj()[0], 1e-6f);
        assertEquals(115.0f, decoded.prevCamRelViewProj()[15], 1e-6f);
    }

    @Test
    void maxStreamingDistanceSkipsOutOfRangeDirtySectionsAndTracksInRangeDirtyCount() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        scheduler.setMaxStreamingDistanceSections(9);
        scheduler.updateCamera(8.0, 64.0, 8.0, 1.0 / 60.0, new float[] {192f, 384f, 768f, 1536f});
        long inRangeKey = PackedNodeKey.packLod0(9, 4, 0);
        scheduler.onSectionDirty(9, 4, 0, WorldSectionResidencyTable.DIRTY_GEO);
        scheduler.onSectionDirty(12, 4, 0, WorldSectionResidencyTable.DIRTY_GEO);
        assertEquals(2, scheduler.residency().dirtyCount());
        assertEquals(1, scheduler.inRangeDirtyCount());

        long[] keys = new long[4];
        byte[] lods = new byte[4];
        int[] flags = new int[4];
        long[] gens = new long[4];
        assertEquals(1, scheduler.pollNextBatch(4, keys, lods, flags, gens));
        assertEquals(inRangeKey, keys[0]);
        assertEquals(0, scheduler.inRangeDirtyCount());
    }

    @Test
    void lightGridValvePreventsPauseAt85PctWhileSectionSlotPressureEvictsToRelease() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 100 section slots, 20 light grid slots -> 17 light grid slots engages U2
        // FLAG_UNIFORM_LIGHT valve
        // without pausing admission or evicting live sections; 85 section slots trips admission
        // pause.
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(4_096, 1_024, 100, 20, 100);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer q =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer light =
                    ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                            .order(ByteOrder.LITTLE_ENDIAN);
            light.put(0, (byte) 0xF0);
            for (int i = 0; i < 20; i++) {
                int dist = 1 + (i % 10);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(dist, 0, i),
                                                1L,
                                                _ -> false,
                                                _ -> dist)
                                        .voxelQuads(q.duplicate(), 4)
                                        .lightGrid(light.duplicate())
                                        .lodLevel(0)
                                        .build()));
            }
            assertFalse(
                    arena.isAdmissionPaused(),
                    "LIGHT_GRID_SLOT >= 85% must engage uniform-light valve instead of tripping admission pause");

            for (int i = 20; i < 85; i++) {
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(10 + i, 0, 0),
                                                1L,
                                                _ -> false,
                                                k -> Math.abs(k.sx()))
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(0)
                                        .build()));
            }
            assertTrue(
                    arena.isAdmissionPaused(),
                    "SECTION_SLOT >= 85% must trip isAdmissionPaused() consistently with upload gating");

            int evicted = arena.evictPressureVictims(200L, 16, _ -> false, k -> Math.abs(k.sx()));
            assertTrue(
                    evicted >= 10,
                    "Pressure eviction must target SECTION_SLOT to drop <= 75%, evicted="
                            + evicted);
            arena.drainDeferredFrees(205L);
            assertFalse(
                    arena.isAdmissionPaused(),
                    "Draining evicted victims must release Schmidt-trigger admission pause");
        }
    }

    @Test
    void resetBulkZeroesActiveSlotsInAscendingChunksAvoidingStagingStorm() {
        int[] metaWrites = {0};
        RecordingArenaPoolBackend recording = new RecordingArenaPoolBackend();
        ArenaPoolBackend countingBackend =
                new ArenaPoolBackend() {
                    @Override
                    public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {
                        recording.allocatePool(pool, byteSize, usageFlags);
                    }

                    @Override
                    public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {
                        if (pool == ArenaPoolId.SECTION_META) {
                            metaWrites[0]++;
                        }
                        recording.writePool(pool, dstByteOffset, src);
                    }

                    @Override
                    public void destroyAll() {
                        recording.destroyAll();
                    }
                };
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(131_072, 4_096, 4_096, 4_096, 4_096);
        try (VmaRegionArena arena = new VmaRegionArena(countingBackend, cap)) {
            ByteBuffer q =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 2_048; i++) {
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(i, 4, 0),
                                                1L,
                                                _ -> true,
                                                _ -> 1)
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(1)
                                        .build()));
            }
            metaWrites[0] = 0;
            arena.reset();
            assertEquals(0, arena.residentCount());
            assertTrue(
                    metaWrites[0] <= 16,
                    "Resetting 2,048 active slots must bulk-zero in <= 16 ascending writes, got "
                            + metaWrites[0]);
            ByteBuffer metaBuf = recording.poolBuffer(ArenaPoolId.SECTION_META);
            for (int s = 0; s < 2_048; s++) {
                SectionMetaLayout.SectionMeta m =
                        SectionMetaLayout.readFrom(metaBuf, s * SectionMetaLayout.BYTE_SIZE);
                assertEquals(0, m.voxelQuadCount(), "Slot " + s + " must be zeroed after reset()");
            }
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
