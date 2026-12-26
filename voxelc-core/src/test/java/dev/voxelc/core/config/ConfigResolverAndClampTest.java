package dev.voxelc.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.GpuArchitectureTier;
import dev.voxelc.core.layout.FrameUniformsLayout;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for pure in-memory {@link ConfigResolver} and 5-ordinal {@link VulkanCapabilityClamp}.
 */
final class ConfigResolverAndClampTest {

    @Test
    void layeredMergeEnforcesPrecedenceAndBlocksPackHijack() {
        ConfigTable[] layers = new ConfigTable[ConfigKey.LAYER_COUNT];

        ConfigTable solver = ConfigTable.emptyLayer();
        solver.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 48, ConfigKey.LAYER_SOLVER);
        solver.setInt(ConfigKey.MAX_RESIDENT_SECTIONS, 8_192, ConfigKey.LAYER_SOLVER);
        layers[ConfigKey.LAYER_SOLVER] = solver;

        ConfigTable pack = ConfigTable.emptyLayer();
        pack.setFloat(ConfigKey.SAMPLER_MIP_LOD_BIAS, -0.5f, ConfigKey.LAYER_PACK);
        pack.setFloat(ConfigKey.MICRO_LOD_SCALE, 1.25f, ConfigKey.LAYER_PACK);
        pack.setFloat(ConfigKey.CLIPMAP_LOD_SCALE, 0.8f, ConfigKey.LAYER_PACK);
        layers[ConfigKey.LAYER_PACK] = pack;

