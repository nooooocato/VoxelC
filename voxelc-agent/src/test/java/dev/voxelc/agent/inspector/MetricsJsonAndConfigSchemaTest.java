package dev.voxelc.agent.inspector;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        FrameTelemetryRecord offFrame = new FrameTelemetryRecord(
                10L, DebugViewMode.OFF, 16.6667, 1.25,
                0xFFFF, timings, counters, 2.5, 3.0,
                1920, 1080, 100, 128, 0L, true, HardwareSnapshot.UNKNOWN
        );
        String offJson = MetricsJsonSerializer.serializeMetricsPayload(
                offFrame, List.of(offFrame), HardwareSnapshot.UNKNOWN);
        assertTrue(offJson.contains("\"frameIntervalMs\":16.6667"));
        assertTrue(offJson.contains("\"gpuTotalMs\":null"));
        assertTrue(offJson.contains("\"gpuSpanMs\":null"));
        assertTrue(offJson.contains("\"unattributedGpuMs\":null"));
        assertTrue(offJson.contains("\"heaviestTileId\":null"));

        // Active mode with partial measurements: unmeasured pass & unset [15]/[16] -> null; tile 0 preserved
        timings[0] = 0.25;
        counters[16] = 0; // tile 0 is valid!
        FrameTelemetryRecord activeFrame = new FrameTelemetryRecord(
                11L, DebugViewMode.SHADED, 0.0, 1.5,
                1 << 0, timings, counters, 0.25, Double.NaN,
                1920, 1080, 100, 128, 4096L, true, HardwareSnapshot.UNKNOWN
        );
        String activeJson = MetricsJsonSerializer.serializeSample(activeFrame);
        assertTrue(activeJson.contains("\"frameIntervalMs\":null"));
        assertTrue(activeJson.contains("\"gpuTotalMs\":0.25"));
        assertTrue(activeJson.contains("\"gpuSpanMs\":null"));
        assertTrue(activeJson.contains("\"unattributedGpuMs\":null"));
        assertTrue(activeJson.contains("\"minActiveTileQuads\":null"));
        assertTrue(activeJson.contains("\"heaviestTileId\":0"));
        assertTrue(activeJson.contains("\"passTimingsMs\":[0.25,null,"));

        // Unmeasured occupancy counters [15..19] when rasterCountersAvailable == false
        FrameTelemetryRecord noOccupancy = new FrameTelemetryRecord(
                12L, DebugViewMode.SHADED, 8.33, 1.0,
                1 << 0, timings, counters, 0.25, 0.5,
                1920, 1080, 100, 128, 0L, false, HardwareSnapshot.UNKNOWN
        );
        String noOccJson = MetricsJsonSerializer.serializeSample(noOccupancy);
        assertTrue(noOccJson.contains("\"heaviestTileId\":null"));
        assertTrue(noOccJson.contains("\"rasterSharedAtomics\":null"));
        assertTrue(noOccJson.contains("\"subblockSlotsTested\":null"));
    }

    @Test
    void runtimeConfigSchemaValidatesBoundsAndRejectsInvalidJson() {
        Map<String, Object> valid = RuntimeConfigSchema.validateConfigPatch("""
                {
                  "viewMode": "shaded",
                  "twoPhaseHiZEnabled": true,
                  "maxFrustumDistance": 64,
                  "maxSetupQuads": 4194304,
                  "nearEpsilon": 0.05,
                  "bobMargin": 0.15
                }
                """);
        assertEquals(DebugViewMode.SHADED, valid.get("viewMode"));
        assertEquals(true, valid.get("twoPhaseHiZEnabled"));
        assertEquals(64, valid.get("maxFrustumDistance"));
        assertEquals(4_194_304, valid.get("maxSetupQuads"));

        // Rejects nested objects, arrays, nulls, duplicate keys, unknown fields, out-of-bounds, startup-only
        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"nested\":{\"a\":1}}"));
        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"arr\":[1,2]}"));
        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"viewMode\":null}"));
        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"bobMargin\":0.1,\"bobMargin\":0.2}"));
        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"unknownKey\":1}"));
        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"maxFrustumDistance\":512}"));
        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"nearEpsilon\":0.001}"));
        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"maxResidentSections\":16384}"));

        assertFalse(RuntimeConfigSchema.MUTABLE_KEYS.contains("quadArenaCapacitySlots"));
        assertFalse(RuntimeConfigSchema.MUTABLE_KEYS.contains("maxResidentSections"));
    }

    @Test
    void allMutableDefaultValuesPassConfigPatchValidation() {
        Map<String, Object> defaults = RuntimeConfigSchema.defaultValues();
        StringBuilder json = new StringBuilder("{");
        boolean first = true;
        for (String key : RuntimeConfigSchema.MUTABLE_KEYS) {
            assertTrue(defaults.containsKey(key), "Missing default for mutable key: " + key);
            if (!first) {
                json.append(',');
            }
            first = false;
            json.append('"').append(key).append("\":");
            Object val = defaults.get(key);
            if (val instanceof String s) {
                json.append('"').append(s).append('"');
            } else {
                json.append(val);
            }
        }
        json.append('}');

        Map<String, Object> validated = RuntimeConfigSchema.validateConfigPatch(json.toString());
        assertEquals(RuntimeConfigSchema.MUTABLE_KEYS.size(), validated.size());
    }

    @Test
    void cutoutLodRuntimeConfigKeysAreValidatedBoundedAndExposedInConfigResponse() {
        assertTrue(RuntimeConfigSchema.MUTABLE_KEYS.contains("cutoutLodEnabled"));
        assertTrue(RuntimeConfigSchema.MUTABLE_KEYS.contains("cutoutLodShell1MaxDist"));
        assertTrue(RuntimeConfigSchema.MUTABLE_KEYS.contains("cutoutLodShell2MaxDist"));
        assertTrue(RuntimeConfigSchema.MUTABLE_KEYS.contains("cutoutLodShell3MaxDist"));
        assertTrue(RuntimeConfigSchema.MUTABLE_KEYS.contains("cutoutLodClutterMaxDist"));
        assertTrue(RuntimeConfigSchema.MUTABLE_KEYS.contains("cutoutLodOpaquePromoMaxPixels"));
        assertTrue(RuntimeConfigSchema.MUTABLE_KEYS.contains("cutoutLodOverlayCullMaxPixels"));

        Map<String, Object> patch = RuntimeConfigSchema.validateConfigPatch("""
                {
                  "cutoutLodEnabled": false,
                  "cutoutLodShell1MaxDist": 40,
                  "cutoutLodShell2MaxDist": 24,
                  "cutoutLodShell3MaxDist": 14,
                  "cutoutLodClutterMaxDist": 64,
                  "cutoutLodOpaquePromoMaxPixels": 20,
                  "cutoutLodOverlayCullMaxPixels": 2
                }
                """);
        assertEquals(false, patch.get("cutoutLodEnabled"));
        assertEquals(40, patch.get("cutoutLodShell1MaxDist"));
        assertEquals(24, patch.get("cutoutLodShell2MaxDist"));
        assertEquals(14, patch.get("cutoutLodShell3MaxDist"));
        assertEquals(64, patch.get("cutoutLodClutterMaxDist"));
        assertEquals(20, patch.get("cutoutLodOpaquePromoMaxPixels"));
        assertEquals(2, patch.get("cutoutLodOverlayCullMaxPixels"));

        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"cutoutLodEnabled\":1}"));
        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"cutoutLodShell1MaxDist\":256}"));
        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"cutoutLodClutterMaxDist\":-1}"));
        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"cutoutLodOpaquePromoMaxPixels\":256}"));
        assertThrows(RuntimeConfigSchema.ValidationException.class,
                () -> RuntimeConfigSchema.validateConfigPatch("{\"cutoutLodOverlayCullMaxPixels\":-5}"));

        String response = RuntimeConfigSchema.serializeConfigResponse(dev.voxelc.api.ControlHostBridge.NO_OP);
        assertTrue(response.contains("\"cutoutLodShell1MaxDist\":{\"min\":0,\"max\":255}"));
        assertTrue(response.contains("\"cutoutLodOpaquePromoMaxPixels\":{\"min\":0,\"max\":255}"));
        assertTrue(response.contains("\"cutoutLodOverlayCullMaxPixels\":{\"min\":0,\"max\":255}"));
    }
}
