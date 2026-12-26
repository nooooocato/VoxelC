package dev.voxelc.agent.inspector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import java.util.List;
import org.junit.jupiter.api.Test;

class MetricsJsonAndConfigSchemaTest {

    @Test
    void metricsSerializerFormatsFloatsAndSerializesUnmeasuredAndOffModeAsNull() {
        assertEquals("0", MetricsJsonSerializer.formatFloat(Double.NaN));
        assertEquals("0", MetricsJsonSerializer.formatFloat(Double.POSITIVE_INFINITY));
        assertEquals("0", MetricsJsonSerializer.formatFloat(-0.0));
        assertEquals("12.34", MetricsJsonSerializer.formatFloat(12.3400));
        assertEquals("5", MetricsJsonSerializer.formatFloat(5.0000));

        // OFF mode: GPU fields must be JSON null while frameIntervalMs stays numeric
        double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
        int[] counters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
        counters[15] = 0xFFFFFFFF;
        counters[16] = 0xFFFFFFFF;
        FrameTelemetryRecord offFrame =
                new FrameTelemetryRecord(
                        10L,
                        DebugViewMode.OFF,
                        16.6667,
                        1.25,
                        0xFFFF,
                        timings,
                        counters,
                        2.5,
                        3.0,
                        1920,
                        1080,
                        100,
                        128,
                        0L,
                        0,
                        0,
                        0L,
                        true,
                        HardwareSnapshot.UNKNOWN,
                        99,
                        22);
        String offJson =
                MetricsJsonSerializer.serializeMetricsPayload(
                        offFrame, List.of(offFrame), HardwareSnapshot.UNKNOWN);
        assertTrue(offJson.contains("\"frameIntervalMs\":16.6667"));
        assertTrue(offJson.contains("\"gpuTotalMs\":null"));
        assertTrue(offJson.contains("\"gpuSpanMs\":null"));
        assertTrue(offJson.contains("\"unattributedGpuMs\":null"));
        assertTrue(offJson.contains("\"heaviestTileId\":null"));
        assertTrue(offJson.contains("\"dynamicQuadCount\":0"));
        assertTrue(offJson.contains("\"handQuadCount\":0"));
        assertTrue(offJson.contains("\"samplerFilterMinmax\":false"));
        assertTrue(offJson.contains("\"hasPackedDp4a\":false"));

        // Active mode with partial measurements: unmeasured pass & unset [15]/[16] -> null; tile 0
        // preserved
        timings[0] = 0.25;
        counters[16] = 0; // tile 0 is valid!
        HardwareSnapshot minmaxHw =
                new HardwareSnapshot(
                        "NVIDIA GeForce RTX 4090",
                        0x10DE,
                        "IMR_DISCRETE",
                        "1.3.280",
                        128,
                        32,
                        49_152,
                        24L << 30,
                        true,
                        true,
                        true,
                        true,
                        true,
                        true,
                        16,
                        8,
                        256,
                        16,
                        8);
        FrameTelemetryRecord activeFrame =
                new FrameTelemetryRecord(
                        11L,
                        DebugViewMode.SHADED,
                        0.0,
                        1.5,
                        1 << 0,
                        timings,
                        counters,
                        0.25,
                        Double.NaN,
                        1920,
                        1080,
                        100,
                        128,
                        4096L,
                        0,
                        0,
                        0L,
                        true,
                        minmaxHw,
                        321,
                        64);
        String activeJson =
                MetricsJsonSerializer.serializeMetricsPayload(
                        activeFrame, List.of(activeFrame), minmaxHw);
        assertTrue(activeJson.contains("\"frameIntervalMs\":null"));
        assertTrue(activeJson.contains("\"gpuTotalMs\":0.25"));
        assertTrue(activeJson.contains("\"gpuSpanMs\":null"));
        assertTrue(activeJson.contains("\"unattributedGpuMs\":null"));
        assertTrue(activeJson.contains("\"minActiveTileQuads\":null"));
        assertTrue(activeJson.contains("\"heaviestTileId\":0"));
        assertTrue(activeJson.contains("\"passTimingsMs\":[0.25,null,"));
        assertTrue(activeJson.contains("\"dynamicQuadCount\":321"));
        assertTrue(activeJson.contains("\"handQuadCount\":64"));
        assertTrue(activeJson.contains("\"samplerFilterMinmax\":true"));
        assertTrue(activeJson.contains("\"hasPackedDp4a\":true"));
        assertTrue(activeJson.contains("\"passOrdinals\":{\"CLEAR\":0,"));
        assertTrue(activeJson.contains("\"HIZ_BUILD_PASS_A\":5"));
        assertTrue(activeJson.contains("\"HAND_SUBFRAME\":18"));
        assertTrue(activeJson.contains("\"SEED_VANILLA_SOLID\":19"));
        assertTrue(activeJson.contains("\"TILE_CLASSIFY\":20"));
        assertFalse(activeJson.contains("HAND_FAST_"));

        // Unmeasured occupancy counters [15..19] when rasterCountersAvailable == false
        FrameTelemetryRecord noOccupancy =
                new FrameTelemetryRecord(
                        12L,
                        DebugViewMode.SHADED,
                        8.33,
                        1.0,
                        1 << 0,
                        timings,
                        counters,
                        0.25,
                        0.5,
                        1920,
                        1080,
                        100,
                        128,
                        0L,
                        false,
                        HardwareSnapshot.UNKNOWN);
        String noOccJson = MetricsJsonSerializer.serializeSample(noOccupancy);
        assertTrue(noOccJson.contains("\"heaviestTileId\":null"));
        assertTrue(noOccJson.contains("\"rasterSharedAtomics\":null"));
        assertTrue(noOccJson.contains("\"subblockSlotsTested\":null"));

        // Non-finite measured pass timings (NaN / Inf) must serialize as null rather than 0
        double[] nonFiniteTimings = new double[FrameTelemetryRecord.PASS_COUNT];
        nonFiniteTimings[0] = Double.NaN;
        nonFiniteTimings[1] = Double.POSITIVE_INFINITY;
        nonFiniteTimings[2] = 0.75;
        FrameTelemetryRecord nanMeasuredFrame =
                new FrameTelemetryRecord(
                        13L,
                        DebugViewMode.SHADED,
                        8.33,
                        1.0,
                        (1 << 0) | (1 << 1) | (1 << 2),
                        nonFiniteTimings,
                        counters,
                        0.75,
                        1.0,
                        1920,
                        1080,
                        100,
                        128,
                        0L,
                        true,
                        HardwareSnapshot.UNKNOWN);
        String nanJson = MetricsJsonSerializer.serializeSample(nanMeasuredFrame);
        assertTrue(nanJson.contains("\"passTimingsMs\":[null,null,0.75,null,"));
    }