        ConfigTable curator = ConfigTable.emptyLayer();
        curator.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 64, ConfigKey.LAYER_CURATOR);
        curator.setFloat(ConfigKey.MICRO_LOD_SCALE, 1.5f, ConfigKey.LAYER_CURATOR);
        layers[ConfigKey.LAYER_CURATOR] = curator;

        ConfigTable user = ConfigTable.emptyLayer();
        user.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 96, ConfigKey.LAYER_USER);
        layers[ConfigKey.LAYER_USER] = user;

        ConfigTable session = ConfigTable.emptyLayer();
        session.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 128, ConfigKey.LAYER_SESSION);
        layers[ConfigKey.LAYER_SESSION] = session;

        ConfigTable resolved =
                ConfigResolver.resolve(layers, VulkanCapabilityClamp.HardwareLimits.UNCONSTRAINED);
        assertEquals(128, resolved.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
        assertEquals(ConfigKey.LAYER_SESSION, resolved.sourceLayer(ConfigKey.MAX_FRUSTUM_DISTANCE));
        assertEquals(-0.5f, resolved.getFloat(ConfigKey.SAMPLER_MIP_LOD_BIAS));
        assertEquals(ConfigKey.LAYER_PACK, resolved.sourceLayer(ConfigKey.SAMPLER_MIP_LOD_BIAS));
        assertEquals(1.5f, resolved.getFloat(ConfigKey.MICRO_LOD_SCALE));
        assertEquals(ConfigKey.LAYER_CURATOR, resolved.sourceLayer(ConfigKey.MICRO_LOD_SCALE));
        assertEquals(0.8f, resolved.getFloat(ConfigKey.CLIPMAP_LOD_SCALE));
        assertEquals(8_192, resolved.getInt(ConfigKey.MAX_RESIDENT_SECTIONS));
        assertEquals(0L, resolved.clampedMask());
    }

    @Test
    void hardwareClampEnforcesFiveLimitsAndSetsClampedMaskBits() {
        ConfigTable[] layers = new ConfigTable[ConfigKey.LAYER_COUNT];
        ConfigTable user = ConfigTable.emptyLayer();
        user.setInt(ConfigKey.SAMPLER_MAX_ANISOTROPY, 16, ConfigKey.LAYER_USER);
        user.setInt(ConfigKey.MAX_RESIDENT_SECTIONS, 16_384, ConfigKey.LAYER_USER);
        user.setInt(ConfigKey.MAX_SETUP_QUADS, 4_194_304, ConfigKey.LAYER_USER);
        user.setInt(ConfigKey.QUAD_ARENA_CAPACITY_SLOTS, 8_388_608, ConfigKey.LAYER_USER);
        user.setInt(ConfigKey.MESHER_THREADS, 16, ConfigKey.LAYER_USER);
        user.setInt(ConfigKey.TEXTURE_ENCODE_THREADS, 12, ConfigKey.LAYER_USER);
        layers[ConfigKey.LAYER_USER] = user;

        VulkanCapabilityClamp.HardwareLimits limits =
                new VulkanCapabilityClamp.HardwareLimits(4, 8_192, 1_048_576, 4_194_304, 6);
        ConfigTable resolved = ConfigResolver.resolve(layers, limits);

        assertEquals(4, resolved.getInt(ConfigKey.SAMPLER_MAX_ANISOTROPY));
        assertEquals(8_192, resolved.getInt(ConfigKey.MAX_RESIDENT_SECTIONS));
        assertEquals(1_048_576, resolved.getInt(ConfigKey.MAX_SETUP_QUADS));
        assertEquals(4_194_304, resolved.getInt(ConfigKey.QUAD_ARENA_CAPACITY_SLOTS));
        assertEquals(6, resolved.getInt(ConfigKey.MESHER_THREADS));
        assertEquals(6, resolved.getInt(ConfigKey.TEXTURE_ENCODE_THREADS));

        assertTrue(resolved.isClamped(ConfigKey.SAMPLER_MAX_ANISOTROPY));
        assertTrue(resolved.isClamped(ConfigKey.MAX_RESIDENT_SECTIONS));
        assertTrue(resolved.isClamped(ConfigKey.MAX_SETUP_QUADS));
        assertTrue(resolved.isClamped(ConfigKey.QUAD_ARENA_CAPACITY_SLOTS));
        assertTrue(resolved.isClamped(ConfigKey.MESHER_THREADS));
        assertTrue(resolved.isClamped(ConfigKey.TEXTURE_ENCODE_THREADS));
        assertFalse(resolved.isClamped(ConfigKey.MAX_FRUSTUM_DISTANCE));
    }

    @Test
    void solverHelperAppliesBaselineAndCutoutFlagsCorrectly() {
        ConfigTable solverLayer = ConfigTable.emptyLayer();
        AdaptiveParameterSolver.SolvedParameters solved =
                new AdaptiveParameterSolver.SolvedParameters(
                        GpuArchitectureTier.IMR_DISCRETE,
                        32,
                        32,
                        4,
                        16,
                        8,
                        256,
                        16,
                        8,
                        false,
                        6_000_000,
                        3_000_000,
                        12_288,
                        64,
                        32,
                        15);
        ConfigResolver.applyAutoBaseline(solverLayer, solved);
        assertEquals(64, solverLayer.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
        assertEquals(64, solverLayer.getInt(ConfigKey.HORIZON_MAX_DISTANCE));
        assertEquals(32, solverLayer.getInt(ConfigKey.OUT_OF_FRUSTUM_RETENTION_DISTANCE));
        assertEquals(3_000_000, solverLayer.getInt(ConfigKey.MAX_SETUP_QUADS));
        assertEquals(6_000_000, solverLayer.getInt(ConfigKey.QUAD_ARENA_CAPACITY_SLOTS));
        assertEquals(12_288, solverLayer.getInt(ConfigKey.MAX_RESIDENT_SECTIONS));

        // 8 GB+ discrete baseline (maxFrustum=128) must preserve BALANCED_256 default horizon
        // (256c),
        // never silently cutting off persisted 129..256c LOD pages!
        AdaptiveParameterSolver.SolvedParameters solved8Gb =
                new AdaptiveParameterSolver.SolvedParameters(
                        GpuArchitectureTier.IMR_DISCRETE,
                        32,
                        32,
                        4,
                        16,
                        8,
                        256,
                        16,
                        8,
                        false,
                        16_000_000,
                        8_000_000,
                        65_536,
                        128,
                        128,
                        15);
        ConfigResolver.applyAutoBaseline(solverLayer, solved8Gb);
        assertEquals(128, solverLayer.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
        assertEquals(256, solverLayer.getInt(ConfigKey.HORIZON_MAX_DISTANCE));

        // Vanilla RD=16 sync must NEVER shrink a 128-chunk live frustum or 256-chunk horizon;
        // RD=160/300 expand safely!
        ConfigResolver.applyAutoRenderDistance(solverLayer, 16);
        assertEquals(128, solverLayer.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
        assertEquals(128, solverLayer.getInt(ConfigKey.OUT_OF_FRUSTUM_RETENTION_DISTANCE));
        assertEquals(256, solverLayer.getInt(ConfigKey.HORIZON_MAX_DISTANCE));
        ConfigResolver.applyAutoRenderDistance(solverLayer, 160);
        assertEquals(160, solverLayer.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
        assertEquals(160, solverLayer.getInt(ConfigKey.OUT_OF_FRUSTUM_RETENTION_DISTANCE));
        assertEquals(256, solverLayer.getInt(ConfigKey.HORIZON_MAX_DISTANCE));
        ConfigResolver.applyAutoRenderDistance(solverLayer, 300);
        assertEquals(256, solverLayer.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
        assertEquals(256, solverLayer.getInt(ConfigKey.OUT_OF_FRUSTUM_RETENTION_DISTANCE));
        assertEquals(300, solverLayer.getInt(ConfigKey.HORIZON_MAX_DISTANCE));

        ConfigTable table = ConfigTable.defaults();
        int enabledWord = ConfigResolver.packCutoutLodParams(table);
        assertEquals(FrameUniformsLayout.CUTOUT_LOD_FLAG_ENABLE_ALL, (enabledWord >>> 24) & 0xFF);
        table.setBool(ConfigKey.CUTOUT_LOD_ENABLED, false, ConfigKey.LAYER_SESSION);
        int disabledWord = ConfigResolver.packCutoutLodParams(table);
        assertEquals(0, (disabledWord >>> 24) & 0xFF);
    }
}
