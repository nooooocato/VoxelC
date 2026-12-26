package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.LodPreset;
import org.junit.jupiter.api.Test;

/**
 * L0 unit tests for {@link LodPresetSolver} verifying auto-seeding of the 4 presets bounded by
 * {@link HardwareSnapshot}, 3-knob synchronization, and {@link LodPreset#CUSTOM} fallback.
 */
final class LodPresetSolverTest {

    private static HardwareSnapshot pascal1070Snapshot() {
        return new HardwareSnapshot(
                "NVIDIA GeForce GTX 1070",
                0x10DE,
                "IMR_DISCRETE",
                "1.3.280",
                15,
                32,
                49_152,
                8L << 30,
                true,
                true,
                true,
                true,
                true,
                true,
                16,
                8,
                256,
                12,
                8);
    }

    private static HardwareSnapshot armMaliTbdrSnapshot() {
        return new HardwareSnapshot(
                "ARM Mali-G78",
                0x13B5,
                "TBDR",
                "1.3.250",
                12,
                16,
                32_768,
                3L << 30,
                true,
                false,
                true,
                false,
                false,
                false,
                8,
                4,
                128,
                8,
                4);
    }

    @Test
    void lodPresetSolverSeedsAllFourPresetsForGpuHardware() {
        HardwareSnapshot hw = pascal1070Snapshot();

        ConfigTable perf = ConfigTable.emptyLayer();
        LodPresetSolver.applyPreset(perf, LodPreset.PERFORMANCE, hw, 16, ConfigKey.LAYER_USER);
        assertEquals(LodPreset.PERFORMANCE.ordinal(), perf.getInt(ConfigKey.LOD_PRESET));
        assertEquals(128, perf.getInt(ConfigKey.HORIZON_MAX_DISTANCE));
        assertEquals(2.0f, perf.getFloat(ConfigKey.QUALITY_ERROR_PX));
        assertEquals(0, perf.getInt(ConfigKey.VEGETATION_QUALITY));

        ConfigTable balanced = ConfigTable.emptyLayer();
        LodPresetSolver.applyPreset(balanced, LodPreset.BALANCED_256, hw, 16, ConfigKey.LAYER_USER);
        assertEquals(LodPreset.BALANCED_256.ordinal(), balanced.getInt(ConfigKey.LOD_PRESET));
        assertEquals(256, balanced.getInt(ConfigKey.HORIZON_MAX_DISTANCE));
        assertEquals(1.5f, balanced.getFloat(ConfigKey.QUALITY_ERROR_PX));
        assertEquals(1, balanced.getInt(ConfigKey.VEGETATION_QUALITY));

        ConfigTable epic = ConfigTable.emptyLayer();
        LodPresetSolver.applyPreset(epic, LodPreset.EPIC_1024, hw, 16, ConfigKey.LAYER_USER);
        assertEquals(LodPreset.EPIC_1024.ordinal(), epic.getInt(ConfigKey.LOD_PRESET));
        assertEquals(1024, epic.getInt(ConfigKey.HORIZON_MAX_DISTANCE));
        assertEquals(1.25f, epic.getFloat(ConfigKey.QUALITY_ERROR_PX));
        assertEquals(2, epic.getInt(ConfigKey.VEGETATION_QUALITY));

        ConfigTable vista = LodPresetSolver.seedPresetLayer(hw, LodPreset.VISTA_2048, 16);
        assertEquals(LodPreset.VISTA_2048.ordinal(), vista.getInt(ConfigKey.LOD_PRESET));
        assertEquals(2048, vista.getInt(ConfigKey.HORIZON_MAX_DISTANCE));
        assertEquals(1.0f, vista.getFloat(ConfigKey.QUALITY_ERROR_PX));
        assertEquals(2, vista.getInt(ConfigKey.VEGETATION_QUALITY));

        // 4 GB / TBDR GPUs safely clamp VISTA horizon down from 2048c
        HardwareSnapshot mali = armMaliTbdrSnapshot();
        ConfigTable clampedVista = LodPresetSolver.seedPresetLayer(mali, LodPreset.VISTA_2048, 12);
        assertTrue(
                clampedVista.getInt(ConfigKey.HORIZON_MAX_DISTANCE) <= 256,
                "Sub-4 GiB / TBDR GPUs must safely bound VISTA horizon");
    }

    @Test
    void knobDeviationTransitionsPresetToCustomAutomatically() {
        ConfigTable cfg = ConfigTable.defaults();
        assertEquals(LodPreset.BALANCED_256, LodPresetSolver.inferEffectivePreset(cfg));

        ConfigTable tuned = cfg.copy();
        tuned.setInt(ConfigKey.HORIZON_MAX_DISTANCE, 768, ConfigKey.LAYER_SESSION);
        assertEquals(LodPreset.CUSTOM, LodPresetSolver.inferEffectivePreset(tuned));
    }
}
