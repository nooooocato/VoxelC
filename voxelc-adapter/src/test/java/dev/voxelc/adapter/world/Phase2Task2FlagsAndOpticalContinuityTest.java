package dev.voxelc.adapter.world;

import dev.voxelc.adapter.lod.RadialHorizonQuadtreeStreamer;
import dev.voxelc.adapter.storage.VclodRegionDiskCache;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.lod.ClipmapLodManager;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import dev.voxelc.core.world.BlockStateFlagBit;
import java.nio.file.Path;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 2 (S2) Task 2 adapter tests:
 * (a) reload-baked {@link BlockStateFlagBit#CUSTOM_3D_MODEL} & {@link BlockStateFlagBit#VOLUMETRIC_HIGH_FILL_CUTOUT}
 *     with zero {@code ConcurrentHashMap} lookups in {@link MinecraftSubchunkSource#classify(int, int, int)}, and
 * (c) {@code .vclod} {@code LOD 1} pure Stream-0 horizon lookup + fixed-distance {@code R_1} optical transition.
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
        assertTrue(BlockStateFlagBit.values().length <= 64, "BlockStateFlagBit must fit inside 64-bit long");

        ResourcePackAssetContext assetContext = ResourcePackAssetContext.createDefault();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState();
        int stoneId = Block.BLOCK_STATE_REGISTRY.getId(stone);
        int leavesId = Block.BLOCK_STATE_REGISTRY.getId(leaves);

        // Bake a descriptor table with MODEL_FLAGS_BAKED, marking STONE as CUSTOM_3D_MODEL and
        // OAK_LEAVES as VOLUMETRIC_HIGH_FILL_CUTOUT to prove classify() reads baked bits with 0 CHM lookups.
        int totalStates = Block.BLOCK_STATE_REGISTRY.size();
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(totalStates);
        b.set(stoneId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask()
                        | BlockStateFlagBit.FLUID_SOLID_OCCLUDES.mask()
                        | BlockStateFlagBit.CUSTOM_3D_MODEL.mask()
                        | BlockStateFlagBit.MODEL_FLAGS_BAKED.mask(),
                0, 0, 1.0f, 1, 1, 0, 0xFF808080, 1.0f, 0.0f);
        b.set(leavesId,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                        | BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask()
                        | BlockStateFlagBit.VOLUMETRIC_HIGH_FILL_CUTOUT.mask()
                        | BlockStateFlagBit.MODEL_FLAGS_BAKED.mask(),
                0, 0, 0.7f, 2, 2, 0, 0xFF44AA33, 1.0f, 0.0f);
        assetContext.setBlockStateDescriptors(b.build());

        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        PalettedContainer<BlockState> center = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
        center.set(1, 1, 1, stone);
        center.set(2, 1, 1, leaves);
        PalettedContainer<BlockState>[] states = new PalettedContainer[27];
        states[CowSectionSnapshot.neighborIndex(0, 0, 0)] = center;

        CowSectionSnapshot snap = CowSectionSnapshot.fromContainers(
                0, 4, 0, -64, 384, 1L, 1L, false,
                states, new PalettedContainerRO[27], new DataLayer[27], new DataLayer[27]);

        long customLookupsBefore = assetContext.custom3DModels().lookupCount();

        MinecraftSubchunkSource source = new MinecraftSubchunkSource(SectionPos.of(0, 4, 0), snap, assetContext, null);
        SubchunkExtractor.BlockClassification stoneClass = source.classify(1, 1, 1);
        SubchunkExtractor.BlockClassification leavesClass = source.classify(2, 1, 1);

        assertFalse(stoneClass.fullSolidCube(), "Baked CUSTOM_3D_MODEL flag must route full cube off Stream 0");
        assertTrue(stoneClass.hasStaticModel(), "Baked CUSTOM_3D_MODEL flag must route block to Stream 1 static model");
        assertTrue(leavesClass.volumetricCutout(), "Baked VOLUMETRIC_HIGH_FILL_CUTOUT flag must set volumetricCutout");
        assertEquals(customLookupsBefore, assetContext.custom3DModels().lookupCount(),
                "classify() must perform 0 Custom3DModelCache CHM lookups when MODEL_FLAGS_BAKED is set");
    }

    @Test
    void vclodHorizonPermitsLod1ForPureStream0LandAndDrivesOpticalTransitionAtFixedR1(@TempDir Path tempDir)
            throws Exception {
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384);
        float r0 = clipmap.ringOuterRadiusBlocks(0);
        float r1 = clipmap.ringOuterRadiusBlocks(1);
        assertTrue(r1 > r0, "R_1 must strictly exceed R_0");
        assertTrue(clipmap.isWithinTranslucentOpticalRadius(r1 - 1.0));
        assertFalse(clipmap.isWithinTranslucentOpticalRadius(r1 + 1.0));

        // Choose a chunk strictly inside R_1 (e.g. just beyond R_0 so Clipmap selects LOD 1).
        int lod1Cx = Math.max(2, (int) Math.floor((r0 + 24.0) / 16.0));
        assertEquals(1, clipmap.selectLodWithHysteresis(lod1Cx * 16.0 + 8.0, lod1Cx * 16.0 + 8.0, -1));

        RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
        dev.voxelc.testutil.RecordingArenaPoolBackend backend = new dev.voxelc.testutil.RecordingArenaPoolBackend();
        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             dev.voxelc.core.arena.VmaRegionArena arena =
                     new dev.voxelc.core.arena.VmaRegionArena(backend, 16_384, 1024)) {
            long landKey = PackedNodeKey.packLod0(lod1Cx, 4, 0);
            int[] quads = new int[]{0x00AA0001, 0x00AA0002};
            int[] pal = new int[]{0xFFFFFFFF};
            diskCache.putEntry(new VclodCodec.RegionEntry(landKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            float[] radii = {
                    r0, r1, clipmap.ringOuterRadiusBlocks(2), clipmap.ringOuterRadiusBlocks(3),
                    clipmap.ringOuterRadiusBlocks(4)
            };
            for (int f = 1; f <= 12; f++) {
                streamer.pump(arena, diskCache, radii, (_, _) -> false,
                        0.0, 0.0, 4, lod1Cx + 16, 4, f, 16, 4L * 1024L * 1024L);
            }
            int slot = arena.findSectionSlot(lod1Cx, 4, 0);
            assertTrue(slot >= 0, "Quadtree streamer must install pure-RAM .vclod LOD 1 inside R_1");
            assertEquals(1, arena.sectionLodAtSlot(slot),
                    "Quadtree streamer inside R_1 must serve .vclod LOD 1 for pure Stream-0 land instead of forcing LOD 2");
        }
    }
}
