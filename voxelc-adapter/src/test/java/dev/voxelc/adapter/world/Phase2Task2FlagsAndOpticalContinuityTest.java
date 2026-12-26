package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.lod.AdapterHorizonArenaPort;
import dev.voxelc.adapter.lod.VclodPyramidDataSource;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.control.ColumnEmptyMaskView;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.lod.control.NestedMonotoneResidencyController;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.file.Path;
import net.minecraft.SharedConstants;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Phase 2 (S2) Task 2 adapter tests: (a) reload-baked {@link BlockStateFlagBit#CUSTOM_3D_MODEL} &
 * {@link BlockStateFlagBit#VOLUMETRIC_HIGH_FILL_CUTOUT} with zero {@code ConcurrentHashMap} lookups
 * in {@link MinecraftSubchunkSource#classify(int, int, int)}, and (c) {@code .vclod} {@code LOD 1}
 * pure Stream-0 horizon lookup + fixed-distance {@code R_1} optical transition.
 */
final class Phase2Task2FlagsAndOpticalContinuityTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    @SuppressWarnings("unchecked")
    void classifyUsesBakedBlockStateFlagBitsWithZeroChmLookups() {
        assertTrue(
                BlockStateFlagBit.values().length <= 64,
                "BlockStateFlagBit must fit inside 64-bit long");

        ResourcePackAssetContext assetContext = ResourcePackAssetContext.createDefault();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState();
        int stoneId = Block.BLOCK_STATE_REGISTRY.getId(stone);
        int leavesId = Block.BLOCK_STATE_REGISTRY.getId(leaves);

        // Bake a descriptor table with MODEL_FLAGS_BAKED, marking STONE as CUSTOM_3D_MODEL and
        // OAK_LEAVES as VOLUMETRIC_HIGH_FILL_CUTOUT to prove classify() reads baked bits with 0 CHM
        // lookups.
        int totalStates = Block.BLOCK_STATE_REGISTRY.size();
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(totalStates);
        b.set(
                stoneId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask()
                        | BlockStateFlagBit.FLUID_SOLID_OCCLUDES.mask()
                        | BlockStateFlagBit.CUSTOM_3D_MODEL.mask()
                        | BlockStateFlagBit.MODEL_FLAGS_BAKED.mask(),
                0,
                0,
                1.0f,
                1,
                1,
                0,
                0xFF808080,
                1.0f,
                0.0f);
        b.set(
                leavesId,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                        | BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask()
                        | BlockStateFlagBit.VOLUMETRIC_HIGH_FILL_CUTOUT.mask()
                        | BlockStateFlagBit.MODEL_FLAGS_BAKED.mask(),
                0,
                0,
                0.7f,
                2,
                2,
                0,
                0xFF44AA33,
                1.0f,
                0.0f);
        assetContext.setBlockStateDescriptors(b.build());

        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        PalettedContainer<BlockState> center =
                new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
        center.set(1, 1, 1, stone);
        center.set(2, 1, 1, leaves);
        PalettedContainer<BlockState>[] states = new PalettedContainer[27];
        states[CowSectionSnapshot.neighborIndex(0, 0, 0)] = center;

        CowSectionSnapshot snap =
                CowSectionSnapshot.fromContainers(
                        0,
                        4,
                        0,
                        -64,
                        384,
                        1L,
                        1L,
                        false,
                        states,
                        new PalettedContainerRO[27],
                        new DataLayer[27],
                        new DataLayer[27]);

        long customLookupsBefore = assetContext.custom3DModels().lookupCount();

        MinecraftSubchunkSource source =
                new MinecraftSubchunkSource(SectionPos.of(0, 4, 0), snap, assetContext, null);
        SubchunkExtractor.BlockClassification stoneClass = source.classify(1, 1, 1);
        SubchunkExtractor.BlockClassification leavesClass = source.classify(2, 1, 1);

        assertFalse(
                stoneClass.fullSolidCube(),
                "Baked CUSTOM_3D_MODEL flag must route full cube off Stream 0");
        assertTrue(
                stoneClass.hasStaticModel(),
                "Baked CUSTOM_3D_MODEL flag must route block to Stream 1 static model");
        assertTrue(
                leavesClass.volumetricCutout(),
                "Baked VOLUMETRIC_HIGH_FILL_CUTOUT flag must set volumetricCutout");
        assertEquals(
                customLookupsBefore,
                assetContext.custom3DModels().lookupCount(),
                "classify() must perform 0 Custom3DModelCache CHM lookups when MODEL_FLAGS_BAKED is set");
    }

    @Test
    void vclodHorizonPermitsLod1ForPureStream0LandAndDrivesOpticalTransitionAtFixedR1(
            @TempDir Path tempDir) throws Exception {
        LodDesiredField.CameraFieldInput cam =
                LodDesiredField.CameraFieldInput.standard(
                        0.0, 68.0, 0.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 1440, 4, 32, false, 1.0f, 1);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        assertTrue(radii.r1Blocks() > radii.r0Blocks(), "R_1 must strictly exceed R_0");

        int lod1Cx = Math.max(2, (int) Math.floor((radii.r0Blocks() + 24.0) / 16.0));
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
                VmaRegionArena arena = new VmaRegionArena(backend, 16_384, 1024)) {
            long landKey = PackedNodeKey.packLod0(lod1Cx, 4, 0);
            int[] quads = new int[] {0x00AA0001, 0x00AA0002};
            int[] pal = new int[] {0xFFFFFFFF};
            diskCache.putEntry(
                    new VclodCodec.RegionEntry(
                            landKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    1L);

            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            for (int f = 1; f <= 4; f++) {
                controller.stepFrame(f, cam, ColumnEmptyMaskView.EMPTY, source);
            }
            long tieredL1 = PackedNodeKey.withTier(landKey, ResidencyTier.L1_2M);
            int slot = arena.findNodeSlot(tieredL1);
            assertTrue(
                    slot >= 0,
                    "NestedMonotoneResidencyController must install pure-RAM .vclod LOD 1 inside R_1");
            assertEquals(1, arena.sectionLodAtSlot(slot));
        }
    }
}
