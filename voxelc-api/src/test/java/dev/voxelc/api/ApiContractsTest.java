package dev.voxelc.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiContractsTest {

    @Test
    void renderStageIdDefinesExactNineOrderedStages() {
        List<RenderStageId> expected = List.of(
                RenderStageId.PREPARE,
                RenderStageId.SHADOW,
                RenderStageId.GEOMETRY_SETUP_BIN,
                RenderStageId.LARRABEE_VBUFFER,
                RenderStageId.GBUFFER_RESOLVE,
                RenderStageId.DEFERRED_LIGHTING,
                RenderStageId.TRANSLUCENT,
                RenderStageId.POST_PROCESS,
                RenderStageId.PRESENT_RESOLVE
        );
        assertEquals(9, RenderStageId.values().length);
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
    void shaderPackHookDescriptorValidatesAndDefensivelyCopiesLists() {
        List<String> reads = new ArrayList<>(List.of("vis_buffer", "scene_depth"));
        List<String> writes = new ArrayList<>(List.of("scene_color"));

        ShaderPackHookDescriptor hook = new ShaderPackHookDescriptor(
                "custom_bloom",
                RenderStageId.POST_PROCESS,
                ShaderPackHookDescriptor.HookPoint.AFTER,
                10,
                "shaders/pack/bloom.slang",
                "bloomMain",
                true,
                reads,
                writes
        );

        reads.add("mutated");
        writes.add("mutated");

        assertEquals(List.of("vis_buffer", "scene_depth"), hook.reads());
        assertEquals(List.of("scene_color"), hook.writes());
        assertThrows(UnsupportedOperationException.class, () -> hook.reads().add("x"));
        assertThrows(IllegalArgumentException.class, () -> new ShaderPackHookDescriptor(
                "  ",
                RenderStageId.POST_PROCESS,
                ShaderPackHookDescriptor.HookPoint.BEFORE,
                0,
                "a.slang",
                "main",
                false,
                List.of(),
                List.of()
        ));
        assertThrows(NullPointerException.class, () -> new ShaderPackHookDescriptor(
                "ok",
                null,
                ShaderPackHookDescriptor.HookPoint.REPLACE,
                0,
                "a.slang",
                "main",
                false,
                List.of(),
                List.of()
        ));
    }

    @Test
    void frameTelemetryRecordDefensivelyCopiesArraysAndNormalizesDefaults() {
        double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
        timings[0] = 0.25;
        timings[4] = 1.75;
        int[] counters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
        counters[11] = 512;
        counters[12] = 3;

        FrameTelemetryRecord record = new FrameTelemetryRecord(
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
                null
        );

        timings[0] = 999.0;
        counters[11] = 0;

        assertEquals(0.25, record.passTimingMs(0));
        assertEquals(1.75, record.passTimingMs(4));
        assertTrue(record.isPassMeasured(0));
        assertFalse(record.isPassMeasured(1));
        assertTrue(record.isPassMeasured(4));
        assertEquals(512, record.diagnosticCounter(11));
        assertEquals(3, record.diagnosticCounter(12));
        assertEquals(HardwareSnapshot.UNKNOWN, record.hardwareSnapshot());

        double[] exportedTimings = record.passTimingsMs();
        exportedTimings[0] = -1.0;
        assertEquals(0.25, record.passTimingMs(0));

        assertThrows(IllegalArgumentException.class, () -> new FrameTelemetryRecord(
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
                HardwareSnapshot.UNKNOWN
        ));
    }

    @Test
    void hardwareSnapshotExposesUnknownAndValidatesFields() {
        assertEquals("unknown", HardwareSnapshot.UNKNOWN.gpuName());
        assertEquals("OTHER", HardwareSnapshot.UNKNOWN.architectureTier());

        HardwareSnapshot desktop = new HardwareSnapshot(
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
                8
        );
        assertEquals("IMR_DISCRETE", desktop.architectureTier());
        assertEquals(256, desktop.heavyTileChunkQuads());
        assertThrows(NullPointerException.class, () -> new HardwareSnapshot(
                null, 0, "OTHER", "1.2", 0, 32, 0, 0L,
                false, false, false, false, 16, 8, 256, 8, 4
        ));
    }

    @Test
    void controlHostBridgeExposesCutoutLodDefaultsGettersSettersAndBounds() {
        assertTrue(ControlHostBridge.NO_OP.cutoutLodEnabled());
        assertEquals(72, ControlHostBridge.NO_OP.cutoutLodShell1MaxDist());
        assertEquals(44, ControlHostBridge.NO_OP.cutoutLodShell2MaxDist());
        assertEquals(24, ControlHostBridge.NO_OP.cutoutLodShell3MaxDist());
        assertEquals(72, ControlHostBridge.NO_OP.cutoutLodClutterMaxDist());
        assertEquals(16, ControlHostBridge.NO_OP.cutoutLodOpaquePromoMaxPixels());
        assertEquals(1, ControlHostBridge.NO_OP.cutoutLodOverlayCullMaxPixels());

        Map<String, Object> backing = new HashMap<>();
        ControlHostBridge bridge = new ControlHostBridge() {
            @Override
            public DebugViewMode viewMode() {
                return DebugViewMode.SHADED;
            }

            @Override
            public void setViewMode(DebugViewMode mode) {
            }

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
            public Map<String, Object> configValues() {
                return Map.copyOf(backing);
            }

            @Override
            public Map<String, Object> configDefaults() {
                return Map.of();
            }

            @Override
            public boolean applyConfigPatch(Map<String, Object> patch) {
                backing.putAll(patch);
                return true;
            }
        };

        bridge.setCutoutLodEnabled(false);
        bridge.setCutoutLodShell1MaxDist(48);
        bridge.setCutoutLodShell2MaxDist(30);
        bridge.setCutoutLodShell3MaxDist(16);
        bridge.setCutoutLodClutterMaxDist(72);
        bridge.setCutoutLodOpaquePromoMaxPixels(24);
        bridge.setCutoutLodOverlayCullMaxPixels(2);

        assertFalse(bridge.cutoutLodEnabled());
        assertEquals(48, bridge.cutoutLodShell1MaxDist());
        assertEquals(30, bridge.cutoutLodShell2MaxDist());
        assertEquals(16, bridge.cutoutLodShell3MaxDist());
        assertEquals(72, bridge.cutoutLodClutterMaxDist());
        assertEquals(24, bridge.cutoutLodOpaquePromoMaxPixels());
        assertEquals(2, bridge.cutoutLodOverlayCullMaxPixels());

        assertThrows(IllegalArgumentException.class, () -> bridge.setCutoutLodShell1MaxDist(-1));
        assertThrows(IllegalArgumentException.class, () -> bridge.setCutoutLodShell1MaxDist(256));
        assertThrows(IllegalArgumentException.class, () -> bridge.setCutoutLodOpaquePromoMaxPixels(256));
        assertThrows(IllegalArgumentException.class, () -> bridge.setCutoutLodOverlayCullMaxPixels(-1));
    }
}
