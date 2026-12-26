package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.testutil.AllocationAssertions;
import net.minecraft.SharedConstants;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * L0 regression tests for {@link BoundaryFluidAwareView} proving outer-ring L0 ocean chunks
 * suppress exposed vertical {@code water_flow} curtains across unloaded horizontal chunk borders
 * without affecting top surfaces, corner heights, or real waterfalls against resident air.
 */
class BoundaryFluidAwareViewTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void oceanBorderWithUnloadedSouthNeighborCullsSouthWallAndPreservesFlatTopSurface() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        SectionPos secPos = SectionPos.of(48, 3, -38);

        // Ocean filling y = 0..14 with AIR at y = 15; +Z (SOUTH, bit 4) neighbor is UNLOADED.
        int maskSouthUnloaded = 0x3F & ~BoundaryFluidAwareView.MASK_SOUTH;
        CowSectionSnapshot snapshot =
                createOceanSnapshot(secPos, water, air, 14, air, maskSouthUnloaded);
        try {
            BoundaryFluidAwareView view = new BoundaryFluidAwareView();
            view.rebind(secPos, snapshot, snapshot.residentCardinalMask());
            assertTrue(view.hasUnloadedHorizontalBoundary());

            int wx = secPos.minBlockX() + 7;
            int wy = secPos.minBlockY() + 14;
            int wz = secPos.minBlockZ() + 15; // z = 15 border row facing +Z (SOUTH)
            BlockPos borderWaterPos = new BlockPos(wx, wy, wz);
            BlockPos southHaloPos = borderWaterPos.relative(Direction.SOUTH);
            BlockPos aboveBorderPos = borderWaterPos.above();
            BlockPos aboveSouthHaloPos = southHaloPos.above();

            FluidState selfFluid = water.getFluidState();

            // Raw snapshot exposes AIR at +Z -> Vanilla FluidRenderer would emit a vertical water
            // wall!
            assertTrue(
                    FluidRenderer.shouldRenderFace(
                            selfFluid,
                            snapshot.getBlockState(southHaloPos),
                            Direction.SOUTH,
                            snapshot.getFluidState(southHaloPos)),
                    "Sanity check: raw CowSectionSnapshot sees AIR across unloaded +Z and emits a water wall");

            // Wrapped view mirrors border fluid across unloaded +Z -> 0 vertical +Z faces!
            BlockState wrappedSouthState = view.getBlockState(southHaloPos);
            FluidState wrappedSouthFluid = view.getFluidState(southHaloPos);
            assertSame(
                    water,
                    wrappedSouthState,
                    "Unloaded +Z halo query at water row must return border water BlockState");
            assertFalse(
                    FluidRenderer.shouldRenderFace(
                            selfFluid, wrappedSouthState, Direction.SOUTH, wrappedSouthFluid),
                    "Ocean border with unloaded +Z neighbor must emit 0 +Z vertical water faces");

            // Top UP face remains intact!
            assertTrue(
                    FluidRenderer.shouldRenderFace(
                            selfFluid,
                            view.getBlockState(aboveBorderPos),
                            Direction.UP,
                            view.getFluidState(aboveBorderPos)),
                    "Top UP water surface must remain intact at outer ocean border");

            // y+1 query across unloaded +Z (used by FluidRenderer.getHeight) MUST stay AIR so water
            // stays flat!
            assertSame(
                    air,
                    view.getBlockState(aboveSouthHaloPos),
                    "y+1 above water surface across unloaded +Z must remain AIR (no upward corner distortion)");
            assertTrue(view.getFluidState(aboveSouthHaloPos).isEmpty());
        } finally {
            snapshot.release();
        }
    }

    @Test
    void oceanSurfaceAtSectionTopY15PreservesAirAboveAndSubmergedWaterAbove() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        SectionPos secPos = SectionPos.of(10, 3, -10);
        int maskEastUnloaded = 0x3F & ~BoundaryFluidAwareView.MASK_EAST;

        // Case A: Ocean top at y = 15, section above (ly = 16) is AIR.
        CowSectionSnapshot surfaceSnap =
                createOceanSnapshot(secPos, water, air, 15, air, maskEastUnloaded);
        try {
            BoundaryFluidAwareView view = new BoundaryFluidAwareView();
            view.rebind(secPos, surfaceSnap, surfaceSnap.residentCardinalMask());
            BlockPos eastWater =
                    new BlockPos(
                            secPos.minBlockX() + 16,
                            secPos.minBlockY() + 15,
                            secPos.minBlockZ() + 4);
            BlockPos eastAbove = eastWater.above(); // ly = 16
            assertSame(water, view.getBlockState(eastWater));
            assertSame(
                    air,
                    view.getBlockState(eastAbove),
                    "ly=16 above ocean top y=15 must stay AIR when section above is AIR");
        } finally {
            surfaceSnap.release();
        }

        // Case B: Deep submerged section y = 0..15, section above (ly = 16) is WATER.
        CowSectionSnapshot submergedSnap =
                createOceanSnapshot(secPos, water, air, 15, water, maskEastUnloaded);
        try {
            BoundaryFluidAwareView view = new BoundaryFluidAwareView();
            view.rebind(secPos, submergedSnap, submergedSnap.residentCardinalMask());
            BlockPos eastWater =
                    new BlockPos(
                            secPos.minBlockX() + 16,
                            secPos.minBlockY() + 15,
                            secPos.minBlockZ() + 4);
            BlockPos eastAbove = eastWater.above(); // ly = 16
            assertSame(water, view.getBlockState(eastWater));
            assertSame(
                    water,
                    view.getBlockState(eastAbove),
                    "ly=16 above submerged section must mirror WATER from vertical top halo");
        } finally {
            submergedSnap.release();
        }
    }

    @Test
    void waterfallAdjacentToResidentAirStillEmitsVerticalFace() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        SectionPos secPos = SectionPos.of(48, 3, -38);

        // All 4 horizontal neighbors resident (0x3F); +Z neighbor chunk is loaded AIR -> real
        // waterfall!
        CowSectionSnapshot snapshot = createOceanSnapshot(secPos, water, air, 14, air, 0x3F);
        try {
            BoundaryFluidAwareView view = new BoundaryFluidAwareView();
            view.rebind(secPos, snapshot, snapshot.residentCardinalMask());
            assertFalse(view.hasUnloadedHorizontalBoundary());

            BlockPos borderWaterPos =
                    new BlockPos(
                            secPos.minBlockX() + 7,
                            secPos.minBlockY() + 14,
                            secPos.minBlockZ() + 15);
            BlockPos southResidentAir = borderWaterPos.relative(Direction.SOUTH);

            assertSame(air, view.getBlockState(southResidentAir));
            assertTrue(
                    FluidRenderer.shouldRenderFace(
                            water.getFluidState(),
                            view.getBlockState(southResidentAir),
                            Direction.SOUTH,
                            view.getFluidState(southResidentAir)),
                    "Waterfall next to resident air (bit==1) MUST still emit its vertical +Z face");

            // Even when another direction (-X) IS unloaded, resident +Z still delegates directly to
            // AIR!
            int onlyWestUnloaded = 0x3F & ~BoundaryFluidAwareView.MASK_WEST;
            view.rebind(secPos, snapshot, onlyWestUnloaded);
            assertTrue(view.hasUnloadedHorizontalBoundary());
            assertSame(air, view.getBlockState(southResidentAir));
            assertTrue(
                    FluidRenderer.shouldRenderFace(
                            water.getFluidState(),
                            view.getBlockState(southResidentAir),
                            Direction.SOUTH,
                            view.getFluidState(southResidentAir)),
                    "Resident +Z waterfall must stay exposed even when opposite -X chunk is unloaded");
            // Meanwhile unloaded -X IS culled:
            BlockPos westUnloaded =
                    new BlockPos(
                            secPos.minBlockX() - 1,
                            secPos.minBlockY() + 14,
                            secPos.minBlockZ() + 7);
            assertSame(water, view.getBlockState(westUnloaded));
            assertFalse(
                    FluidRenderer.shouldRenderFace(
                            water.getFluidState(),
                            view.getBlockState(westUnloaded),
                            Direction.WEST,
                            view.getFluidState(westUnloaded)),
                    "Unloaded -X ocean border must cull its -X vertical face");
        } finally {
            snapshot.release();
        }
    }

    @Test
    void diagonalCornerOnlyClampsUnloadedAxisPreservingResidentCoastline() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        SectionPos secPos = SectionPos.of(0, 0, 0);

        // +X is RESIDENT and is AIR (coastline at x=16), +Z is UNLOADED.
        int maskSouthUnloaded = 0x3F & ~BoundaryFluidAwareView.MASK_SOUTH;
        BlockAndTintGetter mockRegion =
                new SimpleBlockGetter(pos -> {
                    int lx = pos.getX() - secPos.minBlockX();
                    int ly = pos.getY() - secPos.minBlockY();
                    int lz = pos.getZ() - secPos.minBlockZ();
                    if (lx >= 0 && lx <= 15 && ly == 5 && lz >= 0 && lz <= 15) {
                        return water;
                    }
                    return air;
                });

        BoundaryFluidAwareView view = new BoundaryFluidAwareView();
        view.rebind(secPos, mockRegion, maskSouthUnloaded);
        // Diagonal (16, 5, 16): clamps only Z -> (16, 5, 15) which is resident AIR (coastline
        // preserved).
        assertSame(
                air,
                view.getBlockState(new BlockPos(16, 5, 16)),
                "Diagonal corner with resident +X coastline and unloaded +Z must keep coastline AIR");
        // Cardinal (15, 5, 16): clamps Z -> (15, 5, 15) which is WATER (outer wall culled).
        assertSame(water, view.getBlockState(new BlockPos(15, 5, 16)));
        // When BOTH +X and +Z are unloaded, diagonal (16, 5, 16) clamps to (15, 5, 15) -> WATER!
        view.rebind(secPos, mockRegion, maskSouthUnloaded & ~BoundaryFluidAwareView.MASK_EAST);
        assertSame(
                water,
                view.getBlockState(new BlockPos(16, 5, 16)),
                "Diagonal corner with both +X and +Z unloaded must mirror corner water");
    }

    @Test
    void horizontalMaskBitsMatchQuadDirectionCanonicalIndices() {
        assertEquals(1 << 0, BoundaryFluidAwareView.MASK_EAST);
        assertEquals(1 << 1, BoundaryFluidAwareView.MASK_WEST);
        assertEquals(1 << 4, BoundaryFluidAwareView.MASK_SOUTH);
        assertEquals(1 << 5, BoundaryFluidAwareView.MASK_NORTH);
        assertEquals(
                0, BoundaryFluidAwareView.HORIZONTAL_RESIDENT_MASK & (1 << QuadDirection.UP.dir()));
        assertEquals(
                0,
                BoundaryFluidAwareView.HORIZONTAL_RESIDENT_MASK & (1 << QuadDirection.DOWN.dir()));
    }

    @Test
    void steadyStateBoundaryQueriesAreZeroAllocation() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        SectionPos secPos = SectionPos.of(48, 3, -38);
        int maskSouthUnloaded = 0x3F & ~BoundaryFluidAwareView.MASK_SOUTH;
        CowSectionSnapshot snapshot =
                createOceanSnapshot(secPos, water, air, 14, air, maskSouthUnloaded);
        try {
            BoundaryFluidAwareView view = new BoundaryFluidAwareView();
            view.rebind(secPos, snapshot, snapshot.residentCardinalMask());
            BlockPos southHalo =
                    new BlockPos(
                            secPos.minBlockX() + 7,
                            secPos.minBlockY() + 14,
                            secPos.minBlockZ() + 16);
            BlockPos aboveSouthHalo = southHalo.above();
            AllocationAssertions.assertZeroAllocations(
                    2_000,
                    200,
                    () -> {
                        BlockState s1 = view.getBlockState(southHalo);
                        FluidState f1 = view.getFluidState(southHalo);
                        BlockState s2 = view.getBlockState(aboveSouthHalo);
                        if (s1 != water || f1.isEmpty() || s2 != air) {
                            throw new AssertionError("Unexpected boundary query result");
                        }
                    },
                    "BoundaryFluidAwareView.getBlockState/getFluidState");
        } finally {
            snapshot.release();
        }
    }

    private static CowSectionSnapshot createOceanSnapshot(
            SectionPos secPos,
            BlockState water,
            BlockState air,
            int maxWaterLocalY,
            BlockState topHaloState,
            int residentCardinalMask) {
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        PalettedContainer<BlockState> center = new PalettedContainer<>(air, strategy);
        for (int y = 0; y <= maxWaterLocalY; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    center.set(x, y, z, water);
                }
            }
        }
        @SuppressWarnings("unchecked")
        PalettedContainer<BlockState>[] states = new PalettedContainer[27];
        states[CowSectionSnapshot.neighborIndex(0, 0, 0)] = center;
        if (topHaloState != air) {
            PalettedContainer<BlockState> above = new PalettedContainer<>(topHaloState, strategy);
            states[CowSectionSnapshot.neighborIndex(0, 1, 0)] = above;
        }
        @SuppressWarnings("unchecked")
        PalettedContainerRO<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>[]
                biomes = new PalettedContainerRO[27];
        DataLayer[] sky = new DataLayer[27];
        DataLayer[] blk = new DataLayer[27];
        CowSectionSnapshot base =
                CowSectionSnapshot.fromContainers(
                        secPos.x(),
                        secPos.y(),
                        secPos.z(),
                        -64,
                        384,
                        1L,
                        1L,
                        false,
                        0,
                        states,
                        biomes,
                        sky,
                        blk);
        // Copy center/border/light via package-private constructor with explicit
        // residentCardinalMask.
        BlockState[] border = new BlockState[1736];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                border[768 + (z << 4) + x] = topHaloState;
            }
        }
        byte[] lightHalo = base.packLightGrid().clone();
        base.release();
        return new CowSectionSnapshot(
                secPos.x(),
                secPos.y(),
                secPos.z(),
                -64,
                384,
                1L,
                1L,
                false,
                0,
                residentCardinalMask,
                true,
                CardinalLighting.DEFAULT,
                center,
                border,
                null,
                0,
                0,
                lightHalo);
    }

    private record SimpleBlockGetter(java.util.function.Function<BlockPos, BlockState> lookup)
            implements BlockAndTintGetter {
        @Override
        public BlockState getBlockState(BlockPos pos) {
            return lookup.apply(pos);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return LevelLightEngine.EMPTY;
        }

        @Override
        public int getBrightness(LightLayer layer, BlockPos pos) {
            return 15;
        }

        @Override
        public int getRawBrightness(BlockPos pos, int skyDarken) {
            return 15;
        }

        @Override
        public boolean canSeeSky(BlockPos pos) {
            return true;
        }

        @Override
        public CardinalLighting cardinalLighting() {
            return CardinalLighting.DEFAULT;
        }

        @Override
        public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
            return 0x3F76E4;
        }

        @Override
        public int getHeight() {
            return 384;
        }

        @Override
        public int getMinY() {
            return -64;
        }
    }
}
