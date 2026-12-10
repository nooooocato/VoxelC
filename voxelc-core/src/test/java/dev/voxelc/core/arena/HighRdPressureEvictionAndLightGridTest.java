package dev.voxelc.core.arena;

import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.streaming.NodeKey;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TDD regression tests for high-render-distance subchunk disappearance bugs:
 * <ol>
 *   <li>{@code LIGHT_GRID_SLOT} pressure eviction with {@code deficit > 128} must progressively drain
 *       out-of-frustum {@code LOD 0} victims without deadlocking or ever evicting in-frustum {@code LOD 0}.</li>
 *   <li>Partial out-of-frustum availability ({@code eligible < deficit}) must still make progress and
 *       never drop frustum protection to evict visible in-frustum {@code LOD 0} subchunks.</li>
 *   <li>Uniform-light {@code LOD 0} sections must skip allocating a 5,832 B {@code LightGrid} slot
 *       losslessly (and {@code updateSectionLighting} must allocate one on demand if lighting turns non-uniform).</li>
 *   <li>Predicate-filtered {@code readmitPressureEvicted} must restore in-frustum sections first.</li>
 * </ol>
 */
final class HighRdPressureEvictionAndLightGridTest {

    private static ByteBuffer nonUniformLightGrid() {
        ByteBuffer buf = ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                .order(ByteOrder.LITTLE_ENDIAN);
        buf.put(0, (byte) 0xF0);
        buf.put(1, (byte) 0x0A);
        return buf;
    }

    @Test
    void lightGridPressureEvictionDrainsProgressivelyBeyond128DeficitWithoutEvictingInFrustumLod0() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 2000 section slots, 1600 light grid slots -> 85% = 1360, 75% = 1200 -> deficit >= 160 (> 128 batch cap!)
        VmaBufferFactory.ArenaCapacityConfig cap = new VmaBufferFactory.ArenaCapacityConfig(
                131_072, 16_384, 2_000, 1_600, 2_000);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer q = ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer light = nonUniformLightGrid();

            // 400 in-frustum LOD 0 sections (sz <= 0)
            for (int i = 0; i < 400; i++) {
                int sx = i % 20;
                int sz = -(i / 20);
                assertNotNull(arena.uploadSection(SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(sx, 0, sz), 1L, k -> k.sz() <= 0,
                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                        .voxelQuads(q.duplicate(), 4)
                        .lightGrid(light.duplicate())
                        .lodLevel(0)
                        .build()));
            }
            // 960 out-of-frustum LOD 0 sections (sz > 0) -> total 1360 / 1600 = 85.0%
            for (int i = 0; i < 960; i++) {
                int sx = i % 32;
                int sz = 1 + (i / 32);
                assertNotNull(arena.uploadSection(SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(sx, 0, sz), 1L, k -> k.sz() <= 0,
                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                        .voxelQuads(q.duplicate(), 4)
                        .lightGrid(light.duplicate())
                        .lodLevel(0)
                        .build()));
            }
            assertTrue(arena.isAdmissionPaused(), "1360/1600 LightGrid slots must trip 85% admission pause");

