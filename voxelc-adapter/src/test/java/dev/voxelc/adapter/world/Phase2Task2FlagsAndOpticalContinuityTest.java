package dev.voxelc.adapter.world;

import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.lod.ClipmapLodManager;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.streaming.ChunkResidencyTable;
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
        assertTrue(BlockStateFlagBit.values().length <= 32, "BlockStateFlagBit must fit inside 32-bit int");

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
        long cutoutLookupsBefore = assetContext.cutoutSpriteMasks().volumetricLookupCount();

        MinecraftSubchunkSource source = new MinecraftSubchunkSource(SectionPos.of(0, 4, 0), snap, assetContext, null);
        SubchunkExtractor.BlockClassification stoneClass = source.classify(1, 1, 1);
        SubchunkExtractor.BlockClassification leavesClass = source.classify(2, 1, 1);

        assertFalse(stoneClass.fullSolidCube(), "Baked CUSTOM_3D_MODEL flag must route full cube off Stream 0");
        assertTrue(stoneClass.hasStaticModel(), "Baked CUSTOM_3D_MODEL flag must route block to Stream 1 static model");
        assertTrue(leavesClass.volumetricCutout(), "Baked VOLUMETRIC_HIGH_FILL_CUTOUT flag must set volumetricCutout");
        assertEquals(customLookupsBefore, assetContext.custom3DModels().lookupCount(),
                "classify() must perform 0 Custom3DModelCache CHM lookups when MODEL_FLAGS_BAKED is set");
        assertEquals(cutoutLookupsBefore, assetContext.cutoutSpriteMasks().volumetricLookupCount(),
                "classify() must perform 0 CutoutSpriteMaskCache volumetric CHM lookups when MODEL_FLAGS_BAKED is set");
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
        assertEquals(1, clipmap.selectSectionLod(lod1Cx, 4, 0, -1));

        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator(1, 16L * 1024 * 1024, 32)) {
            long landKey = ChunkResidencyTable.packSectionPos(lod1Cx, 4, 0);
            int[] quads = new int[]{0x00AA0001, 0x00AA0002};
            int[] pal = new int[]{0xFFFFFFFF};
            // Store BOTH LOD 1 (pure Stream-0 land) and LOD 2 in .vclod cache.
            diskCache.putEntry(new VclodCodec.RegionEntry(landKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(landKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 2L);

            int dispatched = 0;
            for (int f = 0; f < 8 && dispatched == 0; f++) {
                dispatched += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, lod1Cx + 4, 3, clipmap, coordinator,
                        (sx, sy, sz) -> false, diskCache);
            }
            assertEquals(1, dispatched);

            TerrainCoordinator.CompletedSection uploaded = null;
            long deadline = System.currentTimeMillis() + 3000L;
            while (uploaded == null && System.currentTimeMillis() < deadline) {
                var batch = coordinator.drainPendingUploads(4);
                if (!batch.isEmpty()) {
                    uploaded = batch.getFirst();
                } else {
                    Thread.sleep(2L);
                }
            }
            assertTrue(uploaded != null && uploaded.packed() != null);
            assertEquals(1, uploaded.packed().lodLevel(),
                    "Horizon streamer inside R_1 must serve .vclod LOD 1 for pure Stream-0 land instead of forcing LOD 2");
        }
    }
}
