package dev.voxelc.adapter.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.world.BlockStateDescriptorBaker;
import dev.voxelc.adapter.world.CowSectionStreamDriver;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * L0 tests for Track {@code U3} {@code FR-2b} {@code K3a} {@code #fence_lod1} sprite baker and
 * unified anti-shimmer physics law {@code d_max = f_y * H_card * clamp(0.72 * opaqueRatio, 0.18,
 * 0.38)}.
 */
final class FenceAntiShimmerPhysicsTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void k3aFencePanelBakerProducesAlphaPreservingMipsAndUnifiedPhysicsMatchesDistanceTargets() {
        FenceLod1SpriteBaker.BakedFencePanel panel =
                FenceLod1SpriteBaker.bakePanel(
                        "minecraft:block/oak_planks", null, 0, 0, 0xFFA2824E);
        assertEquals(
                new VclodCodec.MaterialKey(
                        "minecraft:block/oak_planks#fence_lod1", VclodCodec.MaterialKey.ROLE_SIDE),
                panel.materialKey());
        assertEquals(16, panel.width());
        assertEquals(16, panel.height());
        assertEquals(FenceLod1SpriteBaker.FENCE_PANEL_OPAQUE_RATIO, panel.opaqueRatio(), 1e-6f);
        assertEquals(
                4,
                panel.rgbaMips().length,
                "16x16 panel must generate 4 alpha-preserving mips (8,4,2,1)");

        // Mip 1 (8x8) must preserve alpha-tested coverage (not collapse below 40%!).
        byte[] mip1 = panel.rgbaMips()[0];
        int passed = 0;
        for (int i = 0; i < 64; i++) {
            if ((mip1[i * 4 + 3] & 0xFF) >= 128) {
                passed++;
            }
        }
        assertTrue(
                passed >= 28, "K3a mip-1 coverage must stay non-vanishing, got " + passed + "/64");

        // Unified physics law at 1440p FOV=70 (f_y ≈ 1028.3):
        // Wood fence (opaqueRatio = 0.53125 -> 0.72*0.53125 = 0.3825 -> clamped 0.38): ~380..400m
        // at 1x, ~3.8..4.0km at 10x Spyglass!
        float woodFenceDMax1x =
                MacroCard16.computeFenceAntiShimmerDMax(
                        MacroCard16.DEFAULT_FOCAL_LENGTH_Y_1440P, 1.0f, panel.opaqueRatio());
        assertTrue(
                woodFenceDMax1x >= 380.0f && woodFenceDMax1x <= 400.0f,
                "1x wooden fence anti-shimmer d_max must lie in [380, 400] m, got "
                        + woodFenceDMax1x);
        float woodFenceDMax10x =
                MacroCard16.computeFenceAntiShimmerDMax(
                        MacroCard16.DEFAULT_FOCAL_LENGTH_Y_1440P * 10.0f,
                        1.0f,
                        panel.opaqueRatio());
        assertTrue(
                woodFenceDMax10x >= 3800.0f && woodFenceDMax10x <= 4000.0f,
                "10x Spyglass wooden fence d_max must scale linearly to ~3.8-4.0 km, got "
                        + woodFenceDMax10x);

        // Thin iron bars / chains (opaqueRatio = 0.25..0.34 -> 0.18..0.245): ~185..255m at 1x!
        float thinChainDMax1x =
                MacroCard16.computeFenceAntiShimmerDMax(
                        MacroCard16.DEFAULT_FOCAL_LENGTH_Y_1440P, 1.0f, 0.25f);
        float ironBarDMax1x =
                MacroCard16.computeFenceAntiShimmerDMax(
                        MacroCard16.DEFAULT_FOCAL_LENGTH_Y_1440P, 1.0f, 0.34f);
        assertTrue(
                thinChainDMax1x >= 184.0f && thinChainDMax1x <= 190.0f,
                "Thin chain d_max must lie in ~185m band, got " + thinChainDMax1x);
        assertTrue(
                ironBarDMax1x >= 245.0f && ironBarDMax1x <= 256.0f,
                "Iron bars d_max must lie in ~250m band, got " + ironBarDMax1x);

        // dSurv8 round-trip accuracy within 5%
        int code = MacroCard16.encodeSurvivalDistMeters(woodFenceDMax1x);
        float decoded = MacroCard16.decodeSurvivalDistMeters(code);
        assertTrue(Math.abs(decoded - woodFenceDMax1x) / woodFenceDMax1x < 0.05f);
    }

    @Test
    void blockStateDescriptorBakerWiresWoodenFenceFlagAndFenceLod1MaterialKey() {
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        AtomicInteger synthCount = new AtomicInteger();
        assets.blockMaterials()
                .setSyntheticSpriteIngestionListener(
                        (key, srcSprite, fallbackArgb, w, h, rgba, matId, vars) -> {
                            if (key.endsWith(MacroCard16.FENCE_LOD1_SUFFIX)
                                    && w == 16
                                    && h == 16
                                    && rgba.length == 1024) {
                                synthCount.incrementAndGet();
                            }
                        });
        BlockStateDescriptorTable table =
                BlockStateDescriptorBaker.bakeFromRegistry(
                        assets.blockMaterials(),
                        null,
                        assets.activeStream1LodConfig(),
                        assets.blockStateLookups());

        int oakFenceId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.OAK_FENCE.defaultBlockState());
        assertTrue(
                table.hasFlag(oakFenceId, BlockStateFlagBit.WOODEN_FENCE),
                "Oak fence must carry WOODEN_FENCE flag");
        assertTrue(table.hasFlag(oakFenceId, BlockStateFlagBit.STRUCTURAL_LATTICE));
        int sideMatId = table.sideProxyMaterialId(oakFenceId);
        assertTrue(sideMatId > 0, "Oak fence must register a #fence_lod1 side proxy material ID");
        VclodCodec.MaterialKey stableKey =
                assets.blockMaterials().stableKeyForMaterialId(sideMatId);
        assertTrue(
                stableKey.spriteKey().endsWith(MacroCard16.FENCE_LOD1_SUFFIX),
                "Oak fence side proxy MaterialKey must end with #fence_lod1, got "
                        + stableKey.spriteKey());
        assertTrue(
                synthCount.get() >= 1,
                "Wooden fence baking must emit synthesized 16x16 K3a cutout pixels to Tier-A ingestion listener");
        FenceLod1SpriteBaker.BakedFencePanel baked =
                assets.blockMaterials().bakedFencePanel(stableKey.spriteKey());
        assertTrue(
                baked != null
                        && baked.opaqueRatio() == FenceLod1SpriteBaker.FENCE_PANEL_OPAQUE_RATIO);

        // Verify CowSectionStreamDriver.resolveMaterialAtlasUv returns [0..1] once promoted to
        // Tier-A
        // and advances tierAPromotionEpoch so any Tier-B-meshed MacroCard16 sections refresh
        // cleanly.
        int epochBefore = assets.blockMaterials().tierAPromotionEpoch();
        var entry = assets.blockMaterials().entry(sideMatId);
        assets.blockMaterials()
                .upgradeMaterialToTierA(
                        sideMatId,
                        new int[] {entry.variantOffset()},
                        PackedTextureHandle.tierA(0, 1),
                        PackedTextureHandle.alphaNone(),
                        0,
                        0);
        assertEquals(
                epochBefore + 1,
                assets.blockMaterials().tierAPromotionEpoch(),
                "Promoting Tier-B material to Tier-A must increment tierAPromotionEpoch");
        float[] uv4 = new float[4];
        assertTrue(
                CowSectionStreamDriver.resolveMaterialAtlasUv(
                        assets.blockMaterials(), sideMatId, uv4));
        assertEquals(0.0f, uv4[0], 1e-6f);
        assertEquals(0.0f, uv4[1], 1e-6f);
        assertEquals(1.0f, uv4[2], 1e-6f);
        assertEquals(1.0f, uv4[3], 1e-6f);

        int ironBarsId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.IRON_BARS.defaultBlockState());
        assertFalse(
                table.hasFlag(ironBarsId, BlockStateFlagBit.WOODEN_FENCE),
                "Iron bars must NOT be tagged as WOODEN_FENCE");
        assertTrue(table.hasFlag(ironBarsId, BlockStateFlagBit.STRUCTURAL_LATTICE));
    }
}