            long frame = 20L;
            int totalEvicted = 0;
            for (int cycle = 0; cycle < 10 && arena.isAdmissionPaused(); cycle++) {
                int evicted = arena.evictPressureVictims(
                        frame, 64, k -> k.sz() <= 0, k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())));
                assertTrue(evicted > 0, "Cycle " + cycle + " must progressively evict out-of-frustum victims");
                totalEvicted += evicted;
                frame += 4L;
                arena.drainDeferredFrees(frame);
            }

            assertFalse(arena.isAdmissionPaused(),
                    "Progressive N+3 eviction must drop LightGrid <= 75% (totalEvicted=" + totalEvicted + ")");
            for (int i = 0; i < 400; i++) {
                int sx = i % 20;
                int sz = -(i / 20);
                assertTrue(arena.containsSection(sx, 0, sz),
                        "In-frustum LOD 0 section (" + sx + ",0," + sz + ") must NEVER be evicted under pressure");
            }
        }
    }

    @Test
    void partialOutOfFrustumAvailabilityStillMakesProgressAndProtectsInFrustumLod0() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 1600 light grid slots: 85% = 1360, 75% = 1200 -> deficit = 170
        VmaBufferFactory.ArenaCapacityConfig cap = new VmaBufferFactory.ArenaCapacityConfig(
                131_072, 16_384, 2_000, 1_600, 2_000);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer q = ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer light = nonUniformLightGrid();

            // 1280 in-frustum LOD 0 sections (sz <= 0)
            for (int i = 0; i < 1280; i++) {
                int sx = i % 40;
                int sz = -(i / 40);
                assertNotNull(arena.uploadSection(SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(sx, 0, sz), 1L, k -> k.sz() <= 0,
                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                        .voxelQuads(q.duplicate(), 4)
                        .lightGrid(light.duplicate())
                        .lodLevel(0)
                        .build()));
            }
            // Only 80 out-of-frustum LOD 0 sections (< deficit 160!) -> total 1360/1600 = 85.0%
            for (int i = 0; i < 80; i++) {
                int sx = i % 10;
                int sz = 1 + (i / 10);
                assertNotNull(arena.uploadSection(SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(sx, 0, sz), 1L, k -> k.sz() <= 0,
                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                        .voxelQuads(q.duplicate(), 4)
                        .lightGrid(light.duplicate())
                        .lodLevel(0)
                        .build()));
            }
            assertTrue(arena.isAdmissionPaused());

            // Evict across 4 cycles: all 80 out-of-frustum sections should be evicted, ZERO in-frustum LOD 0!
            long frame = 20L;
            int totalEvicted = 0;
            for (int cycle = 0; cycle < 4; cycle++) {
                int evicted = arena.evictPressureVictims(
                        frame, 64, k -> k.sz() <= 0, k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())));
                totalEvicted += evicted;
                frame += 4L;
                arena.drainDeferredFrees(frame);
            }
            assertEquals(80, totalEvicted, "Must evict all 80 available out-of-frustum victims and stop");
            for (int i = 0; i < 1280; i++) {
                int sx = i % 40;
                int sz = -(i / 40);
                assertTrue(arena.containsSection(sx, 0, sz),
                        "Visible in-frustum LOD 0 section (" + sx + ",0," + sz + ") must never be evicted");
            }
        }
    }

    @Test
    void uniformLightLod0SkipsLightGridSlotAndAllocatesOnDemandWhenLightingTurnsNonUniform() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // Only 4 LightGrid slots total, 32 section slots
        VmaBufferFactory.ArenaCapacityConfig cap = new VmaBufferFactory.ArenaCapacityConfig(
                16_384, 4_096, 32, 4, 32);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer q = ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer uniformBuf = ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                    .order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION; i++) {
                uniformBuf.put(i, (byte) 0xF0);
            }
            SectionMetaLayout.Stream0LayoutHints uniformHints = SectionMetaLayout.Stream0LayoutHints.of(
                    new int[] {4, 4, 4, 4, 4, 4},
                    new SectionMetaLayout.LightUniformity(true, 0xF0));

            // Upload 20 uniform-light LOD 0 sections — must consume ZERO LightGrid slots!
            for (int i = 0; i < 20; i++) {
                final int dist = i;
                var key = new VmaRegionArena.SectionKey(i, 4, 0);
                var res = arena.uploadSection(SectionUploadPayload.builder(key, 1L, _ -> true, _ -> dist)
                        .voxelQuads(q.duplicate(), 4)
                        .lightGrid(uniformBuf.duplicate())
                        .stream0Hints(uniformHints)
                        .lodLevel(0)
                        .build());
                assertNotNull(res, "Uniform-light LOD 0 upload #" + i + " must not exhaust 4-slot LightGrid pool");
                SectionMetaLayout.SectionMeta meta = arena.sectionMetaAtSlot(res.sectionSlot());
                assertEquals(0xFFFFFFFF, meta.lightGridSlot(), "Uniform-light LOD 0 must skip LightGrid slot");
                assertTrue((meta.lodAndFlags() & SectionMetaLayout.FLAG_UNIFORM_LIGHT) != 0);
                assertEquals(15, SectionMetaLayout.unpackUniformSkyLight(meta.uniformLightAndReserved()));
            }
            assertFalse(arena.isAdmissionPaused(), "Uniform-light LOD 0 uploads must keep LightGrid pressure at 0%");

            // Now lighting in section (0, 4, 0) turns non-uniform (torch placed): updateSectionLighting allocates slot!
            var torchKey = new VmaRegionArena.SectionKey(0, 4, 0);
            assertTrue(arena.updateSectionLighting(
                    torchKey, nonUniformLightGrid(), new SectionMetaLayout.LightUniformity(false, 0), 10L));
            int slot = arena.findSectionSlot(0, 4, 0);
            SectionMetaLayout.SectionMeta updated = arena.sectionMetaAtSlot(slot);
            assertNotEquals(0xFFFFFFFF, updated.lightGridSlot(),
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
            long key = NodeKey.packLod0(i, 4, 10);
            scheduler.onSectionDirty(i, 4, 10, WorldSectionResidencyTable.DIRTY_GEO);
            residency.markInFlight(key, (byte) 0);
            residency.markUploadOutcome(key, (byte) 0, false, false);
        }
        for (int i = 0; i < 5; i++) {
            long key = NodeKey.packLod0(i, 4, -5);
            scheduler.onSectionDirty(i, 4, -5, WorldSectionResidencyTable.DIRTY_GEO);
            residency.markInFlight(key, (byte) 0);
            residency.markUploadOutcome(key, (byte) 0, false, false);
        }
        assertEquals(55, residency.pressureEvictedCount());

        int readmitted = scheduler.readmitPressureEvicted(key -> NodeKey.originSectionZ(key) <= 0, 16);
        assertEquals(5, readmitted, "Must readmit strictly the 5 in-frustum pressure-evicted sections");
        assertEquals(50, residency.pressureEvictedCount());
        for (int i = 0; i < 5; i++) {
            assertEquals(WorldSectionResidencyTable.STATE_DIRTY, residency.stateOf(NodeKey.packLod0(i, 4, -5)));
        }
        for (int i = 1; i <= 50; i++) {
            assertEquals(WorldSectionResidencyTable.STATE_PRESSURE_EVICTED,
                    residency.stateOf(NodeKey.packLod0(i, 4, 10)));
        }
    }
}