    @Test
    void runtimeConfigSchemaValidatesBoundsAndRejectsInvalidJson() {
        ConfigTable valid =
                RuntimeConfigSchema.validateConfigPatch(
                        """
                        {
                          "viewMode": "shaded",
                          "twoPhaseHiZEnabled": true,
                          "maxFrustumDistance": 64,
                          "maxSetupQuads": 4194304,
                          "nearEpsilon": 0.05,
                          "bobMargin": 0.15
                        }
                        """);
        assertEquals(DebugViewMode.SHADED, valid.getViewMode());
        assertEquals(ConfigKey.LAYER_SESSION, valid.sourceLayer(ConfigKey.VIEW_MODE));
        assertTrue(valid.getBool(ConfigKey.TWO_PHASE_HIZ_ENABLED));
        assertEquals(64, valid.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
        assertEquals(4_194_304, valid.getInt(ConfigKey.MAX_SETUP_QUADS));

        // Rejects nested objects, arrays, nulls, duplicate keys, unknown fields, out-of-bounds,
        // startup-only
        assertThrows(
                RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"nested\":{\"a\":1}}"));
        assertThrows(
                RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"arr\":[1,2]}"));
        assertThrows(
                RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"viewMode\":null}"));
        assertThrows(
                RuntimeConfigSchema.ValidationException.class,
                () ->
                        RuntimeConfigSchema.validateConfigPatch(
                                "{\"bobMargin\":0.1,\"bobMargin\":0.2}"));
        assertThrows(
                RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"unknownKey\":1}"));
        assertThrows(
                RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"maxFrustumDistance\":512}"));
        assertThrows(
                RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"nearEpsilon\":0.001}"));
        assertThrows(
                RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"maxResidentSections\":16384}"));

        assertFalse(RuntimeConfigSchema.MUTABLE_KEYS.contains("quadArenaCapacitySlots"));
        assertFalse(RuntimeConfigSchema.MUTABLE_KEYS.contains("maxResidentSections"));
        assertTrue(RuntimeConfigSchema.STARTUP_ONLY_KEYS.contains("quadArenaCapacitySlots"));
        assertTrue(RuntimeConfigSchema.STARTUP_ONLY_KEYS.contains("maxResidentSections"));
    }

    @Test
    void allMutableDefaultValuesPassConfigPatchValidation() {
        StringBuilder json = new StringBuilder("{");
        boolean first = true;
        int expectedCount = 0;
        for (ConfigKey key : ConfigKey.values()) {
            if (!key.isSessionMutable()) {
                continue;
            }
            expectedCount++;
            if (!first) {
                json.append(',');
            }
            first = false;
            json.append('"').append(key.apiKey()).append("\":");
            switch (key.kind()) {
                case INT -> json.append(key.defaultInt());
                case FLOAT -> json.append(key.defaultFloat());
                case BOOL -> json.append(key.defaultBool());
                case ENUM -> json.append('"').append(key.defaultViewMode().name()).append('"');
            }
        }
        json.append('}');

        ConfigTable validated = RuntimeConfigSchema.validateConfigPatch(json.toString());
        assertEquals(expectedCount, Long.bitCount(validated.presentMask()));
        assertEquals(RuntimeConfigSchema.MUTABLE_KEYS.size(), expectedCount);
    }

    @Test
    void cutoutLodMasterToggleIsValidatedAndExposedInConfigResponse() {
        assertTrue(RuntimeConfigSchema.MUTABLE_KEYS.contains("cutoutLodEnabled"));
        assertFalse(RuntimeConfigSchema.MUTABLE_KEYS.contains("cutoutLodShell1MaxDist"));

        ConfigTable patch =
                RuntimeConfigSchema.validateConfigPatch(
                        """
                        {
                          "cutoutLodEnabled": false
                        }
                        """);
        assertFalse(patch.getBool(ConfigKey.CUTOUT_LOD_ENABLED));

        assertThrows(
                RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"cutoutLodEnabled\":1}"));
        assertThrows(
                RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"cutoutLodShell1MaxDist\":40}"));

        String response = RuntimeConfigSchema.serializeConfigResponse(ControlHostBridge.NO_OP);
        assertTrue(response.contains("\"cutoutLodEnabled\":true"));
        assertFalse(response.contains("cutoutLodShell1MaxDist"));
    }
}
