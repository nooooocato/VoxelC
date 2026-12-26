package dev.voxelc.adapter.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.adapter.world.BlockStateDescriptorBaker;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.lod.CompiledLodPolicyTable;
import dev.voxelc.lod.LodPolicyCompiler;
import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.Stream1LodConfig;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * L0/L2 tests for Phase 4b Task 2 data-driven 2-tier config ({@link LodConfigLoader}, {@link
 * LodPolicyCompiler} {@code K3b} frontier clamping), alpha-weighted {@code bakedSpriteArgb}, {@link
 * BlockStateFlagBit} bits {@code [24..26]}, {@link MacroCellAggregator} submerged flora &amp; tall
 * vertical ribbon carry, Tier-A-off shader fallback, and sprite-keyed {@code K3a} registration.
 */
final class Stream1DataDrivenConfigTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void twoTierConfigLoadsStream1JsonAndEnforcesK3bFrontierClamping() {
        String tier1Json =
                """
                {
                  "vineMode": "V2_WHOLE_STRAND",
                  "vineChainMeters": 120.0,
                  "distinctGlassInnerMeters": 52.0,
                  "disabledBlocks": ["modid:hero_vine"],
                  "disabledTags": ["#voxelc:keep_forever"],
                  "blockSurvivalMeters": { "modid:banner_post": 140.0 },
                  "tagSurvivalMeters": { "#modid:tall_reeds": 110.0 }
                }
                """;
        Stream1LodConfig tier1Only = LodConfigLoader.parseStream1Json(tier1Json, null);
        assertEquals(
                Stream1LodConfig.VineRetractionMode.V2_WHOLE_STRAND,
                tier1Only.vineRetractionMode());
        assertEquals(120.0f, tier1Only.vineChainMeters(), 1e-4f);
        assertEquals(52.0f, tier1Only.distinctGlassInnerMeters(), 1e-4f);
        assertTrue(tier1Only.isDisabledBlock("modid:hero_vine", Set.of()));
        assertTrue(tier1Only.isDisabledBlock("modid:any", Set.of("#voxelc:keep_forever")));
        assertEquals(
                140.0f,
                tier1Only.resolveSurvivalOverrideMeters("modid:banner_post", Set.of()),
                1e-4f);
        assertEquals(
                110.0f,
                tier1Only.resolveSurvivalOverrideMeters("modid:reed", Set.of("#modid:tall_reeds")),
                1e-4f);

        // Tier-2 policy with violating K3b frontier (holeFillEnd = 0.92 >= shell1Cull = 0.88) MUST
        // clamp!
        LodPolicyCompiler.PolicySpec violating =
                new LodPolicyCompiler.PolicySpec(
                        36.0f,
                        44.0f,
                        32,
                        false,
                        false,
                        false,
                        List.of(),
                        0.78f,
                        0.92f,
                        0.88f,
                        150.0f,
                        Stream1LodConfig.VineRetractionMode.V1_ANCHOR_RETRACT);
        LodPolicyCompiler.CompileResult compiled = LodPolicyCompiler.compile(violating, 12, false);
        CompiledLodPolicyTable policyTable = compiled.table();
        assertTrue(
                policyTable.holeFillEndFraction() < policyTable.shell1CullFraction(),
                "K3b invariant: holeFillEndFraction must be strictly clamped < shell1CullFraction");
        assertTrue(policyTable.holeFillStartFraction() < policyTable.holeFillEndFraction());
        assertFalse(
                compiled.warnings().isEmpty(), "Violating K3b frontier must emit compiler warning");

