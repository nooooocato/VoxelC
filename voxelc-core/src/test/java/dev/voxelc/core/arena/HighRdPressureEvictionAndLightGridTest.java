package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * TDD regression tests for high-render-distance subchunk disappearance bugs:
 *
 * <ol>
 *   <li>{@code LIGHT_GRID_SLOT} pressure eviction with {@code deficit > 128} must progressively
 *       drain out-of-frustum {@code LOD 0} victims without deadlocking or ever evicting in-frustum
 *       {@code LOD 0}.
 *   <li>Partial out-of-frustum availability ({@code eligible < deficit}) must still make progress
 *       and never drop frustum protection to evict visible in-frustum {@code LOD 0} subchunks.
 *   <li>Uniform-light {@code LOD 0} sections must skip allocating a 5,832 B {@code LightGrid} slot
 *       losslessly (and {@code updateSectionLighting} must allocate one on demand if lighting turns
 *       non-uniform).
 *   <li>Predicate-filtered {@code readmitPressureEvicted} must restore in-frustum sections first.
 * </ol>
 */
final class HighRdPressureEvictionAndLightGridTest {

    private static ByteBuffer nonUniformLightGrid() {
        ByteBuffer buf =
                ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);
        buf.put(0, (byte) 0xF0);
        buf.put(1, (byte) 0x0A);
        return buf;
    }

    @Test
    void
            lightGridPressureEvictionDrainsProgressivelyBeyond128DeficitWithoutEvictingInFrustumLod0() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 2000 section slots, 1600 biome palette slots -> 85% = 1360, 75% = 1200 -> deficit >= 160
        // (> 128 batch cap!)
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(131_072, 16_384, 2_000, 1_600, 1_600);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer q =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer biome =
                    ByteBuffer.allocate(SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION)
                            .order(ByteOrder.LITTLE_ENDIAN);

            // 400 in-frustum LOD 0 sections (sz <= 0)
            for (int i = 0; i < 400; i++) {
                int sx = i % 20;
                int sz = -(i / 20);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(sx, 0, sz),
                                                1L,
                                                k -> k.sz() <= 0,
                                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                                        .voxelQuads(q.duplicate(), 4)
                                        .biomePalette(biome.duplicate())
                                        .lodLevel(0)
                                        .build()));
            }
            // 960 out-of-frustum LOD 0 sections (sz > 0) -> total 1360 / 1600 = 85.0%
            for (int i = 0; i < 960; i++) {
                int sx = i % 32;
                int sz = 1 + (i / 32);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(sx, 0, sz),
                                                1L,
                                                k -> k.sz() <= 0,
                                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                                        .voxelQuads(q.duplicate(), 4)
                                        .biomePalette(biome.duplicate())
                                        .lodLevel(0)
                                        .build()));
            }
            assertTrue(
                    arena.isAdmissionPaused(),
                    "1360/1600 BIOME_PALETTE slots must trip 85% admission pause");

            long frame = 20L;
            int totalEvicted = 0;
            for (int cycle = 0; cycle < 10 && arena.isAdmissionPaused(); cycle++) {
                int evicted =
                        arena.evictPressureVictims(
                                frame,
                                64,
                                k -> k.sz() <= 0,
                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())));
                assertTrue(
                        evicted > 0,
                        "Cycle " + cycle + " must progressively evict out-of-frustum victims");
                totalEvicted += evicted;
                frame += 4L;
                arena.drainDeferredFrees(frame);
            }

            assertFalse(
                    arena.isAdmissionPaused(),
                    "Progressive N+3 eviction must drop LightGrid <= 75% (totalEvicted="
                            + totalEvicted
                            + ")");
            for (int i = 0; i < 400; i++) {
                int sx = i % 20;
                int sz = -(i / 20);
                assertTrue(
                        arena.containsSection(sx, 0, sz),
                        "In-frustum LOD 0 section ("
                                + sx
                                + ",0,"
                                + sz
                                + ") must NEVER be evicted under pressure");
            }
        }
    }

    @Test
    void partialOutOfFrustumAvailabilityStillMakesProgressAndProtectsInFrustumLod0() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 1600 biome palette slots: 85% = 1360, 75% = 1200 -> deficit = 160
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(131_072, 16_384, 2_000, 1_600, 1_600);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer q =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer biome =
                    ByteBuffer.allocate(SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION)
                            .order(ByteOrder.LITTLE_ENDIAN);

            // 1280 in-frustum LOD 0 sections (sz <= 0)
            for (int i = 0; i < 1280; i++) {
                int sx = i % 40;
                int sz = -(i / 40);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(sx, 0, sz),
                                                1L,
                                                k -> k.sz() <= 0,
                                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                                        .voxelQuads(q.duplicate(), 4)
                                        .biomePalette(biome.duplicate())
                                        .lodLevel(0)
                                        .build()));
            }
            // Only 80 out-of-frustum LOD 0 sections (< deficit 160!) -> total 1360/1600 = 85.0%
            for (int i = 0; i < 80; i++) {
                int sx = i % 10;
                int sz = 1 + (i / 10);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(sx, 0, sz),
                                                1L,
                                                k -> k.sz() <= 0,
                                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                                        .voxelQuads(q.duplicate(), 4)
                                        .biomePalette(biome.duplicate())
                                        .lodLevel(0)
                                        .build()));
            }
            assertTrue(arena.isAdmissionPaused());

            // Evict across 4 cycles: all 80 out-of-frustum sections should be evicted, ZERO
            // in-frustum LOD 0!
            long frame = 20L;
            int totalEvicted = 0;
            for (int cycle = 0; cycle < 4; cycle++) {
                int evicted =
                        arena.evictPressureVictims(
                                frame,
                                64,
                                k -> k.sz() <= 0,
                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())));
                totalEvicted += evicted;
                frame += 4L;
                arena.drainDeferredFrees(frame);
            }
            assertEquals(
                    80,
                    totalEvicted,
                    "Must evict all 80 available out-of-frustum victims and stop");
            for (int i = 0; i < 1280; i++) {
                int sx = i % 40;
                int sz = -(i / 40);
                assertTrue(
                        arena.containsSection(sx, 0, sz),
                        "Visible in-frustum LOD 0 section ("
                                + sx
                                + ",0,"
                                + sz
                                + ") must never be evicted");
            }
        }
    }

    @Test
    void uniformLightLod0SkipsLightGridSlotAndAllocatesOnDemandWhenLightingTurnsNonUniform() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // Only 4 LightGrid slots total, 32 section slots
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(16_384, 4_096, 32, 4, 32);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer q =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer uniformBuf =
                    ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                            .order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION; i++) {
                uniformBuf.put(i, (byte) 0xF0);
            }
            SectionMetaLayout.Stream0LayoutHints uniformHints =
                    SectionMetaLayout.Stream0LayoutHints.of(
                            new int[] {4, 4, 4, 4, 4, 4},
                            new SectionMetaLayout.LightUniformity(true, 0xF0));

            // Upload 20 uniform-light LOD 0 sections — must consume ZERO LightGrid slots!
            for (int i = 0; i < 20; i++) {
                final int dist = i;
                var key = new VmaRegionArena.SectionKey(i, 4, 0);
                var res =
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 1L, _ -> true, _ -> dist)
                                        .voxelQuads(q.duplicate(), 4)
                                        .lightGrid(uniformBuf.duplicate())
                                        .stream0Hints(uniformHints)
                                        .lodLevel(0)
                                        .build());
                assertNotNull(
                        res,
                        "Uniform-light LOD 0 upload #"
                                + i
                                + " must not exhaust 4-slot LightGrid pool");
                SectionMetaLayout.SectionMeta meta = arena.sectionMetaAtSlot(res.sectionSlot());
                assertEquals(
                        0xFFFFFFFF,
                        meta.lightGridSlot(),
                        "Uniform-light LOD 0 must skip LightGrid slot");
                assertTrue((meta.lodAndFlags() & SectionMetaLayout.FLAG_UNIFORM_LIGHT) != 0);
                assertEquals(
                        15,
                        SectionMetaLayout.unpackUniformSkyLight(meta.uniformLightAndReserved()));
            }
            assertFalse(
                    arena.isAdmissionPaused(),
                    "Uniform-light LOD 0 uploads must keep LightGrid pressure at 0%");

            // Now lighting in section (0, 4, 0) turns non-uniform (torch placed):
            // updateSectionLighting allocates slot!
            var torchKey = new VmaRegionArena.SectionKey(0, 4, 0);
            assertTrue(
                    arena.updateSectionLighting(
                            torchKey,
                            nonUniformLightGrid(),
                            new SectionMetaLayout.LightUniformity(false, 0),
                            10L));
            int slot = arena.findSectionSlot(0, 4, 0);
            SectionMetaLayout.SectionMeta updated = arena.sectionMetaAtSlot(slot);
            assertNotEquals(
                    0xFFFFFFFF,
                    updated.lightGridSlot(),
                    "Non-uniform updateSectionLighting must allocate a LightGrid slot on demand");
            assertEquals(0, updated.lodAndFlags() & SectionMetaLayout.FLAG_UNIFORM_LIGHT);
        }
    }

    @Test
    void predicateReadmitPressureEvictedRestoresInFrustumSectionsBeforeOutOfFrustum() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable residency = scheduler.residency();

        // Mark 50 out-of-frustum (sz > 0) and 5 in-frustum (sz <= 0) sections as PRESSURE_EVICTED
        for (int i = 1; i <= 50; i++) {
            long key = PackedNodeKey.packLod0(i, 4, 10);
            scheduler.onSectionDirty(i, 4, 10, WorldSectionResidencyTable.DIRTY_GEO);
            residency.markInFlight(key, (byte) 0);
            residency.markUploadOutcome(key, (byte) 0, false, false);
        }
        for (int i = 0; i < 5; i++) {
            long key = PackedNodeKey.packLod0(i, 4, -5);
            scheduler.onSectionDirty(i, 4, -5, WorldSectionResidencyTable.DIRTY_GEO);
            residency.markInFlight(key, (byte) 0);
            residency.markUploadOutcome(key, (byte) 0, false, false);
        }
        assertEquals(55, residency.pressureEvictedCount());

        int readmitted =
                scheduler.readmitPressureEvicted(key -> PackedNodeKey.originSectionZ(key) <= 0, 16);
        assertEquals(
                5, readmitted, "Must readmit strictly the 5 in-frustum pressure-evicted sections");
        assertEquals(50, residency.pressureEvictedCount());
        for (int i = 0; i < 5; i++) {
            assertEquals(
                    WorldSectionResidencyTable.STATE_DIRTY,
                    residency.stateOf(PackedNodeKey.packLod0(i, 4, -5)));
        }
        for (int i = 1; i <= 50; i++) {
            assertEquals(
                    WorldSectionResidencyTable.STATE_PRESSURE_EVICTED,
                    residency.stateOf(PackedNodeKey.packLod0(i, 4, 10)));
        }
    }

    @Test
    void fragmentedBuddyAllocationEvictsFullNeededSlabInsteadOfClampingDeficitToOne() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 4096 general quads (minSlab=64 -> 64 leaves), 128 sections so only generalQuads is
        // saturated
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(16_384, 4_096, 128, 128, 128);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer vq =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer gqSmall = ByteBuffer.allocate(64 * 80).order(ByteOrder.LITTLE_ENDIAN);
            // Alternate out-of-frustum cold sections at leaves 0..63 so generalQuads is 50% full
            // yet fragmented:
            // upload 64 sections of 64 general quads each (100%), then evict every odd leaf -> 50%
            // free, max buddy = 64!
            for (int i = 0; i < 64; i++) {
                var key = new VmaRegionArena.SectionKey(10 + i, 4, 10);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 1L, _ -> true, k -> k.sx())
                                        .voxelQuads(vq.duplicate(), 4)
                                        .generalQuads(gqSmall.duplicate(), 64)
                                        .lodLevel(0)
                                        .build()));
            }
            for (int i = 1; i < 64; i += 2) {
                assertTrue(arena.evictSection(new VmaRegionArena.SectionKey(10 + i, 4, 10)));
            }
            arena.drainDeferredFrees(10L);

            // Now 2048 general quads are free, yet largest contiguous block is only 64!
            // Uploading a 256-quad section at frame 250 (>= 180f idle) must evict >= 256 quads to
            // coalesce.
            ByteBuffer gqMedium = ByteBuffer.allocate(256 * 80).order(ByteOrder.LITTLE_ENDIAN);
            var incoming = new VmaRegionArena.SectionKey(0, 4, 0);
            assertNotNull(
                    arena.uploadSection(
                            SectionUploadPayload.builder(
                                            incoming, 250L, k -> k.sx() == 0, k -> k.sx())
                                    .voxelQuads(vq.duplicate(), 4)
                                    .generalQuads(gqMedium, 256)
                                    .lodLevel(0)
                                    .build()),
                    "Fragmented pool with plenty of free slots must evict >= neededSlab instead of clamping deficit=1");
        }
    }

    @Test
    void pressureEvictionShedsInFrustumHorizonBeforeEvictingOutOfFrustumLod0() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 100 section slots -> 85% = 85, 75% = 75 -> deficit = 10
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(131_072, 16_384, 100, 100, 100);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer q =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            // 70 out-of-frustum LOD 0 sections (sz > 0)
            for (int i = 0; i < 70; i++) {
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(
                                                        i % 10, 0, 1 + i / 10),
                                                1L,
                                                k -> k.sz() <= 0,
                                                k -> k.sz())
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(0)
                                        .build()));
            }
            // 15 in-frustum LOD 2 horizon sections (sz <= 0) -> total 85/100 = 85% paused
            for (int i = 0; i < 15; i++) {
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(i, 0, -20),
                                                1L,
                                                k -> k.sz() <= 0,
                                                _ -> 20)
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(2)
                                        .build()));
            }
            assertTrue(arena.isAdmissionPaused());
            int evicted =
                    arena.evictPressureVictims(200L, 64, k -> k.sz() <= 0, k -> Math.abs(k.sz()));
            assertEquals(10, evicted);
            arena.drainDeferredFrees(204L);
            assertFalse(arena.isAdmissionPaused());
            // Every out-of-frustum LOD 0 section must survive because in-frustum LOD 2 horizon
            // covered the deficit!
            for (int i = 0; i < 70; i++) {
                assertTrue(
                        arena.containsSection(i % 10, 0, 1 + i / 10),
                        "Out-of-frustum LOD 0 must survive while coarse LOD >= 1 horizon is available to shed");
            }
        }
    }

    @Test
    void buddyBlockEvictionFallbackCoalescesFragmentedQuadPool() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 8192 general quads (minSlab=64 -> 128 leaves, 16 blocks of 512 quads), plenty of section
        // slots
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(32_768, 8_192, 256, 256, 256);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer vq =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer gqLeaf = ByteBuffer.allocate(64 * 80).order(ByteOrder.LITTLE_ENDIAN);
            // Fill every 64-quad leaf: block 0 (leaves 0..7) is 100% cold at dist=20; blocks 1..15
            // each have
            // 1 hot leaf (inBlock==0, frame=240) plus cold leaves at dist=200-inBlock so scattered
            // clock scans
            // pick higher-dist leaves in blocks 1..15 first without coalescing any 512-quad buddy
            // block.
            for (int i = 0; i < 128; i++) {
                int block = i / 8;
                int inBlock = i % 8;
                boolean hot = block >= 1 && inBlock == 0;
                long frame = hot ? 240L : 1L;
                int dist = (block >= 1) ? (200 - inBlock) : 20;
                var key = new VmaRegionArena.SectionKey(10 + i, 4, dist);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, frame, _ -> true, k -> k.sz())
                                        .voxelQuads(vq.duplicate(), 4)
                                        .generalQuads(gqLeaf.duplicate(), 64)
                                        .lodLevel(0)
                                        .build()));
            }
            // Free 34 leaves across blocks 1..15 (<= 75% util -> admission unpaused; max contiguous
            // free = 128 quads)
            for (int blk = 1; blk < 16; blk++) {
                assertTrue(
                        arena.evictSection(
                                new VmaRegionArena.SectionKey(10 + blk * 8 + 6, 4, 200 - 6)));
                assertTrue(
                        arena.evictSection(
                                new VmaRegionArena.SectionKey(10 + blk * 8 + 7, 4, 200 - 7)));
                if (blk <= 4) {
                    assertTrue(
                            arena.evictSection(
                                    new VmaRegionArena.SectionKey(10 + blk * 8 + 5, 4, 200 - 5)));
                }
            }
            arena.drainDeferredFrees(245L);
            assertFalse(arena.isAdmissionPaused());

            ByteBuffer gq512 = ByteBuffer.allocate(512 * 80).order(ByteOrder.LITTLE_ENDIAN);
            var incoming = new VmaRegionArena.SectionKey(0, 4, 0);
            assertNotNull(
                    arena.uploadSection(
                            SectionUploadPayload.builder(
                                            incoming, 250L, k -> k.sx() == 0, k -> k.sx())
                                    .voxelQuads(vq.duplicate(), 4)
                                    .generalQuads(gq512, 512)
                                    .lodLevel(0)
                                    .build()),
                    "Buddy-aligned eviction fallback must coalesce clean 512-quad block when scattered eviction leaves fragmentation");
        }
    }

    @Test
    void clockEvictionShedsFarPerimeterBeforeOlderNearColumns() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 100 section slots -> 85% = 85 -> deficit = 10
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(131_072, 16_384, 100, 100, 100);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer q =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            // Upload 20 near LOD 0 sections (dist=7, older frame=1) first
            for (int i = 0; i < 20; i++) {
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(i, 0, 7),
                                                1L,
                                                _ -> false,
                                                k -> Math.abs(k.sz()))
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(0)
                                        .build()));
            }
            // Upload 65 far perimeter LOD 0 sections (dist=32, newer frame=50) -> 85/100 triggers
            // 85% pause
            for (int i = 0; i < 65; i++) {
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                new VmaRegionArena.SectionKey(i, 0, 32),
                                                50L,
                                                _ -> false,
                                                k -> Math.abs(k.sz()))
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(0)
                                        .build()));
            }
            assertTrue(arena.isAdmissionPaused());
            int evicted = arena.evictPressureVictims(260L, 64, _ -> false, k -> Math.abs(k.sz()));
            assertTrue(evicted >= 10);
            arena.drainDeferredFrees(264L);
            for (int i = 0; i < 20; i++) {
                assertTrue(
                        arena.containsSection(i, 0, 7),
                        "Near cheb=7 column must NEVER be evicted while cheb=32 perimeter exists");
            }
        }
    }

    @Test
    void buddyBlockEvictionFallbackYieldsHotInFrustumHorizonForIncomingLod0() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 8192 general quads (minSlab=64 -> 128 leaves, 16 blocks of 512 quads)
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(32_768, 8_192, 256, 256, 256);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer vq =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer gqLeaf = ByteBuffer.allocate(64 * 80).order(ByteOrder.LITTLE_ENDIAN);
            // Every 512-quad block holds 1 hot LOD 0 (blocks 1..15) OR 1 hot in-frustum LOD 2
            // horizon (block 0)
            // plus cold/out-of-frustum leaves, so Pass 1 finds zero clean 512-quad blocks while
            // Pass 2 yields block 0.
            for (int i = 0; i < 128; i++) {
                int block = i / 8;
                int inBlock = i % 8;
                boolean hotLeaf = inBlock == 0;
                int lod = (block == 0 && hotLeaf) ? 2 : 0;
                long frame = hotLeaf ? 245L : 1L;
                var key = new VmaRegionArena.SectionKey(10 + i, 4, 20 + block);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, frame, _ -> true, _ -> 0)
                                        .voxelQuads(vq.duplicate(), 4)
                                        .generalQuads(gqLeaf.duplicate(), 64)
                                        .lodLevel(lod)
                                        .build()));
            }
            for (int blk = 1; blk < 16; blk++) {
                assertTrue(
                        arena.evictSection(
                                new VmaRegionArena.SectionKey(10 + blk * 8 + 6, 4, 20 + blk)));
                assertTrue(
                        arena.evictSection(
                                new VmaRegionArena.SectionKey(10 + blk * 8 + 7, 4, 20 + blk)));
                if (blk <= 4) {
                    assertTrue(
                            arena.evictSection(
                                    new VmaRegionArena.SectionKey(10 + blk * 8 + 5, 4, 20 + blk)));
                }
            }
            arena.drainDeferredFrees(249L);
            assertFalse(arena.isAdmissionPaused());

            ByteBuffer gq512 = ByteBuffer.allocate(512 * 80).order(ByteOrder.LITTLE_ENDIAN);
            var incoming = new VmaRegionArena.SectionKey(0, 4, 0);
            assertNotNull(
                    arena.uploadSection(
                            SectionUploadPayload.builder(
                                            incoming,
                                            252L,
                                            k -> k.sx() == 0 || ((k.sx() - 10) % 8 == 0),
                                            k -> k.sx())
                                    .voxelQuads(vq.duplicate(), 4)
                                    .generalQuads(gq512, 512)
                                    .lodLevel(0)
                                    .build()),
                    "Visible incoming LOD 0 section must coalesce a 512-quad block whose hot/in-frustum blocker is coarse LOD >= 1 horizon");
            for (int blk = 1; blk < 16; blk++) {
                assertTrue(
                        arena.containsSection(10 + blk * 8, 4, 20 + blk),
                        "Hot LOD 0 sections in blocks 1..15 must remain protected");
            }
        }
    }

    @Test
    void buddyBlockEvictionPass3YieldsOldestOutOfFrustumLod0BlockWhenNo180fColdBlockExists() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 16384 general quads (minSlab=64 -> 256 leaves -> 16 blocks of 1024 quads, >= 4*minSlab
        // large slab test)
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(32_768, 16_384, 512, 512, 512);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer vq =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer gqLeaf = ByteBuffer.allocate(64 * 80).order(ByteOrder.LITTLE_ENDIAN);
            // Pack all 16 blocks (1024-quad aligned) with recent (<180f) LOD 0 leaves:
            // blocks 0..14 have one in-frustum leaf (inBlock == 0); block 15 is 100% out-of-frustum
            // but <180f old.
            for (int i = 0; i < 256; i++) {
                int block = i / 16;
                int inBlock = i % 16;
                long frame = (block == 15) ? 100L : 200L;
                var key = new VmaRegionArena.SectionKey(10 + i, 4, 20 + block);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, frame, _ -> true, _ -> 0)
                                        .voxelQuads(vq.duplicate(), 4)
                                        .generalQuads(gqLeaf.duplicate(), 64)
                                        .lodLevel(0)
                                        .build()));
            }
            for (int blk = 0; blk < 16; blk++) {
                for (int k = 12; k < 16; k++) {
                    assertTrue(
                            arena.evictSection(
                                    new VmaRegionArena.SectionKey(10 + blk * 16 + k, 4, 20 + blk)));
                }
            }
            arena.drainDeferredFrees(204L);
            assertFalse(arena.isAdmissionPaused());

            // Incoming large 1024-quad visible LOD 0 at frame 210 (all blocks < 180f old) must
            // coalesce block 15
            // via Pass 3 while leaving every in-frustum block 0..14 intact!
            ByteBuffer gq1024 = ByteBuffer.allocate(1024 * 80).order(ByteOrder.LITTLE_ENDIAN);
            var incoming = new VmaRegionArena.SectionKey(0, 4, 0);
            assertNotNull(
                    arena.uploadSection(
                            SectionUploadPayload.builder(
                                            incoming,
                                            210L,
                                            k ->
                                                    k.sx() == 0
                                                            || (k.sz() < 35
                                                                    && ((k.sx() - 10) % 16 == 0)),
                                            k -> k.sx())
                                    .voxelQuads(vq.duplicate(), 4)
                                    .generalQuads(gq1024, 1024)
                                    .lodLevel(0)
                                    .build()),
                    "Visible large LOD 0 upload must coalesce the oldest 100% out-of-frustum buddy block when teleport churn blocks 180f Pass 1/2");
            for (int blk = 0; blk < 15; blk++) {
                assertTrue(
                        arena.containsSection(10 + blk * 16, 4, 20 + blk),
                        "In-frustum LOD 0 leaf in block "
                                + blk
                                + " must never be evicted by Pass 3");
            }
        }
    }

    @Test
    void evictPressureVictimsClearsPauseDeadlockWhenOnlyInFrustumLod0RemainsBelowHighWater() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 100 general slabs (minSlab=64 -> 6400 general quads): 82 in-frustum + 6 out-of-frustum =
        // 88% (>85%).
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(16_384, 6_400, 256, 256, 256);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer vq =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer gq = ByteBuffer.allocate(64 * 80).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 82; i++) {
                var key = new VmaRegionArena.SectionKey(i, 4, 0); // in-frustum
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 10L, _ -> true, _ -> 8)
                                        .voxelQuads(vq.duplicate(), 4)
                                        .generalQuads(gq.duplicate(), 64)
                                        .lodLevel(0)
                                        .build()));
            }
            for (int i = 0; i < 6; i++) {
                var key = new VmaRegionArena.SectionKey(i, 4, 10); // out-of-frustum
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 10L, _ -> true, _ -> 20)
                                        .voxelQuads(vq.duplicate(), 4)
                                        .generalQuads(gq.duplicate(), 64)
                                        .lodLevel(0)
                                        .build()));
            }
            assertTrue(
                    arena.isAdmissionPaused(), "88% GENERAL_QUADS must trip 85% admission pause");

            // Cycle 1: evicts all 6 out-of-frustum sections, dropping utilization to 82% (< 85%, >
            // 75%).
            int evicted =
                    arena.evictPressureVictims(200L, 64, k -> k.sz() == 0, k -> Math.abs(k.sz()));
            assertEquals(6, evicted, "Must evict all 6 out-of-frustum sections");
            arena.drainDeferredFrees(204L);

            // Cycle 2: 0 out-of-frustum victims remain and util=82% (<85%) -> must release pause
            // latch instead of deadlocking!
            int evicted2 =
                    arena.evictPressureVictims(205L, 64, k -> k.sz() == 0, k -> Math.abs(k.sz()));
            assertEquals(0, evicted2, "Must not evict near in-frustum LOD 0 sections below 85%");
            assertFalse(
                    arena.isAdmissionPaused(),
                    "Pause latch must clear once all out-of-frustum victims are drained and util < 85%");
            assertEquals(
                    82,
                    arena.residentCount(),
                    "All 82 in-frustum LOD 0 sections must remain intact");
        }
    }

    @Test
    void evictPressureVictimsSubtractsPendingDeferredUnitsInsteadOfBlackout() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 100 section slots: 85% = 85, 75% = 75 -> raw deficit = 10 (85 - 75).
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(16_384, 4_096, 100, 100, 100);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer q =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 85; i++) {
                var key = new VmaRegionArena.SectionKey(15 + i, 4, 10); // out-of-frustum
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 1L, _ -> false, k -> k.sx())
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(0)
                                        .build()));
            }
            assertTrue(arena.isAdmissionPaused());
            // Frame 200: evict max 4 sections -> 4 pending in DeferredArenaFreeRing.
            int ev1 = arena.evictPressureVictims(200L, 4, _ -> false, k -> k.sx());
            assertEquals(4, ev1);
            assertTrue(arena.deferredFreePendingCount() > 0);
            // Frame 201 (before N+3 drain!): must NOT return 0 blackout; must subtract 4 pending
            // units from deficit 10 -> evict 4 more!
            int ev2 = arena.evictPressureVictims(201L, 4, _ -> false, k -> k.sx());
            assertEquals(
                    4,
                    ev2,
                    "evictPressureVictims must subtract pending deferred units instead of blacking out when deferredFreePendingCount > 0");
            // Frame 202: remaining deficit 10 - 8 = 2 -> evict last 2; frame 203: pending 10 covers
            // deficit -> evict 0!
            int ev3 = arena.evictPressureVictims(202L, 10, _ -> false, k -> k.sx());
            assertEquals(2, ev3);
            int ev4 = arena.evictPressureVictims(203L, 10, _ -> false, k -> k.sx());
            assertEquals(
                    0,
                    ev4,
                    "Once pending N+3 deferred units cover the full deficit, avoid over-evicting");
        }
    }

    @Test
    void
            evictPressureVictimsEvictsOutOfFrustumFarLod0AheadOfInFrustumHorizonWhilePreservingNearGuard() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 20 section slots -> 85% = 17, 75% = 15. Upload 17 sections (need to evict 2 to reach
        // 75%).
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(16_384, 4_096, 20, 20, 20);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer q =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            // 10 in-frustum LOD 0 (sz <= 0, dist <= 10)
            for (int i = 0; i < 10; i++) {
                var key = new VmaRegionArena.SectionKey(i, 4, 0);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 1L, k -> k.sz() <= 0, k -> k.sx())
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(0)
                                        .build()));
            }
            // 2 out-of-frustum near LOD 0 (dist = 8 <= 12) -> near rotational guard
            for (int i = 0; i < 2; i++) {
                var key = new VmaRegionArena.SectionKey(i, 4, 8);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 1L, k -> k.sz() <= 0, _ -> 8)
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(0)
                                        .build()));
            }
            // 3 in-frustum LOD 1 horizon (sz <= 0, dist = 25)
            for (int i = 0; i < 3; i++) {
                var key = new VmaRegionArena.SectionKey(20 + i, 4, -25);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 1L, k -> k.sz() <= 0, _ -> 25)
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(1)
                                        .build()));
            }
            // 2 out-of-frustum far LOD 0 (dist = 20 > 12)
            for (int i = 0; i < 2; i++) {
                var key = new VmaRegionArena.SectionKey(i, 4, 20);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 1L, k -> k.sz() <= 0, _ -> 20)
                                        .voxelQuads(q.duplicate(), 4)
                                        .lodLevel(0)
                                        .build()));
            }
            assertTrue(arena.isAdmissionPaused());

            int evicted =
                    arena.evictPressureVictims(
                            250L,
                            2,
                            k -> k.sz() <= 0,
                            k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())));
            assertEquals(2, evicted);
            // Out-of-frustum far LOD 0 (dist=20 > 12) must be evicted ahead of in-frustum LOD 1!
            assertFalse(arena.containsSection(0, 4, 20));
            assertFalse(arena.containsSection(1, 4, 20));
            // In-frustum LOD 1 and near rotational guard LOD 0 (dist=8 <= 12) must both remain
            // intact!
            for (int i = 0; i < 3; i++) {
                assertTrue(
                        arena.containsSection(20 + i, 4, -25),
                        "In-frustum LOD 1 must survive ahead of far out-of-frustum LOD 0");
            }
            for (int i = 0; i < 2; i++) {
                assertTrue(
                        arena.containsSection(i, 4, 8),
                        "Near rotational guard out-of-frustum LOD 0 (dist<=12) must be preserved");
            }
        }
    }

    @Test
    void outOfFrustumFarGeneralQuadsSoftlyDeferAboveLowWaterWithoutTrippingHardAllocFailures() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 100 general slabs (minSlab=64 -> 6400 general quads); 75% = 4800 quads.
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(16_384, 6_400, 256, 256, 256);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer vq =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer gq64 = ByteBuffer.allocate(64 * 80).order(ByteOrder.LITTLE_ENDIAN);
            // Fill 75% (75 in-frustum sections * 64 general quads = 4800/6400 = 75%).
            for (int i = 0; i < 75; i++) {
                var key = new VmaRegionArena.SectionKey(i, 4, 0);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 1L, _ -> true, _ -> 4)
                                        .voxelQuads(vq.duplicate(), 4)
                                        .generalQuads(gq64.duplicate(), 64)
                                        .lodLevel(0)
                                        .build()));
            }
            // Out-of-frustum far (dist=20 > 12) general-quad upload above 75% must defer softly (0
            // non-paused failures!).
            var farOutKey = new VmaRegionArena.SectionKey(0, 4, 20);
            assertEquals(
                    null,
                    arena.uploadSection(
                            SectionUploadPayload.builder(farOutKey, 2L, _ -> false, _ -> 20)
                                    .voxelQuads(vq.duplicate(), 4)
                                    .generalQuads(gq64.duplicate(), 64)
                                    .lodLevel(0)
                                    .build()));
            assertEquals(
                    0L,
                    arena.nonPausedAllocationFailureCount(),
                    "Out-of-frustum far general-quad deferral must NOT increment nonPausedAllocationFailureCount");
            // In-frustum LOD 0 MUST still succeed!
            var visibleKey = new VmaRegionArena.SectionKey(0, 4, -20);
            assertNotNull(
                    arena.uploadSection(
                            SectionUploadPayload.builder(visibleKey, 2L, _ -> true, _ -> 20)
                                    .voxelQuads(vq.duplicate(), 4)
                                    .generalQuads(gq64.duplicate(), 64)
                                    .lodLevel(0)
                                    .build()));
        }
    }

    @Test
    void horizonLodBiomePalettesDeduplicateSharedPageSlotAndReclaimOnlyAfterLastSharerRetires() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(131_072, 16_384, 2_048, 256, 64);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer vq =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer sharedPal = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
            sharedPal.putInt(0, 0xFFFFFFFF);
            sharedPal.putInt(4, 0xFF79C05A);
            sharedPal.putInt(8, 0xFF3F76E4);

            // Upload 500 LOD 1 sections sharing the exact same 256 m page palette into a 64-slot
            // BIOME_PALETTE pool!
            int sharedSlot = -1;
            for (int i = 0; i < 500; i++) {
                var key = new VmaRegionArena.SectionKey(i % 25, 4, i / 25);
                var res =
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 1L, _ -> true, _ -> 20)
                                        .voxelQuads(vq.duplicate(), 4)
                                        .biomePalette(sharedPal.duplicate())
                                        .lodLevel(1)
                                        .build());
                assertNotNull(
                        res, "Deduplicated LOD >= 1 biome palette must never exhaust 64-slot pool");
                int bSlot =
                        SectionMetaLayout.unpackBiomePaletteSlot(
                                arena.sectionMetaAtSlot(res.sectionSlot())
                                        .uniformLightAndReserved());
                if (sharedSlot < 0) {
                    sharedSlot = bSlot;
                } else {
                    assertEquals(
                            sharedSlot,
                            bSlot,
                            "Identical LOD >= 1 palettes must share one VRAM slot");
                }
            }
            assertFalse(
                    arena.isHorizonAdmissionPaused(),
                    "500 shared horizon sections must use only 1/64 biome slots");
            assertTrue(
                    arena.maxHorizonPoolUtilization() < 0.30,
                    "Horizon pool util should stay low, got " + arena.poolUtilizationSummary());

            // Evict 499/500 sharers and drain N+3 frees -> shared slot must remain live for the
            // last surviving sharer.
            for (int i = 0; i < 499; i++) {
                assertTrue(arena.evictSection(new VmaRegionArena.SectionKey(i % 25, 4, i / 25)));
            }
            arena.drainDeferredFrees(10L);
            var lastMeta = arena.sectionMetaAtSlot(arena.findSectionSlot(24, 4, 19));
            assertEquals(
                    sharedSlot,
                    SectionMetaLayout.unpackBiomePaletteSlot(lastMeta.uniformLightAndReserved()));

            // Evict the final sharer and drain N+3 frees -> shared slot is cleanly returned to the
            // pool.
            assertTrue(arena.evictSection(new VmaRegionArena.SectionKey(24, 4, 19)));
            arena.drainDeferredFrees(20L);
            assertEquals(0, arena.residentCount());
            assertTrue(
                    arena.poolUtilizationSummary().contains("bio=0.000"),
                    "All biome slots must be reclaimed after final sharer retires: "
                            + arena.poolUtilizationSummary());
        }
    }
}
