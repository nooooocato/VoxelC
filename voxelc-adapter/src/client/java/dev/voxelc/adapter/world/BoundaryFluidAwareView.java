package dev.voxelc.adapter.world;

import dev.voxelc.schema.layout.QuadDirection;
import java.util.Objects;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

/**
 * Zero-allocation reusable {@link BlockAndTintGetter} wrapper passed to Vanilla {@link
 * net.minecraft.client.renderer.block.FluidRenderer#tesselate} for outer {@code LOD 0} sections
 * that border unloaded horizontal chunks.
 *
 * <p>When Vanilla {@code FluidRenderer} queries an out-of-bounds horizontal halo block ({@code lx <
 * 0 || lx > 15 || lz < 0 || lz > 15}) across an unloaded cardinal direction ({@code
 * (residentCardinalMask & (1 << dir)) == 0}), this view inspects the clamped border cell along the
 * unloaded axis while keeping {@code ly} untouched (preserving vertical air above the water surface
 * so top surfaces remain intact and flat). If the clamped border cell holds a non-empty fluid, its
 * {@link BlockState}/{@link FluidState} is returned so {@code FluidRenderer}:
 *
 * <ol>
 *   <li>culls exposed outer-ring vertical {@code water_flow} curtains (matching {@code
 *       MacroSectionMesher}'s {@code !isNeighborResident(dir)} cull), and
 *   <li>avoids sloping down top water corners into unloaded void edges.
 * </ol>
 *
 * Resident cardinal neighbors ({@code bit == 1}) always delegate directly to the underlying region
 * so real waterfalls and pools adjacent to loaded air keep 100% of their vertical faces.
 */
final class BoundaryFluidAwareView implements BlockAndTintGetter {

    static final int MASK_EAST = 1 << QuadDirection.EAST.dir();
    static final int MASK_WEST = 1 << QuadDirection.WEST.dir();
    static final int MASK_SOUTH = 1 << QuadDirection.SOUTH.dir();
    static final int MASK_NORTH = 1 << QuadDirection.NORTH.dir();
    static final int HORIZONTAL_RESIDENT_MASK = MASK_EAST | MASK_WEST | MASK_SOUTH | MASK_NORTH;

    private BlockAndTintGetter delegate;
    private int minBlockX;
    private int minBlockY;
    private int minBlockZ;
    private int residentCardinalMask = 0x3F;
    private final BlockPos.MutableBlockPos clampedPos = new BlockPos.MutableBlockPos();

    void rebind(SectionPos sectionPos, BlockAndTintGetter delegate, int residentCardinalMask) {
        Objects.requireNonNull(sectionPos, "sectionPos");
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.minBlockX = sectionPos.minBlockX();
        this.minBlockY = sectionPos.minBlockY();
        this.minBlockZ = sectionPos.minBlockZ();
        this.residentCardinalMask = residentCardinalMask & 0x3F;
    }

    void clearTransientRefs() {
        this.delegate = null;
        this.residentCardinalMask = 0x3F;
    }

    /** Returns {@code true} if at least one horizontal cardinal neighbor chunk is unloaded. */
    boolean hasUnloadedHorizontalBoundary() {
        return (residentCardinalMask & HORIZONTAL_RESIDENT_MASK) != HORIZONTAL_RESIDENT_MASK;
    }

    private BlockState resolveUnloadedBoundaryFluidBlock(BlockPos pos) {
        if (pos == null || !hasUnloadedHorizontalBoundary()) {
            return null;
        }
        int lx = pos.getX() - minBlockX;
        int lz = pos.getZ() - minBlockZ;
        boolean unloadedX =
                (lx > 15 && (residentCardinalMask & MASK_EAST) == 0)
                        || (lx < 0 && (residentCardinalMask & MASK_WEST) == 0);
        boolean unloadedZ =
                (lz > 15 && (residentCardinalMask & MASK_SOUTH) == 0)
                        || (lz < 0 && (residentCardinalMask & MASK_NORTH) == 0);
        if (!unloadedX && !unloadedZ) {
            return null;
        }
        int ly = pos.getY() - minBlockY;
        if (ly < -1 || ly > 16) {
            return null;
        }
        int cx = unloadedX ? Math.clamp(lx, 0, 15) : lx;
        int cz = unloadedZ ? Math.clamp(lz, 0, 15) : lz;
        clampedPos.set(minBlockX + cx, pos.getY(), minBlockZ + cz);
        BlockState borderState = delegate.getBlockState(clampedPos);
        return (borderState != null && !borderState.getFluidState().isEmpty()) ? borderState : null;
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        BlockState border = resolveUnloadedBoundaryFluidBlock(pos);
        return border != null ? border : delegate.getBlockState(pos);
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        BlockState border = resolveUnloadedBoundaryFluidBlock(pos);
        return border != null ? border.getFluidState() : delegate.getFluidState(pos);
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos pos) {
        return delegate.getBlockEntity(pos);
    }

    @Override
    public LevelLightEngine getLightEngine() {
        return delegate.getLightEngine();
    }

    @Override
    public int getBrightness(LightLayer layer, BlockPos pos) {
        return delegate.getBrightness(layer, pos);
    }

    @Override
    public int getRawBrightness(BlockPos pos, int skyDarken) {
        return delegate.getRawBrightness(pos, skyDarken);
    }

    @Override
    public boolean canSeeSky(BlockPos pos) {
        return delegate.canSeeSky(pos);
    }

    @Override
    public CardinalLighting cardinalLighting() {
        return delegate.cardinalLighting();
    }

    @Override
    public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
        return delegate.getBlockTint(pos, colorResolver);
    }

    @Override
    public int getHeight() {
        return delegate.getHeight();
    }

    @Override
    public int getMinY() {
        return delegate.getMinY();
    }
}
