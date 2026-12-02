package dev.voxelc.core.config;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.testutil.HardwareProbeFixtures;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TerrainConfigTest {

    @Test
    void initializesWithSpecDefaultsAndEnforcesBounds() {
        TerrainConfig config = new TerrainConfig();

        assertEquals(DebugViewMode.SHADED, config.viewMode());
        assertTrue(config.twoPhaseHiZEnabled());
        assertFalse(config.suppressVanillaFullBlocks());
        assertFalse(config.detailedF3Mode());
        assertEquals(32, config.maxFrustumDistance());
        assertEquals(16, config.outOfFrustumRetentionDistance());
        assertEquals(16, config.maxUploadsPerFrame());
        assertEquals(2_097_152, config.maxSetupQuads());
        assertEquals(0.05f, config.nearEpsilon());
        assertEquals(0.15f, config.bobMargin());
        assertEquals(4_194_304, config.quadArenaCapacitySlots());
        assertEquals(FrameUniformsLayout.MAX_RESIDENT_SECTIONS, config.maxResidentSections());

        assertThrows(IllegalArgumentException.class, () -> config.setMaxFrustumDistance(1));
        assertThrows(IllegalArgumentException.class, () -> config.setMaxFrustumDistance(257));
        assertThrows(IllegalArgumentException.class, () -> config.setOutOfFrustumRetentionDistance(-1));
        assertThrows(IllegalArgumentException.class, () -> config.setOutOfFrustumRetentionDistance(257));
        assertThrows(IllegalArgumentException.class, () -> config.setMaxUploadsPerFrame(0));
        assertThrows(IllegalArgumentException.class, () -> config.setMaxSetupQuads(0));
        assertThrows(IllegalArgumentException.class, () -> config.setMaxSetupQuads(FrameUniformsLayout.MAX_RASTER_QUADS + 1));
        assertThrows(IllegalArgumentException.class, () -> config.setNearEpsilon(0.001f));
        assertThrows(IllegalArgumentException.class, () -> config.setNearEpsilon(1.01f));
        assertThrows(IllegalArgumentException.class, () -> config.setBobMargin(-0.01f));
        assertThrows(IllegalArgumentException.class, () -> config.setBobMargin(1.01f));
        assertThrows(IllegalArgumentException.class, () -> config.setQuadArenaCapacitySlots(0));
        assertThrows(IllegalArgumentException.class, () -> config.setMaxResidentSections(0));
        assertThrows(IllegalArgumentException.class, () -> config.setMaxResidentSections(FrameUniformsLayout.MAX_RESIDENT_SECTIONS + 1));
    }

    @Test
    void appliesAutoBaselineRespectingManualOverridesAndPreservesStartupFieldsOnReset() {
        TerrainConfig config = new TerrainConfig();
        config.setMaxFrustumDistance(64); // manual override

        AdaptiveParameterSolver.SolvedParameters tbdr =
                AdaptiveParameterSolver.solve(HardwareProbeFixtures.armMaliTbdr(), Optional.empty());
        config.applyAutoBaseline(tbdr);

        // Manually overridden runtime field is preserved; non-overridden fields adopt solver baseline
        assertEquals(64, config.maxFrustumDistance());
        assertEquals(tbdr.outOfFrustumRetentionDistance(), config.outOfFrustumRetentionDistance());
        assertEquals(tbdr.maxSetupQuads(), config.maxSetupQuads());
        assertEquals(tbdr.quadArenaCapacitySlots(), config.quadArenaCapacitySlots());
        assertEquals(tbdr.maxResidentSections(), config.maxResidentSections());

        int startupQuadCap = config.quadArenaCapacitySlots();
        int startupMaxSec = config.maxResidentSections();

        config.setViewMode(DebugViewMode.WIREFRAME);
        config.setSuppressVanillaFullBlocks(true);
        config.setTwoPhaseHiZEnabled(false);
        config.setDetailedF3Mode(true);
        config.setNearEpsilon(0.2f);
        config.setBobMargin(0.3f);

        assertTrue(config.isVanillaSuppressionEffective());

        config.resetDefaults();

        assertEquals(DebugViewMode.SHADED, config.viewMode());
        assertTrue(config.twoPhaseHiZEnabled());
        assertFalse(config.suppressVanillaFullBlocks());
        assertFalse(config.detailedF3Mode());
        assertEquals(32, config.maxFrustumDistance());
        assertEquals(16, config.outOfFrustumRetentionDistance());
        assertEquals(2_097_152, config.maxSetupQuads());
        assertEquals(0.05f, config.nearEpsilon());
        assertEquals(0.15f, config.bobMargin());
        // Startup-only fields MUST NOT be reset
        assertEquals(startupQuadCap, config.quadArenaCapacitySlots());
        assertEquals(startupMaxSec, config.maxResidentSections());
    }

    @Test
    void computesEffectiveVanillaSuppressionPerMode() {
        TerrainConfig config = new TerrainConfig();
        assertTrue(config.isVanillaSuppressionEffective());

        config.setViewMode(DebugViewMode.OFF);
        assertFalse(config.isVanillaSuppressionEffective());

        config.setViewMode(DebugViewMode.SHADED);
        assertTrue(config.isVanillaSuppressionEffective());

        config.setViewMode(DebugViewMode.WHITE_AO);
        assertTrue(config.isVanillaSuppressionEffective());

        config.setViewMode(DebugViewMode.TILE_HEATMAP);
        assertFalse(config.isVanillaSuppressionEffective());
        config.setSuppressVanillaFullBlocks(true);
        assertTrue(config.isVanillaSuppressionEffective());

        config.setViewMode(DebugViewMode.OFF);
        assertFalse(config.isVanillaSuppressionEffective());
    }

    @Test
    void applyAutoRenderDistanceSyncsUnlessManuallyOverridden() {
        TerrainConfig config = new TerrainConfig();
        config.applyAutoRenderDistance(12);
        assertEquals(12, config.maxFrustumDistance());

        config.applyAutoRenderDistance(512);
        assertEquals(TerrainConfig.MAX_FRUSTUM_DISTANCE, config.maxFrustumDistance());

        config.setMaxFrustumDistance(48);
        config.applyAutoRenderDistance(16);
        assertEquals(48, config.maxFrustumDistance(),
                "manual maxFrustumDistance override must not be overwritten by auto renderDistance");
    }

    @Test
    void managesCutoutLodDefaultsBoundsPackingAndReset() {
        TerrainConfig config = new TerrainConfig();
        assertTrue(config.cutoutLodEnabled());
        assertEquals(72, config.cutoutLodShell1MaxDist());
        assertEquals(44, config.cutoutLodShell2MaxDist());
        assertEquals(24, config.cutoutLodShell3MaxDist());
        assertEquals(72, config.cutoutLodClutterMaxDist());
        assertEquals(16, config.cutoutLodOpaquePromoMaxPixels());
        assertEquals(1, config.cutoutLodOverlayCullMaxPixels());

        assertEquals(
                FrameUniformsLayout.packCutoutLodDistances(72, 44, 24, 72),
                config.packCutoutLodDistances());
        assertEquals(
                FrameUniformsLayout.packCutoutLodParams(
                        16, 1, FrameUniformsLayout.DEFAULT_DITHER_HALF_BAND_METERS,
                        FrameUniformsLayout.CUTOUT_LOD_FLAG_ENABLE_ALL),
                config.packCutoutLodParams());

        config.setCutoutLodEnabled(false);
        config.setCutoutLodShell1MaxDist(44);
        config.setCutoutLodOpaquePromoMaxPixels(24);
        assertEquals(0, FrameUniformsLayout.decodeCutoutLodFlags(config.packCutoutLodParams()));

        assertThrows(IllegalArgumentException.class, () -> config.setCutoutLodShell1MaxDist(-1));
        assertThrows(IllegalArgumentException.class, () -> config.setCutoutLodShell1MaxDist(256));
        assertThrows(IllegalArgumentException.class, () -> config.setCutoutLodOverlayCullMaxPixels(256));

        config.resetDefaults();
        assertTrue(config.cutoutLodEnabled());
        assertEquals(72, config.cutoutLodShell1MaxDist());
        assertEquals(16, config.cutoutLodOpaquePromoMaxPixels());
    }
}
