package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.meshing.SectionSnapshot;
import java.util.List;
import java.util.Objects;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

/**
 * Adapts Minecraft 26.3's immutable {@link RenderSectionRegion} snapshot into
 * {@link SubchunkExtractor.SubchunkSource} for background section extraction.
 */
public final class MinecraftSubchunkSource implements SubchunkExtractor.SubchunkSource {

    private final SectionPos sectionPos;
    private final RenderSectionRegion region;
    private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

    /**
     * Creates a section source backed by {@code region} at {@code sectionPos}.
     *
     * @param sectionPos section coordinates
     * @param region     immutable 3x3x3 section region snapshot
     */
    public MinecraftSubchunkSource(SectionPos sectionPos, RenderSectionRegion region) {
        this.sectionPos = Objects.requireNonNull(sectionPos, "sectionPos");
        this.region = Objects.requireNonNull(region, "region");
    }

    @Override
    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
        mutablePos.set(
                sectionPos.minBlockX() + x,
                sectionPos.minBlockY() + y,
                sectionPos.minBlockZ() + z);
        BlockState state = region.getBlockState(mutablePos);
        if (state.isAir()) {
            return SubchunkExtractor.BlockClassification.AIR;
        }

        boolean hasBe = state.hasBlockEntity();
        RenderShape shape = state.getRenderShape();
        boolean fullSolid = !hasBe && shape == RenderShape.MODEL && state.isSolidRender();
        boolean lightPermeable = !state.canOcclude();

        FluidState fluid = region.getFluidState(mutablePos);
        FluidQuadExtractor.FluidKind fluidKind = FluidQuadExtractor.FluidKind.NONE;
        float fluidHeight = 0.0f;
        int fluidColor = 0xFFFFFFFF;
        if (!fluid.isEmpty()) {
            boolean isLava = fluid.is(FluidTags.LAVA);
            fluidKind = isLava ? FluidQuadExtractor.FluidKind.LAVA : FluidQuadExtractor.FluidKind.WATER;
            fluidHeight = fluid.getHeight(region, mutablePos);
            fluidColor = isLava ? 0xFFE86A28 : 0xFF3F76E4;
        }

        boolean hasStaticModel = !fullSolid && shape == RenderShape.MODEL;
        float shadeBrightness = fullSolid ? 0.2f : 1.0f;
        return new SubchunkExtractor.BlockClassification(
                fullSolid,
                hasBe,
                fluidKind,
                fluidHeight,
                shadeBrightness,
                lightPermeable,
                hasStaticModel,
                fluidColor);
    }

    @Override
    public int samplePackedLight(int x, int y, int z) {
        mutablePos.set(
                sectionPos.minBlockX() + x,
                sectionPos.minBlockY() + y,
                sectionPos.minBlockZ() + z);
        LevelLightEngine lightEngine = region.getLightEngine();
        int sky = lightEngine.getLayerListener(LightLayer.SKY).getLightValue(mutablePos) & 0xF;
        int block = lightEngine.getLayerListener(LightLayer.BLOCK).getLightValue(mutablePos) & 0xF;
        return (sky << 4) | block;
    }

    @Override
    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(int x, int y, int z, QuadDirection dir) {
        mutablePos.set(
                sectionPos.minBlockX() + x,
                sectionPos.minBlockY() + y,
                sectionPos.minBlockZ() + z);
        BlockState state = region.getBlockState(mutablePos);
        if (state.isAir()) {
            return new SectionSnapshot.FaceMaterial(0, 0, false);
        }
        int blockId = BuiltInRegistries.BLOCK.getId(state.getBlock());
        int materialId = 1 + Math.floorMod(blockId, 255);
        return new SectionSnapshot.FaceMaterial(materialId, 0, false);
    }

    @Override
    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
        return List.of();
    }

    @Override
    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
        return false;
    }
}