        // Fuse Tier-1 + Tier-2
        Stream1LodConfig fused = LodConfigLoader.parseStream1Json(tier1Json, policyTable);
        assertEquals(
                Stream1LodConfig.VineRetractionMode.V1_ANCHOR_RETRACT,
                fused.vineRetractionMode(),
                "Tier-2 policy vineMode must take precedence over Tier-1 overlay");
        assertTrue(fused.holeFillEndFraction() < fused.shell1CullFraction());
        assertTrue(fused.shell1BackplateMeters() >= fused.solidifyFarMeters());
    }

    @Test
    void alphaWeightedSpriteArgbIgnoresTransparentTexelsAndComputesTrueMeanRgb() {
        // 4 RGBA texels: 2 transparent (alpha=0, red garbage) + 2 opaque (green 0x00,0xC0,0x40 and
        // 0x00,0x80,0x20)
        byte[] rgba =
                new byte[] {
                    (byte) 255,
                    0,
                    0,
                    0,
                    (byte) 255,
                    0,
                    0,
                    0,
                    0,
                    (byte) 0xC0,
                    (byte) 0x40,
                    (byte) 255,
                    0,
                    (byte) 0x80,
                    (byte) 0x20,
                    (byte) 255
                };
        int argb = BlockStateDescriptorBaker.computeAlphaWeightedSpriteArgb(rgba);
        assertNotEquals(0, argb, "Opaque texels must yield non-zero bakedSpriteArgb");
        assertEquals(
                128,
                (argb >>> 24) & 0xFF,
                "Mean alpha coverage across 2/4 opaque pixels should be 128");
        assertEquals(
                0x00,
                (argb >>> 16) & 0xFF,
                "Transparent red garbage must be excluded by alpha weight");
        assertEquals(0xA0, (argb >>> 8) & 0xFF, "Expected mean green 0xA0");
        assertEquals(0x30, argb & 0xFF, "Expected mean blue 0x30");
    }

    @Test
    void
            descriptorBakerClassifiesPhase4bFlagsAndMacroCellAggregatorBakesShallowFloraAndTallRibbon() {
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        BlockStateDescriptorTable table =
                BlockStateDescriptorBaker.bakeFromRegistry(
                        assets.blockMaterials(),
                        null,
                        assets.activeStream1LodConfig(),
                        assets.blockStateLookups());

        int kelpId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.KELP_PLANT.defaultBlockState());
        int seagrassId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.SEAGRASS.defaultBlockState());
        int tallGrassId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.TALL_GRASS.defaultBlockState());
        int vineId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.VINE.defaultBlockState());
        int leavesId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.OAK_LEAVES.defaultBlockState());
        int copperGrateId =
                Block.BLOCK_STATE_REGISTRY.getId(
                        BuiltInRegistries.BLOCK
                                .getValue(Identifier.withDefaultNamespace("copper_grate"))
                                .defaultBlockState());

        assertTrue(table.hasFlag(kelpId, BlockStateFlagBit.SUBMERGED_FLORA));
        assertTrue(table.hasFlag(seagrassId, BlockStateFlagBit.SUBMERGED_FLORA));
        assertTrue(table.hasFlag(tallGrassId, BlockStateFlagBit.MACRO_VERTICAL_RIBBON));
        assertTrue(table.hasFlag(vineId, BlockStateFlagBit.MACRO_VERTICAL_RIBBON));
        assertTrue(table.hasFlag(leavesId, BlockStateFlagBit.PERFORATED_SOLID));
        assertTrue(table.hasFlag(copperGrateId, BlockStateFlagBit.PERFORATED_SOLID));

        // Verify MacroVoxelDownsampler optical bake for shallow SUBMERGED_FLORA (<= 16 m) vs bare
        // seabed
        // and 2-block MACRO_VERTICAL_RIBBON carry on LOD 1.
        int stoneState = 1;
        int waterState = 2;
        int kelpState = 3;
        int ribbonState = 4;
        BlockStateDescriptorTable.Builder synthBuilder = new BlockStateDescriptorTable.Builder(5);
        synthBuilder.set(
                0,
                BlockStateFlagBit.AIR.mask() | BlockStateFlagBit.LIGHT_PERMEABLE.mask(),
                0,
                0,
                0.0f,
                0,
                0,
                0,
                0xFF000000,
                0.0f,
                0.0f);
        synthBuilder.set(
                stoneState,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.FLUID_SOLID_OCCLUDES.mask(),
                0,
                0,
                1.0f,
                1,
                1,
                0,
                0xFF808080,
                1.0f,
                0.0f);
        synthBuilder.set(
                waterState,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                2,
                2,
                0,
                0xFF3F76E4,
                1.0f,
                0.0f);
        synthBuilder.set(
                kelpState,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.SUBMERGED_FLORA.mask(),
                0,
                0,
                0.74f,
                3,
                3,
                0,
                0xFF28A030,
                1.0f,
                0.0f);
        synthBuilder.set(
                ribbonState,
                BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.LIGHT_PERMEABLE.mask()
                        | BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask()
                        | BlockStateFlagBit.SURFACE_FLORA.mask(),
                0,
                0,
                0.5f,
                4,
                4,
                0,
                0xFF38B828,
                0.8f,
                0.0f);
        BlockStateDescriptorTable synth = synthBuilder.build();

        int[] statesBare = new int[VoxelSectionSnapshot.HALO_VOLUME];
        int[] statesKelp = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                statesBare[VoxelSectionSnapshot.index(x, 0, z)] = stoneState;
                statesKelp[VoxelSectionSnapshot.index(x, 0, z)] = stoneState;
                for (int y = 1; y <= 7; y++) {
                    statesBare[VoxelSectionSnapshot.index(x, y, z)] = waterState;
                    statesKelp[VoxelSectionSnapshot.index(x, y, z)] =
                            (y <= 5) ? kelpState : waterState;
                }
            }
        }
        // Tall 2-block vertical ribbon on stone in column (8..9, y=0..2, z=8..9)
        for (int z = 8; z < 10; z++) {
            for (int x = 8; x < 10; x++) {
                statesKelp[VoxelSectionSnapshot.index(x, 0, z)] = stoneState;
                statesKelp[VoxelSectionSnapshot.index(x, 1, z)] = ribbonState;
                statesKelp[VoxelSectionSnapshot.index(x, 2, z)] = ribbonState;
            }
        }
        VoxelSectionSnapshot snapBare =
                new VoxelSectionSnapshot(
                        0, 3, 0, 1L, 1L, false, 0x3F, true, statesBare, light, biomes);
        VoxelSectionSnapshot snapKelp =
                new VoxelSectionSnapshot(
                        0, 3, 0, 1L, 1L, false, 0x3F, true, statesKelp, light, biomes);

        MacroVoxelDownsampler.DownsampledSection bareLod1 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snapBare,
                        1,
                        synth,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null);
        MacroVoxelDownsampler.DownsampledSection kelpLod1 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snapKelp,
                        1,
                        synth,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null);
        assertTrue(bareLod1.quadCount() > 0 && kelpLod1.quadCount() > 0);
        assertFalse(
                Arrays.equals(bareLod1.packedVoxelQuads(), kelpLod1.packedVoxelQuads()),
                "Shallow SUBMERGED_FLORA (<= 16 m) + 2-block MACRO_VERTICAL_RIBBON must produce distinct LOD 1 optical output");
    }

    @Test
    void shaderDisablesHoleFillWhenTierAOffAndMaterialRegistryGatesPromotedCutoutId()
            throws IOException {
        Path repoRoot = findRepoRoot();
        String qsg =
                Files.readString(
                        repoRoot.resolve(
                                "voxelc-core/src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                qsg.contains("(kEnableTierATextures != 0u)"),
                "quad_setup_general.slang must gate holeFill4 on kEnableTierATextures != 0u so Tier-A-off falls back cleanly");

        BlockMaterialRegistry registry = new BlockMaterialRegistry();
        assertEquals(0, registry.resolvePromotedTierACutoutMaterialId(null));
    }

    private static Path findRepoRoot() {
        Path dir = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 6 && dir != null; i++, dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("settings.gradle"))) {
                return dir;
            }
        }
        throw new IllegalStateException("Could not locate repository root");
    }
}
