package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.testutil.AllocationAssertions;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Verifies U2 Phase 1 dynamic {@code LightGrid} pressure valve (beyond 16c or {@code >= 85%}
 * occupancy) and zero-alloc {@code lodClass x {<109m, >=109m}} Stream-1 residency audit counter.
 */
final class LightGridValveAndStream1AuditTest {

    private static ByteBuffer nonUniformDaylightGrid() {
        ByteBuffer buf =
                ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION; i++) {
            buf.put(i, (i & 1) == 0 ? (byte) 0xF0 : (byte) 0xD2);
        }
        return buf;
    }

    private static ByteBuffer buildGeneralQuads(int[] lodProfiles) {
        ByteBuffer quads =
                ByteBuffer.allocate(lodProfiles.length * GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < lodProfiles.length; i++) {
            int p = lodProfiles[i];
            int layer =
                    p == GeneralQuadLayout.LOD_PROFILE_FLUID_WATER
                            ? GeneralQuadLayout.LAYER_TRANSLUCENT
                            : ((p == GeneralQuadLayout.CUTOUT_LOD_PROTECTED
                                            || p == GeneralQuadLayout.CUTOUT_LOD_SHELL_1)
                                    ? GeneralQuadLayout.LAYER_OPAQUE
                                    : GeneralQuadLayout.LAYER_CUTOUT);
            int meta =
                    GeneralQuadLayout.packMeta(
                            layer,
                            layer == GeneralQuadLayout.LAYER_CUTOUT
                                    ? GeneralQuadLayout.ALPHA_CUTOFF_0_5
                                    : GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                            true,
                            false,
                            true,
                            false,
                            0,
                            false,
                            false,
                            1);
            if (p == GeneralQuadLayout.CUTOUT_LOD_SHELL_1) {
                meta = GeneralQuadLayout.withShellPorosityAo(meta, true);
            } else if (p == GeneralQuadLayout.CUTOUT_LOD_SHELL_0) {
                meta = GeneralQuadLayout.withShell0Canopy(meta, true);
            }
            GeneralQuadLayout.writeTo(
                    new GeneralQuadLayout.GeneralQuad(
                            0f, 0f, 0f, meta, 1f, 0f, 0f, -1, 0f, 1f, 0f, 0, 0f, 0f, 1f, 0f, 0f, 1f,
                            0, 0),
                    quads,
                    i * GeneralQuadLayout.BYTE_SIZE);
        }
        return quads;
    }

    @Test
    void lightGridValveForcesUniformLightBeyond16ChunksAndAt85PctOccupancyWithoutEviction() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 200 section slots, 20 lightGrid slots -> 85% = 17 slots
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(16_384, 4_096, 200, 20, 200);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer vq =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);

            // 1. Beyond 16c (dist = 17): non-uniform LOD 0 must force FLAG_UNIFORM_LIGHT & 0
            // LightGrid slots!
            var farSec =
                    arena.uploadSection(
                            SectionUploadPayload.builder(
                                            new VmaRegionArena.SectionKey(17, 4, 0),
                                            1L,
                                            _ -> true,
                                            _ -> 17)
                                    .voxelQuads(vq.duplicate(), 4)
                                    .lightGrid(nonUniformDaylightGrid())
                                    .lodLevel(0)
                                    .build());
            assertNotNull(farSec);
            SectionMetaLayout.SectionMeta farMeta = arena.sectionMetaAtSlot(farSec.sectionSlot());
            assertEquals(
                    0xFFFFFFFF,
                    farMeta.lightGridSlot(),
                    "Non-uniform live LOD 0 section beyond 16c must consume 0 LightGrid slots");
            assertTrue(
                    SectionMetaLayout.hasUniformLight(farMeta.lodAndFlags()),
                    "LightGrid valve beyond 16c must force FLAG_UNIFORM_LIGHT");
            assertTrue(
                    SectionMetaLayout.unpackUniformSkyLight(farMeta.uniformLightAndReserved())
                            >= 12,
                    "Valve must preserve sunlit average sky light instead of 0x00 blackness");
            assertEquals(0, arena.lightGridPoolUtilizationPct());

            // 2. Near sections (dist <= 16) consume LightGrid slots up to 85% (17/20), then valve
            // kicks in!
            for (int i = 0; i < 25; i++) {
                var key = new VmaRegionArena.SectionKey(i % 10, 4, 1 + i / 10);
                var uploaded =
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 2L, _ -> true, _ -> 8)
                                        .voxelQuads(vq.duplicate(), 4)
                                        .lightGrid(nonUniformDaylightGrid())
                                        .lodLevel(0)
                                        .build());
                assertNotNull(
                        uploaded, "Upload #" + i + " must succeed gracefully via LightGrid valve");
            }
            assertFalse(
                    arena.isAdmissionPaused(),
                    "LightGrid >= 85% valve must prevent LIGHT_GRID_SLOT from tripping isAdmissionPaused()");
            assertEquals(
                    0L,
                    arena.lod0PressureEvictionCount(),
                    "LightGrid valve must prevent live LOD 0 eviction");
            assertEquals(26, arena.residentCount());
            assertTrue(
                    arena.lightGridPoolUtilizationPct() <= 85,
                    "LightGrid occupancy must cap at <= 85%, got "
                            + arena.lightGridPoolUtilizationPct());
        }
    }

    @Test
    void lightGridValveFallbackPreservesFullSurfaceSkyLightForCardinalOceanSectionsAndDarkCaves() {
        // 1. Open ocean section (y=48..63): py=16..17 air sky=15, py=15..1 underwater decaying
        // sky=14..1.
        // Previously flat averaging collapsed sky to 8-9 (~54% brightness) on N/S/E/W cardinal RD+1
        // edges!
        ByteBuffer oceanGrid =
                ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int py = 0; py < 18; py++) {
            int sky = py >= 16 ? 15 : Math.max(1, py - 1);
            byte packed = (byte) (sky << 4);
            for (int pz = 0; pz < 18; pz++) {
                for (int px = 0; px < 18; px++) {
                    oceanGrid.put(py * 324 + pz * 18 + px, packed);
                }
            }
        }
        int oceanUniform = VmaRegionArena.computeFallbackUniformLightByte(oceanGrid);
        assertEquals(
                15,
                (oceanUniform >>> 4) & 0xF,
                "Cardinal ocean section fallback uniform sky light must stay 15 (matching inner L0 & outer L1)");
        assertEquals(0, oceanUniform & 0xF);

        // 2. Water right at top of section (py=16 water sky=14, py=17 air above sky=15) -> folds
        // top halo to 15.
        ByteBuffer topWaterGrid =
                ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int py = 0; py < 18; py++) {
            int sky = py == 17 ? 15 : Math.max(1, py - 2);
            byte packed = (byte) (sky << 4);
            for (int pz = 0; pz < 18; pz++) {
                for (int px = 0; px < 18; px++) {
                    topWaterGrid.put(py * 324 + pz * 18 + px, packed);
                }
            }
        }
        assertEquals(
                15,
                (VmaRegionArena.computeFallbackUniformLightByte(topWaterGrid) >>> 4) & 0xF,
                "Sky-lit top-of-section water must fold py=17 halo sky=15 cleanly");

        // 3. Buried torch-lit cave (core py=1..16 sky=0, block=10) even with sunlit surface at
        // py=17 above ceiling!
        ByteBuffer caveGrid =
                ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int py = 0; py < 18; py++) {
            byte packed = py == 17 ? (byte) 0xF0 : (byte) 0x0A;
            for (int pz = 0; pz < 18; pz++) {
                for (int px = 0; px < 18; px++) {
                    caveGrid.put(py * 324 + pz * 18 + px, packed);
                }
            }
        }
        int caveUniform = VmaRegionArena.computeFallbackUniformLightByte(caveGrid);
        assertEquals(
                0,
                (caveUniform >>> 4) & 0xF,
                "Opaque cave ceiling (py=16 sky=0) must NEVER leak sunlit py=17 halo sky light into cave");
        assertEquals(
                10, caveUniform & 0xF, "Underground cave fallback must preserve torch block light");
    }

    @Test
    void stream1LodClassAuditSplitsLeavesShell0At109MetersAndUpdatesOnCowAndEviction() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(16_384, 8_192, 64, 32, 64);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer vq =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);

            // Near section at (2, 0, 0) -> center (40, 8, 8) vs camera (8, 8, 8) -> dist = 32m (<
            // 109m)
            int[] nearClasses = {
                GeneralQuadLayout.CUTOUT_LOD_SHELL_0,
                GeneralQuadLayout.CUTOUT_LOD_SHELL_0,
                GeneralQuadLayout.CUTOUT_LOD_SHELL_1,
                GeneralQuadLayout.CUTOUT_LOD_CLUTTER,
                GeneralQuadLayout.LOD_PROFILE_FLUID_WATER
            };
            var nearKey = new VmaRegionArena.SectionKey(2, 0, 0);
            assertNotNull(
                    arena.uploadSection(
                            SectionUploadPayload.builder(nearKey, 1L, _ -> true, _ -> 2)
                                    .voxelQuads(vq.duplicate(), 4)
                                    .generalQuads(
                                            buildGeneralQuads(nearClasses), nearClasses.length)
                                    .lodLevel(0)
                                    .build()));

            // Far section at (8, 0, 0) -> center (136, 8, 8) vs camera (8, 8, 8) -> dist = 128m (>=
            // 109m)
            int[] farClasses = {
                GeneralQuadLayout.CUTOUT_LOD_SHELL_0,
                GeneralQuadLayout.CUTOUT_LOD_SHELL_0,
                GeneralQuadLayout.CUTOUT_LOD_SHELL_0,
                GeneralQuadLayout.CUTOUT_LOD_PROTECTED
            };
            var farKey = new VmaRegionArena.SectionKey(8, 0, 0);
            assertNotNull(
                    arena.uploadSection(
                            SectionUploadPayload.builder(farKey, 1L, _ -> true, _ -> 8)
                                    .voxelQuads(vq.duplicate(), 4)
                                    .generalQuads(buildGeneralQuads(farClasses), farClasses.length)
                                    .lodLevel(0)
                                    .build()));

            Stream1LodClassAudit.Snapshot snap = arena.snapshotStream1Audit(8.0, 8.0, 8.0);
            assertEquals(
                    2,
                    snap.leavesShell0Near(),
                    "Expected 2 leaves_shell_0 quads < 109m (excluding non-canopy clutter)");
            assertEquals(3, snap.leavesShell0Far(), "Expected 3 leaves_shell_0 quads >= 109m");
            assertEquals(1, snap.nearQuadsByClass()[GeneralQuadLayout.CUTOUT_LOD_SHELL_1]);
            assertEquals(
                    1,
                    snap.nearQuadsByClass()[GeneralQuadLayout.CUTOUT_LOD_CLUTTER],
                    "Non-canopy cutout clutter (grass/vines/Shell-2/3) must not inflate leaves_shell_0");
            assertEquals(1, snap.nearQuadsByClass()[GeneralQuadLayout.LOD_PROFILE_FLUID_WATER]);
            assertEquals(1, snap.farQuadsByClass()[GeneralQuadLayout.CUTOUT_LOD_PROTECTED]);
            assertEquals(9, snap.nearTotalQuads() + snap.farTotalQuads());

            // COW re-upload of nearKey replaces old counts without double-counting
            int[] updatedNear = {GeneralQuadLayout.CUTOUT_LOD_SHELL_0};
            assertNotNull(
                    arena.uploadSection(
                            SectionUploadPayload.builder(nearKey, 2L, _ -> true, _ -> 2)
                                    .voxelQuads(vq.duplicate(), 4)
                                    .generalQuads(
                                            buildGeneralQuads(updatedNear), updatedNear.length)
                                    .lodLevel(0)
                                    .build()));
            Stream1LodClassAudit.Snapshot afterCow = arena.snapshotStream1Audit(8.0, 8.0, 8.0);
            assertEquals(1, afterCow.leavesShell0Near());
            assertEquals(3, afterCow.leavesShell0Far());

            // Eviction clears counts immediately
            assertTrue(arena.evictSection(farKey));
            Stream1LodClassAudit.Snapshot afterEvict = arena.snapshotStream1Audit(8.0, 8.0, 8.0);
            assertEquals(1, afterEvict.leavesShell0Near());
            assertEquals(0, afterEvict.leavesShell0Far());
        }
    }

    @Test
    @Tag("integration")
    void stream1AuditCollectionHasZeroSteadyStateHeapAllocations() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(16_384, 8_192, 64, 32, 64);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ByteBuffer vq =
                    ByteBuffer.allocate(4 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            int[] classes = {
                GeneralQuadLayout.CUTOUT_LOD_SHELL_0, GeneralQuadLayout.CUTOUT_LOD_PROTECTED
            };
            arena.uploadSection(
                    SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(2, 0, 0), 1L, _ -> true, _ -> 2)
                            .voxelQuads(vq, 4)
                            .generalQuads(buildGeneralQuads(classes), classes.length)
                            .lodLevel(0)
                            .build());

            int[] nearOut = new int[Stream1LodClassAudit.CLASS_COUNT];
            int[] farOut = new int[Stream1LodClassAudit.CLASS_COUNT];
            AllocationAssertions.assertZeroAllocations(
                    500,
                    2_000,
                    () -> arena.collectStream1Audit(8.0, 8.0, 8.0, nearOut, farOut),
                    "VmaRegionArena.collectStream1Audit");
        }
    }
}
