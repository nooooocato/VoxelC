package dev.voxelc.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ApiContractsTest {

    @Test
    void renderStageIdDefinesExactTenOrderedStagesIncludingHiZPhase2() {
        List<RenderStageId> expected =
                List.of(
                        RenderStageId.PREPARE,
                        RenderStageId.SHADOW,
                        RenderStageId.GEOMETRY_SETUP_BIN,
                        RenderStageId.LARRABEE_VBUFFER,
                        RenderStageId.HIZ_PHASE2,
                        RenderStageId.GBUFFER_RESOLVE,
                        RenderStageId.DEFERRED_LIGHTING,
                        RenderStageId.TRANSLUCENT,
                        RenderStageId.POST_PROCESS,
                        RenderStageId.PRESENT_RESOLVE);
        assertEquals(10, RenderStageId.values().length);
        assertEquals(expected, List.of(RenderStageId.values()));

        for (int i = 0; i < expected.size(); i++) {
            RenderStageId stage = expected.get(i);
            assertEquals(i, stage.orderIndex());
            if (stage == RenderStageId.PRESENT_RESOLVE) {
                assertTrue(stage.isGraphics());
                assertFalse(stage.isCompute());
            } else {
                assertTrue(stage.isCompute());
                assertFalse(stage.isGraphics());
            }
        }
    }

    @Test
    void gpuPassIdDefinesValidCanonicalPassCatalogAndTelemetryHelpers() {
        assertEquals(GpuPassId.values().length, GpuPassId.COUNT);
        assertEquals(GpuPassId.COUNT, FrameTelemetryRecord.PASS_COUNT);
        assertTrue(
                GpuPassId.COUNT > 0 && GpuPassId.COUNT <= 32,
                "GpuPassId.COUNT must fit inside the 32-bit measuredPassesMask");
        assertEquals(0, GpuPassId.CLEAR.ordinal());
        assertFalse(GpuPassId.POST_PROCESS.hasHardwareQueries());
        assertTrue(GpuPassId.TRANSFER.hasHardwareQueries());
        assertTrue(GpuPassId.SEED_VANILLA_SOLID.hasHardwareQueries());
        assertTrue(GpuPassId.TILE_CLASSIFY.hasHardwareQueries());
        assertFalse(GpuPassId.HIZ_BUILD.includedInGpuTotal());
        assertFalse(GpuPassId.FRAME_SPAN.includedInGpuTotal());
        assertFalse(GpuPassId.HAND_SUBFRAME.includedInGpuTotal());
        assertTrue(GpuPassId.ENV_SKY_CLOUDS.includedInGpuTotal());
        assertTrue(GpuPassId.SEED_VANILLA_SOLID.includedInGpuTotal());
        assertTrue(GpuPassId.TILE_CLASSIFY.includedInGpuTotal());
        assertTrue(GpuPassId.RASTER_LARRABEE.shaderPassNames().contains("RASTER_LARRABEE_CUTOUT"));
        assertTrue(
                GpuPassId.HIZ_BUILD
                        .shaderPassNames()
                        .containsAll(List.of("HIZ_BUILD_PASS_A", "HIZ_BUILD_PASS_B")));
        assertEquals(List.of("RASTER_TRANSLUCENT"), GpuPassId.TRANSLUCENT.shaderPassNames());
        assertEquals(List.of("SEED_VANILLA_SOLID"), GpuPassId.SEED_VANILLA_SOLID.shaderPassNames());
        assertEquals(List.of("TILE_CLASSIFY"), GpuPassId.TILE_CLASSIFY.shaderPassNames());
        assertEquals(List.of("HAND_SUBFRAME"), GpuPassId.HAND_SUBFRAME.shaderPassNames());

        Set<String> seenShaderNames = new HashSet<>();
        for (GpuPassId pass : GpuPassId.values()) {
            assertEquals(1 << pass.ordinal(), pass.bit());
            assertFalse(pass.displayName().isBlank(), "Blank displayName on " + pass);
            for (String shaderName : pass.shaderPassNames()) {
                assertFalse(shaderName.isBlank(), "Blank shaderPassName on " + pass);
                assertTrue(
                        seenShaderNames.add(shaderName),
                        "Duplicate shaderPassName across GpuPassId: " + shaderName);
            }
        }
    }

    @Test
    void shaderPackHookDescriptorValidatesAndDefensivelyCopiesLists() {
        List<String> reads = new ArrayList<>(List.of("vis_buffer", "scene_depth"));
        List<String> writes = new ArrayList<>(List.of("scene_color"));

        ShaderPackHookDescriptor hook =
                new ShaderPackHookDescriptor(
                        "custom_bloom",
                        RenderStageId.POST_PROCESS,
                        ShaderPackHookDescriptor.HookPoint.AFTER,
                        10,
                        "shaders/pack/bloom.slang",
                        "bloomMain",
                        true,
                        reads,
                        writes);

        reads.add("mutated");
        writes.add("mutated");

        assertEquals(List.of("vis_buffer", "scene_depth"), hook.reads());
        assertEquals(List.of("scene_color"), hook.writes());
        assertThrows(UnsupportedOperationException.class, () -> hook.reads().add("x"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ShaderPackHookDescriptor(
                                "  ",
                                RenderStageId.POST_PROCESS,
                                ShaderPackHookDescriptor.HookPoint.BEFORE,
                                0,
                                "a.slang",
                                "main",
                                false,
                                List.of(),
                                List.of()));
        assertThrows(
                NullPointerException.class,
                () ->
                        new ShaderPackHookDescriptor(
                                "ok",
                                null,
                                ShaderPackHookDescriptor.HookPoint.REPLACE,
                                0,
                                "a.slang",
                                "main",
                                false,
                                List.of(),
                                List.of()));
    }

    @Test
    void frameTelemetryRecordDefensivelyCopiesArraysAndNormalizesDefaults() {
        double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
        timings[0] = 0.25;
        timings[4] = 1.75;
        int[] counters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
        counters[11] = 512;
        counters[12] = 3;

        FrameTelemetryRecord record =
                new FrameTelemetryRecord(
                        42L,
                        DebugViewMode.SHADED,
                        8.33,
                        1.1,
                        (1 << 0) | (1 << 4),
                        timings,
                        counters,
                        2.0,
                        2.2,
                        1920,
                        1080,
                        300,
                        320,
                        65536L,
                        true,
                        null);

        timings[0] = 999.0;
        counters[11] = 0;

        assertEquals(0.25, record.passTimingMs(0));
        assertEquals(0.25, record.passTimingMs(GpuPassId.CLEAR));
        assertEquals(1.75, record.passTimingMs(GpuPassId.RASTER_LARRABEE));
        assertTrue(record.isPassMeasured(GpuPassId.CLEAR));
        assertFalse(record.isPassMeasured(GpuPassId.QUAD_SETUP));
        assertTrue(record.isPassMeasured(GpuPassId.RASTER_LARRABEE));
        assertEquals(512, record.diagnosticCounter(11));
        assertEquals(3, record.diagnosticCounter(12));
        assertEquals(HardwareSnapshot.UNKNOWN, record.hardwareSnapshot());

        double[] exportedTimings = record.passTimingsMs();
        exportedTimings[0] = -1.0;
        assertEquals(0.25, record.passTimingMs(0));

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new FrameTelemetryRecord(
                                1L,
                                DebugViewMode.OFF,
                                0.0,
                                0.0,
                                0,
                                new double[3],
                                new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT],
                                Double.NaN,
                                Double.NaN,
                                0,
                                0,
                                0,
                                0,
                                0L,
                                false,
                                HardwareSnapshot.UNKNOWN));
    }

    @Test
    void hardwareSnapshotExposesUnknownAndValidatesFields() {
        assertEquals("unknown", HardwareSnapshot.UNKNOWN.gpuName());
        assertEquals("OTHER", HardwareSnapshot.UNKNOWN.architectureTier());

        HardwareSnapshot desktop =
                new HardwareSnapshot(
                        "NVIDIA GeForce RTX 4090",
                        0x10DE,
                        "IMR_DISCRETE",
                        "1.3.280",
                        128,
                        32,
                        49152,
                        25769803776L,
                        true,
                        true,
                        true,
                        true,
                        16,
                        8,
                        256,
                        16,
                        8);
        assertEquals("IMR_DISCRETE", desktop.architectureTier());
        assertEquals(256, desktop.heavyTileChunkQuads());
        assertThrows(
                NullPointerException.class,
                () ->
                        new HardwareSnapshot(
                                null, 0, "OTHER", "1.2", 0, 32, 0, 0L, false, false, false, false,
                                16, 8, 256, 8, 4));
    }

    @Test
    void controlHostBridgeExposesCutoutLodMasterToggleDefaultAndSetter() {
        assertTrue(ControlHostBridge.NO_OP.cutoutLodEnabled());

        Map<String, Object> backing = new HashMap<>();
        ControlHostBridge bridge =
                new ControlHostBridge() {
                    @Override
                    public DebugViewMode viewMode() {
                        return DebugViewMode.SHADED;
                    }

                    @Override
                    public void setViewMode(DebugViewMode mode) {}

                    @Override
                    public boolean isVanillaSuppressionEffective() {
                        return true;
                    }

                    @Override
                    public boolean rebuildSections() {
                        return true;
                    }

                    @Override
                    public boolean reloadShaders() {
                        return true;
                    }

                    @Override
                    public boolean resetDefaults() {
                        backing.clear();
                        return true;
                    }

                    @Override
                    public int[] configRawBits() {
                        int[] bits = ConfigTable.defaults().snapshotRawBits();
                        if (backing.containsKey(ControlHostBridge.KEY_CUTOUT_LOD_ENABLED)) {
                            bits[ConfigKey.CUTOUT_LOD_ENABLED.ordinal()] =
                                    Boolean.TRUE.equals(
                                                    backing.get(
                                                            ControlHostBridge
                                                                    .KEY_CUTOUT_LOD_ENABLED))
                                            ? 1
                                            : 0;
                        }
                        return bits;
                    }

                    @Override
                    public int[] configDefaultBits() {
                        return ConfigTable.defaults().snapshotRawBits();
                    }

                    @Override
                    public boolean applyConfigRawPatch(int[] rawBits, long presentMask) {
                        if ((presentMask & ConfigKey.CUTOUT_LOD_ENABLED.bit()) != 0L) {
                            backing.put(
                                    ControlHostBridge.KEY_CUTOUT_LOD_ENABLED,
                                    rawBits[ConfigKey.CUTOUT_LOD_ENABLED.ordinal()] != 0);
                        }
                        return true;
                    }
                };

        bridge.setCutoutLodEnabled(false);
        assertFalse(bridge.cutoutLodEnabled());
    }
}
