package dev.voxelc.core.lod;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.LodPreset;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.testutil.HardwareProbeFixtures;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 unit tests for {@link LodPresetSolver} verifying auto-seeding of the 4 presets by
 * {@link AdaptiveParameterSolver}, 3-knob synchronization, and {@link LodPreset#CUSTOM} fallback.
 */
final class LodPresetSolverTest {

    @Test
    void adaptiveParameterSolverSeedsAllFourPresetsForGpuHardware() {
        VulkanPhysicalDeviceInfo gtx1070 = HardwareProbeFixtures.pascal1070();
        AdaptiveParameterSolver.SolvedParameters solved = AdaptiveParameterSolver.solve(gtx1070, 1920, 1080);
        HardwareSnapshot hw = solved.toHardwareSnapshot(gtx1070);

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

        ConfigTable vista = AdaptiveParameterSolver.seedPresetLayer(gtx1070, LodPreset.VISTA_2048, 1920, 1080, 16);
        assertEquals(LodPreset.VISTA_2048.ordinal(), vista.getInt(ConfigKey.LOD_PRESET));
        assertEquals(2048, vista.getInt(ConfigKey.HORIZON_MAX_DISTANCE));
        assertEquals(1.0f, vista.getFloat(ConfigKey.QUALITY_ERROR_PX));
        assertEquals(2, vista.getInt(ConfigKey.VEGETATION_QUALITY));

        // 4 GB / TBDR GPUs safely clamp VISTA horizon down from 2048c
        VulkanPhysicalDeviceInfo mali = HardwareProbeFixtures.armMaliTbdr();
        ConfigTable clampedVista = AdaptiveParameterSolver.seedPresetLayer(mali, LodPreset.VISTA_2048, 1920, 1080, 12);
        assertTrue(clampedVista.getInt(ConfigKey.HORIZON_MAX_DISTANCE) <= 256,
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
