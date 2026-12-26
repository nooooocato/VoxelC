package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.ClientFrameLifecycleBridge;
import dev.voxelc.adapter.TestHostPorts;
import dev.voxelc.adapter.VoxelCClientRuntime;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
import dev.voxelc.lod.CanonicalColumnSectionCarrier;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import net.minecraft.SharedConstants;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Unit tests for Phase 3 ({@code FR-4}) adapter contracts:
 *
 * <ol>
 *   <li>COW {@link PalettedContainer#copy()} isolation and full {@code 18×18×18} {@code ±1}
 *       diagonal-inclusive halo access in {@link CowSectionSnapshot};
 *   <li>{@link CowSectionStreamDriver} boundary neighbor dirtying for {@code 18×18×18} halos;
 *   <li>Parasitic extraction removed from {@code SectionCompilerMixin} / {@link
 *       SectionCompileHooks} while preserving {@code cir.setReturnValue(...)} Vanilla compile
 *       suppression.
 * </ol>
 */
final class CowSnapshotAndStreamingBridgeTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void unbind() {
        ClientFrameLifecycleBridge.bind(null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void cowSectionSnapshotIsolatesSourceMutationsAndCoversAll6Faces12EdgesAnd8DiagonalCorners() {
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState oakLog = Blocks.OAK_LOG.defaultBlockState();
        BlockState diamond = Blocks.DIAMOND_BLOCK.defaultBlockState();
        BlockState gold = Blocks.GOLD_BLOCK.defaultBlockState();

        PalettedContainer<BlockState> liveCenter = new PalettedContainer<>(air, strategy);
        liveCenter.set(0, 0, 0, stone);
        liveCenter.set(15, 15, 15, oakLog);

        // Populate diagonal corner neighbor (-1, -1, -1) at local (15, 15, 15) -> snapshot (-1, -1,
        // -1)
        PalettedContainer<BlockState> liveNegCorner = new PalettedContainer<>(air, strategy);
        liveNegCorner.set(15, 15, 15, diamond);

        // Populate opposite diagonal corner (+1, +1, +1) at local (0, 0, 0) -> snapshot (16, 16,
        // 16)
        PalettedContainer<BlockState> livePosCorner = new PalettedContainer<>(air, strategy);
        livePosCorner.set(0, 0, 0, gold);

        // Populate edge neighbor (+1, 0, -1) at local (0, 7, 15) -> snapshot (16, 7, -1)
        PalettedContainer<BlockState> liveEdge = new PalettedContainer<>(air, strategy);
        liveEdge.set(0, 7, 15, oakLog);

        PalettedContainer<BlockState>[] copiedStates = new PalettedContainer[27];
        copiedStates[CowSectionSnapshot.neighborIndex(0, 0, 0)] = liveCenter.copy();
        copiedStates[CowSectionSnapshot.neighborIndex(-1, -1, -1)] = liveNegCorner.copy();
        copiedStates[CowSectionSnapshot.neighborIndex(1, 1, 1)] = livePosCorner.copy();
        copiedStates[CowSectionSnapshot.neighborIndex(1, 0, -1)] = liveEdge.copy();

        DataLayer liveSky = new DataLayer(0);
        liveSky.set(0, 0, 0, 14);
        DataLayer liveBlock = new DataLayer(0);
        liveBlock.set(0, 0, 0, 9);

        DataLayer[] skyLayers = new DataLayer[27];
        DataLayer[] blockLayers = new DataLayer[27];
        skyLayers[CowSectionSnapshot.neighborIndex(0, 0, 0)] = liveSky.copy();
        blockLayers[CowSectionSnapshot.neighborIndex(0, 0, 0)] = liveBlock.copy();

        PalettedContainerRO<Holder<Biome>>[] biomeLayers = new PalettedContainerRO[27];

        CowSectionSnapshot snapshot =
                CowSectionSnapshot.fromContainers(
                        2,
                        4,
                        -3,
                        -64,
                        384,
                        5L,
                        11L,
                        false,
                        copiedStates,
                        biomeLayers,
                        skyLayers,
                        blockLayers);

        // Mutate live source containers AFTER copy -> snapshot must remain 100% immune (true COW)!
        liveCenter.set(0, 0, 0, air);
        liveNegCorner.set(15, 15, 15, air);
        liveSky.set(0, 0, 0, 0);
        liveBlock.set(0, 0, 0, 0);

        int baseX = 2 * 16;
        int baseY = 4 * 16;
        int baseZ = -3 * 16;
        assertEquals(stone, snapshot.getBlockState(new BlockPos(baseX, baseY, baseZ)));
        assertEquals(
                oakLog, snapshot.getBlockState(new BlockPos(baseX + 15, baseY + 15, baseZ + 15)));
        assertEquals(
                diamond,
                snapshot.getBlockState(new BlockPos(baseX - 1, baseY - 1, baseZ - 1)),
                "(-1,-1,-1) diagonal corner must be preserved lock-free for P3.5 Continuity CTM");
        assertEquals(
                gold,
                snapshot.getBlockState(new BlockPos(baseX + 16, baseY + 16, baseZ + 16)),
                "(16,16,16) diagonal corner must be preserved lock-free for P3.5 Continuity CTM");
        assertEquals(
                oakLog,
                snapshot.getBlockState(new BlockPos(baseX + 16, baseY + 7, baseZ - 1)),
                "(16,7,-1) edge neighbor must be preserved");
        assertEquals(14, snapshot.getBrightness(LightLayer.SKY, new BlockPos(baseX, baseY, baseZ)));
        assertEquals(
                9, snapshot.getBrightness(LightLayer.BLOCK, new BlockPos(baseX, baseY, baseZ)));
        assertEquals((14 << 4) | 9, snapshot.samplePackedLightLocal(0, 0, 0));

        // Materialize pure-Java 18x18x18 core DTO and verify corners & light match 1:1.
        VoxelSectionSnapshot core = snapshot.toCoreSnapshot();
        assertEquals(Block.BLOCK_STATE_REGISTRY.getId(stone), core.blockStateId(0, 0, 0));
        assertEquals(Block.BLOCK_STATE_REGISTRY.getId(diamond), core.blockStateId(-1, -1, -1));
        assertEquals(Block.BLOCK_STATE_REGISTRY.getId(gold), core.blockStateId(16, 16, 16));
        assertEquals(Block.BLOCK_STATE_REGISTRY.getId(oakLog), core.blockStateId(16, 7, -1));
        assertEquals(14, core.skyLight(0, 0, 0));
        assertEquals(9, core.blockLight(0, 0, 0));
    }

    @Test
    void blockDirtyOnCornerBoundaryDirtiesAllEightAdjacentSectionsForHaloCoherence() {
        CowSectionStreamDriver driver = new CowSectionStreamDriver();
        // Block (0, 0, 0) lies at local (0, 0, 0) of section (0, 0, 0) -> touches 8 sections
        // [-1..0]^3!
        driver.onBlockDirty(new BlockPos(0, 0, 0));
        assertEquals(
                8,
                driver.scheduler().residency().dirtyCount(),
                "Corner-boundary edit must mark all 8 touching sections dirty for 18^3 halo CTM/AO");
        assertEquals(
                WorldSectionResidencyTable.STATE_DIRTY,
                driver.scheduler().residency().stateOf(PackedNodeKey.packLod0(-1, -1, -1)));

        driver.onWorldReset();
        // Interior block (8, 8, 8) touches only its own section (0, 0, 0).
        driver.onBlockDirty(new BlockPos(8, 8, 8));
        assertEquals(1, driver.scheduler().residency().dirtyCount());
    }

    @Test
    void radialSeedOffsetsExpandMonotonicallyOutwardAndArchiverPoolScalesToTwoToThreeThreads() {
        long[] offsets = CowSectionStreamDriver.buildRadialOffsets(6);
        assertEquals(13 * 13, offsets.length);
        assertEquals(0, CowSectionStreamDriver.unpackRadialDx(offsets[0], 6));
        assertEquals(0, CowSectionStreamDriver.unpackRadialDz(offsets[0], 6));
        long prevDistSq = -1L;
        for (long packed : offsets) {
            int dx = CowSectionStreamDriver.unpackRadialDx(packed, 6);
            int dz = CowSectionStreamDriver.unpackRadialDz(packed, 6);
            long distSq = (long) dx * dx + (long) dz * dz;
            assertTrue(
                    distSq >= prevDistSq,
                    "seedLoadedChunksOnce radial offsets must be non-decreasing in distance");
            prevDistSq = distSq;
        }

        assertEquals(0, SectionExtractionWorkers.computeDedicatedArchiverThreadCount(1));
        assertEquals(2, SectionExtractionWorkers.computeDedicatedArchiverThreadCount(2));
        assertEquals(2, SectionExtractionWorkers.computeDedicatedArchiverThreadCount(3));
        assertEquals(2, SectionExtractionWorkers.computeDedicatedArchiverThreadCount(4));
        assertEquals(3, SectionExtractionWorkers.computeDedicatedArchiverThreadCount(6));
        assertEquals(3, SectionExtractionWorkers.computeDedicatedArchiverThreadCount(12));
    }

    @Test
    void sectionCompilerMixinStripsParasiticExtractionWhilePreservingCirSuppression()
            throws Exception {
        // Verify SectionCompileHooks physically removed parasitic installCompileHook &
        // SectionCompileListener.
        for (var m : SectionCompileHooks.class.getDeclaredMethods()) {
            assertFalse(
                    "installCompileHook".equals(m.getName()),
                    "Parasitic installCompileHook must be removed from SectionCompileHooks");
            assertFalse(
                    "isSectionKnownNonEmpty".equals(m.getName()),
                    "Legacy knownNonEmptySections accessors must be removed from SectionCompileHooks");
        }
        assertFalse(
                Files.exists(
                        Path.of(
                                "src/client/java/dev/voxelc/adapter/world/HorizonColumnTable.java")),
                "HorizonColumnTable must be physically deleted after SSOT consolidation");
        String mixinSrc =
                Files.readString(
                        Path.of(
                                "src/client/java/dev/voxelc/adapter/mixin/SectionCompilerMixin.java"));
        assertTrue(
                mixinSrc.contains("cancellable = true"),
                "SectionCompilerMixin must preserve cancellable cir hook");

        try (VoxelCClientRuntime rt =
                VoxelCClientRuntime.createForTesting(
                        ConfigTable.defaults(),
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            ClientFrameLifecycleBridge.bind(rt);
            SectionPos pos = SectionPos.of(1, 2, 3);

            // 1. Short-circuit active (SHADED takeover): cir receives lightweight results, 0
            // parasitic jobs queued!
            rt.sectionCompileHooks().setVanillaCompileShortCircuited(true);
            CallbackInfoReturnable<SectionCompiler.Results> cirActive =
                    new CallbackInfoReturnable<>("compile", true);
            ClientFrameLifecycleBridge.onSectionCompile(pos, null, cirActive);
            assertTrue(
                    cirActive.isCancelled(),
                    "cir must cancel Vanilla compile when short-circuit is active");
            assertNotNull(cirActive.getReturnValue(), "cir must supply lightweight Results");
            assertEquals(
                    0,
                    rt.terrainCoordinator().queuedCount(),
                    "SectionCompilerMixin must NOT parasitically enqueue extraction jobs into TerrainCoordinator");

            // 2. Short-circuit released (OFF / F10): cir is NOT cancelled, Vanilla compiles
            // normally!
            rt.sectionCompileHooks().setVanillaCompileShortCircuited(false);
            CallbackInfoReturnable<SectionCompiler.Results> cirOff =
                    new CallbackInfoReturnable<>("compile", true);
            ClientFrameLifecycleBridge.onSectionCompile(pos, null, cirOff);
            assertFalse(
                    cirOff.isCancelled(), "cir must NOT cancel Vanilla compile in OFF/F10 mode");
            assertNull(cirOff.getReturnValue());
            assertEquals(0, rt.terrainCoordinator().queuedCount());
        }
    }

    @Test
    void skyLightResolverHandlesOpenSkyUpwardInheritanceAndNetherNullLayers() {
        // 1. Overworld open sky (all layers at/above sectionY are null) -> sky light == 15!
        DataLayer openSky = CowSectionSnapshot.resolveSkyLayer(true, _ -> null, 4, 19);
        assertNotNull(openSky, "Open-sky Overworld section must resolve to full 15 sky light");
        assertEquals(15, openSky.get(0, 0, 0));
        assertEquals(15, openSky.get(15, 15, 15));

        // 2. Overworld intermediate null section inherits y=0 slice from first non-null DataLayer
        // above!
        DataLayer above = new DataLayer(0);
        above.set(3, 0, 7, 11);
        above.set(3, 5, 7, 2); // non-bottom slice must NOT leak downward
        DataLayer inherited =
                CowSectionSnapshot.resolveSkyLayer(true, y -> y == 6 ? above : null, 4, 19);
        assertNotNull(inherited);
        assertEquals(
                11,
                inherited.get(3, 0, 7),
                "Inherited sky light must extrude y=0 slice across all 16 Y levels");
        assertEquals(11, inherited.get(3, 15, 7));
        assertEquals(0, inherited.get(0, 0, 0));

        // 3. Nether/End (hasSkyLight=false) -> null (sky light 0)
        assertNull(CowSectionSnapshot.resolveSkyLayer(false, _ -> above, 4, 19));
    }

    @Test
    void neighborChunkLoadAndLightUpdateReDirtyTrackedAdjacentSections() {
        CowSectionStreamDriver driver = new CowSectionStreamDriver();
        WorldSectionResidencyTable residency = driver.scheduler().residency();

        // Mark (0, 4, 0) as RESIDENT (simulating already-meshed chunk awaiting neighbor (1, 4, 0)).
        long k0 = PackedNodeKey.packLod0(0, 4, 0);
        long g0 = residency.markSectionDirty(k0, WorldSectionResidencyTable.DIRTY_GEO);
        residency.markInFlight(k0);
        residency.markCompleted(k0, residency.worldEpoch(), g0, (byte) 0, false);
        assertEquals(WorldSectionResidencyTable.STATE_RESIDENT, residency.stateOf(k0));

        // M1: Neighbor chunk (1, 0) loads -> already-resident (0, 4, 0) is automatically
        // re-dirtied!
        driver.onChunkLoaded(null, 1, 0);
        assertEquals(
                WorldSectionResidencyTable.STATE_DIRTY,
                residency.stateOf(k0),
                "Loading neighbor chunk must re-dirty already-resident adjacent chunk sections");

        // Complete (0, 4, 0) again, then fire M4 light update in air section (0, 5, 0) directly
        // above it!
        long g1 = residency.markInFlight(k0);
        residency.markCompleted(k0, residency.worldEpoch(), g1, (byte) 0, false);
        assertEquals(WorldSectionResidencyTable.STATE_RESIDENT, residency.stateOf(k0));

        driver.onLightUpdate(0, 5, 0);
        assertEquals(
                WorldSectionResidencyTable.STATE_UNLOADED,
                residency.stateOf(PackedNodeKey.packLod0(0, 5, 0)),
                "Light update in untracked air section must not insert phantom air sections into residency");
        assertEquals(
                WorldSectionResidencyTable.STATE_DIRTY,
                residency.stateOf(k0),
                "Light update in air section above ground must re-dirty adjacent resident ground section");
        assertTrue((residency.dirtyFlagsOf(k0) & WorldSectionResidencyTable.DIRTY_LIGHT) != 0);
    }

    @Test
    void runtimeChunkLoadedAndUnloadOperateCleanlyWithoutLegacyHorizonStreamer() {
        try (VoxelCClientRuntime rt =
                VoxelCClientRuntime.createForTesting(
                        ConfigTable.defaults(),
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            rt.onChunkLoaded(null, 6, 0);
            assertFalse(rt.framePipeline().isHorizonNearPending());
            rt.onChunkUnload(6, 0);
            assertFalse(rt.framePipeline().isHorizonNearPending());
        }
    }

    @Test
    void readNeighborOctantMaskHandlesFarZOver128WithoutSwappingNyNz() {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable();
        long farLod0Key = PackedNodeKey.packLod0(156, 8, 158);
        table.markSectionDirty(farLod0Key, WorldSectionResidencyTable.DIRTY_GEO);
        long gen = table.markInFlight(farLod0Key);
        table.markCompleted(farLod0Key, table.worldEpoch(), gen, (byte) 0xA5, false);
        table.publishOctantFullOpaque8(farLod0Key, table.worldEpoch(), gen, (byte) 0xA5);
        table.drainPendingWorkerEvents();

        assertEquals(
                0xA5,
                CowSectionStreamDriver.readNeighborOctantMask(table, 156, 8, 158),
                "Far section (x/z > 128 chunks) must look up packed (nx, nz, ny) without triggering ny 8-bit overflow");
        assertEquals(
                0,
                CowSectionStreamDriver.readNeighborOctantMask(table, 156, 8, 159),
                "Unloaded neighbor fallback to nodeShift=1 must use shifted PackedNodeKey.fromSection without throwing");
    }

    @Test
    void resolveTopNonAirSyFindsHighestSolidOrWaterSectionOrUnknown() {
        assertEquals(
                WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y,
                CowSectionStreamDriver.resolveTopNonAirSy(null, -4));
        assertEquals(
                WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y,
                CowSectionStreamDriver.resolveTopNonAirSy(new LevelChunkSection[0], -4));
    }

    @Test
    void cowSectionStreamDriverPublishesOctantOpacityUsingNodeKeyNotVclodKey() throws Exception {
        String driverSrc =
                Files.readString(
                        Path.of(
                                "src/client/java/dev/voxelc/adapter/world/CowSectionStreamDriver.java"));
        assertFalse(
                Pattern.compile("publishOctantFullOpaque8\\s*\\(\\s*vclodKey")
                        .matcher(driverSrc)
                        .find(),
                "CowSectionStreamDriver must pass 55-bit NodeKey (never V4 vclodKey) to publishOctantFullOpaque8");

        WorldSectionResidencyTable table = new WorldSectionResidencyTable();
        long nodeKey = PackedNodeKey.packLod0(-3, -2, 7);
        long mismatchedKey = PackedNodeKey.pack(1, -3, -2, 7);
        assertFalse(
                nodeKey == mismatchedKey,
                "LOD 0 PackedNodeKey and shifted parent key must be distinct");
        table.markSectionDirty(nodeKey, WorldSectionResidencyTable.DIRTY_GEO);
        long gen = table.markInFlight(nodeKey);

        // Publishing with mismatched shifted key does not populate target; publishing with exact
        // PackedNodeKey populates octantOpaqueTable!
        table.publishOctantFullOpaque8(mismatchedKey, table.worldEpoch(), gen, (byte) 0xFF);
        table.drainPendingWorkerEvents();
        assertEquals(0, CowSectionStreamDriver.readNeighborOctantMask(table, -3, -2, 7));

        table.publishOctantFullOpaque8(nodeKey, table.worldEpoch(), gen, (byte) 0xFF);
        table.drainPendingWorkerEvents();
        assertEquals(0xFF, CowSectionStreamDriver.readNeighborOctantMask(table, -3, -2, 7));
    }

    @Test
    @SuppressWarnings("unchecked")
    void liveArchiveLod1SectionUsesCanonicalCarrierForOctantsWaterCarryTombstonesAndHooks(
            @TempDir Path tempDir) {
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState sand = Blocks.SAND.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        BlockState kelp = Blocks.KELP.defaultBlockState();

        int airId = Block.getId(air);
        int stoneId = Block.getId(stone);
        int sandId = Block.getId(sand);
        int waterId = Block.getId(water);
        int kelpId = Block.getId(kelp);
        int tableSize = Math.max(Math.max(stoneId, sandId), Math.max(waterId, kelpId)) + 2;
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(tableSize);
        b.set(
                airId,
                BlockStateFlagBit.AIR.mask() | BlockStateFlagBit.LIGHT_PERMEABLE.mask(),
                0,
                0,
                0.0f,
                0,
                0,
                0,
                0,
                0.0f,
                0.0f);
        b.set(
                stoneId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0,
                0xFF7A7A7A,
                1.0f,
                0.0f);
        b.set(
                sandId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                12,
                12,
                0,
                0xFFE3D295,
                1.0f,
                0.0f);
        b.set(
                waterId,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                20,
                20,
                0,
                0xBC3F76E4,
                1.0f,
                0.0f);
        b.set(
                kelpId,
                BlockStateFlagBit.SUBMERGED_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.40f,
                25,
                25,
                0,
                0xFF2E8B47,
                0.8f,
                0.2f);
        BlockStateDescriptorTable desc = b.build();

        // Build ocean section sy=3 (water y=0..10) + subsurface kelp/sand section sy=2.
        PalettedContainer<BlockState> below1 = new PalettedContainer<>(air, strategy);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (y <= 1) below1.set(x, y, z, sand);
                    else if (x == 5 && z == 5 && y <= 14) below1.set(x, y, z, kelp);
                    else below1.set(x, y, z, water);
                }
            }
        }
        PalettedContainer<BlockState> centerWater = new PalettedContainer<>(air, strategy);
        for (int y = 0; y <= 10; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    centerWater.set(x, y, z, water);
                }
            }
        }
        PalettedContainer<BlockState> octantStone = new PalettedContainer<>(air, strategy);
        for (int y = 0; y < 8; y++) {
            for (int z = 0; z < 8; z++) {
                for (int x = 0; x < 8; x++) {
                    octantStone.set(x, y, z, stone);
                }
            }
        }

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir)) {
            // 1. Live water archival WITHOUT vs WITH below1 ColumnOpticalState + octantFullOpaque8.
            long waterKey = PackedNodeKey.packLod0(2, 3, 2);
            CowSectionSnapshot waterOnly = singleContainerSnapshot(2, 3, 2, centerWater, false);
            CowSectionStreamDriver.archiveLod1Section(
                    waterKey, true, false, waterOnly, desc, diskCache, null);
            VclodCodec.RegionEntry flatWater = diskCache.findSectionInRam(waterKey, (byte) 1);
            assertNotNull(flatWater);
            assertTrue(flatWater.packedVoxelQuads().length > 0);

            CowSectionSnapshot waterWithSeabed =
                    singleContainerSnapshot(2, 3, 2, centerWater, false);
            waterWithSeabed.attachBelowOpticalContainers(below1, null);
            CowSectionStreamDriver.archiveLod1Section(
                    waterKey, true, false, waterWithSeabed, desc, diskCache, null);
            VclodCodec.RegionEntry opticalWater = diskCache.findSectionInRam(waterKey, (byte) 1);
            assertNotNull(opticalWater);
            assertFalse(
                    Arrays.equals(flatWater.packedVoxelQuads(), opticalWater.packedVoxelQuads()),
                    "Live CowSectionStreamDriver archival must carry 24 m submerged seabed/kelp optics");

            // 2. Real octantFullOpaque8 from SectionExtractScratch / canonical carrier.
            long octKey = PackedNodeKey.packLod0(2, 4, 2);
            CowSectionSnapshot octSnap = singleContainerSnapshot(2, 4, 2, octantStone, false);
            CowSectionStreamDriver.archiveLod1Section(
                    octKey, true, false, octSnap, desc, diskCache, null);
            VclodCodec.RegionEntry octEntry = diskCache.findSectionInRam(octKey, (byte) 1);
            assertNotNull(octEntry);
            assertEquals((byte) 0x01, octEntry.octantFullOpaque8());

            // 3. Mandatory TOMBSTONE when centerOnlyAir() after DIRTY_SYNC_EDIT.
            CowSectionSnapshot demolishedAir =
                    singleContainerSnapshot(2, 4, 2, new PalettedContainer<>(air, strategy), true);
            CowSectionStreamDriver.archiveLod1Section(
                    octKey, true, true, demolishedAir, desc, diskCache, null);
            VclodCodec.RegionEntry tombEntry = diskCache.findSectionInRam(octKey, (byte) 1);
            assertNotNull(tombEntry);
            assertTrue(
                    CanonicalColumnSectionCarrier.isTombstone(tombEntry),
                    "Demolished air section must write canonical TOMBSTONE into live LOD 1 cache");
        }
    }

    @SuppressWarnings("unchecked")
    private static CowSectionSnapshot singleContainerSnapshot(
            int sx, int sy, int sz, PalettedContainer<BlockState> center, boolean centerOnlyAir) {
        PalettedContainer<BlockState>[] states = new PalettedContainer[27];
        states[CowSectionSnapshot.neighborIndex(0, 0, 0)] = center;
        DataLayer[] sky = new DataLayer[27];
        DataLayer[] block = new DataLayer[27];
        PalettedContainerRO<Holder<Biome>>[] biomes = new PalettedContainerRO[27];
        return CowSectionSnapshot.fromContainers(
                sx, sy, sz, -64, 384, 1L, 1L, centerOnlyAir, 0, states, biomes, sky, block);
    }

    @Test
    void unloadedHorizontalNeighborLightHaloFallsBackOnSunlitFrontierWithoutCaveLeak() {
        // 1. Sunlit isolated chunk: center (dx=0, dz=0) + west neighbor (dx=-1, dz=0) loaded;
        //    east/north/south/diagonal neighbors are unloaded (chunk == null -> 0x00 in halo).
        byte[] sunlitHalo = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        // Solid cliff at x=15, y=0..9 has 0x00 light; open sky at y=10..16 has sky=15.
        for (int ly = 10; ly <= 16; ly++) {
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    sunlitHalo[VoxelSectionSnapshot.index(lx, ly, lz)] = (byte) (15 << 4);
                }
            }
        }
        // Full-height solid rock column at (x=15, z=0) has sky=0 across y=0..16 (must fall back to
        // centerMaxSky=15).
        for (int ly = 0; ly <= 16; ly++) {
            sunlitHalo[VoxelSectionSnapshot.index(15, ly, 0)] = 0;
        }
        // Loaded west neighbor (dx=-1, dz=0 -> lx=-1) has distinct light sky=7, blk=3 that MUST NOT
        // be overwritten!
        for (int ly = -1; ly <= 16; ly++) {
            for (int lz = 0; lz < 16; lz++) {
                sunlitHalo[VoxelSectionSnapshot.index(-1, ly, lz)] = (byte) ((7 << 4) | 3);
            }
        }
        int loadedCenterAndWest = (1 << 4) | (1 << 3); // (dx=0,dz=0) and (dx=-1,dz=0)
        CowSectionSnapshot.fillUnloadedHorizontalLightHalo(
                sunlitHalo, loadedCenterAndWest, true, true);

        // Unloaded east cliff wall (lx=16, ly=3, lz=5) must get non-zero sky light (no pitch-black
        // wall!)
        int eastCliffLight = sunlitHalo[VoxelSectionSnapshot.index(16, 3, 5)] & 0xFF;
        assertEquals(
                15,
                eastCliffLight >>> 4,
                "Sunlit cliff border facing unloaded east chunk must inherit sky light instead of 0x00");
        // Full-height solid rock column (lx=16, ly=8, lz=0) in sunlit section falls back to
        // centerMaxSky=15
        int eastTallRockLight = sunlitHalo[VoxelSectionSnapshot.index(16, 8, 0)] & 0xFF;
        assertEquals(
                15,
                eastTallRockLight >>> 4,
                "Full-height border column in sunlit section must fall back to centerMaxSky");
        // Unloaded north/south/diagonal corners must also be lit
        assertEquals(15, (sunlitHalo[VoxelSectionSnapshot.index(5, 4, -1)] & 0xFF) >>> 4);
        assertEquals(15, (sunlitHalo[VoxelSectionSnapshot.index(5, 4, 16)] & 0xFF) >>> 4);
        assertEquals(15, (sunlitHalo[VoxelSectionSnapshot.index(16, 4, 16)] & 0xFF) >>> 4);
        // Loaded west neighbor slab MUST remain untouched
        assertEquals(
                (7 << 4) | 3,
                sunlitHalo[VoxelSectionSnapshot.index(-1, 4, 5)] & 0xFF,
                "Loaded horizontal neighbor halo slab must never be overwritten");

        // 2. Dark underground cave section (hasSkyLight=true, centerMaxSky=0): sky MUST remain
        // strictly 0!
        byte[] caveHalo = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        caveHalo[VoxelSectionSnapshot.index(15, 4, 4)] = (byte) 11; // torch block light only, sky=0
        int loadedCenterOnly = 1 << 4;
        CowSectionSnapshot.fillUnloadedHorizontalLightHalo(caveHalo, loadedCenterOnly, true, true);

        for (int ly = -1; ly <= 16; ly++) {
            for (int lz = -1; lz <= 16; lz++) {
                int eastPacked = caveHalo[VoxelSectionSnapshot.index(16, ly, lz)] & 0xFF;
                int westPacked = caveHalo[VoxelSectionSnapshot.index(-1, ly, lz)] & 0xFF;
                assertEquals(
                        0,
                        eastPacked >>> 4,
                        "Dark underground section (centerMaxSky=0) must never leak sky light into unloaded east halo");
                assertEquals(
                        0,
                        westPacked >>> 4,
                        "Dark underground section (centerMaxSky=0) must never leak sky light into unloaded west halo");
            }
        }
        assertEquals(
                11,
                caveHalo[VoxelSectionSnapshot.index(16, 4, 4)] & 0xF,
                "Block light at interior border should carry across unloaded halo");
        assertEquals(
                0,
                caveHalo[VoxelSectionSnapshot.index(16, 10, 10)] & 0xFF,
                "Completely dark cave border must stay 0x00");

        // 3. Nether/End (hasSkyLight=false): unloaded halo must keep sky == 0 even if stray sky
        // bits exist
        byte[] netherHalo = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        netherHalo[VoxelSectionSnapshot.index(15, 5, 5)] = (byte) 12; // glowstone block light
        CowSectionSnapshot.fillUnloadedHorizontalLightHalo(
                netherHalo, loadedCenterOnly, true, false);
        assertEquals(0, (netherHalo[VoxelSectionSnapshot.index(16, 5, 5)] & 0xFF) >>> 4);
        assertEquals(12, netherHalo[VoxelSectionSnapshot.index(16, 5, 5)] & 0xF);
    }

    @Test
    void warmPersistedColumnSkipsProactiveLod1CaptureAndUnchangedOutcomesPreserveL0MaskVersion(
            @TempDir Path tempDir) {
        CowSectionStreamDriver driver = new CowSectionStreamDriver();
        VclodCodec.RegionEntry sample =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(3, 4, 5),
                        (byte) 1,
                        dev.voxelc.schema.visibility.SectionVisibilityBuilder.ALL_VISIBLE,
                        (byte) 0xF0,
                        new int[] {0x01010101, 0x02020202},
                        new int[] {0xFFFFFFFF, 0xFF66AA44},
                        new int[0],
                        (byte) 0x55,
                        new byte[0],
                        false);
        try (VclodRegionDiskCache seed =
                new VclodRegionDiskCache(
                        tempDir, dev.voxelc.adapter.storage.Lz4BlockCompressor.fast())) {
            seed.putColumnAtomic(3, 5, 0, 7, List.of(sample), 1_000L);
            assertTrue(
                    driver.isColumnLod1AlreadyBackedOrPending(seed, 3, 5),
                    "RAM-loaded LOD 1 column must skip proactive capture in O(1)");
            assertFalse(
                    driver.isColumnLod1AlreadyBackedOrPending(seed, 4, 5),
                    "Unbaked column in RAM-loaded region must not be skipped");
            seed.flushAllSync();
        }
        // Reopen cold: region (0, 0) is persisted on disk but NOT loaded in RAM -> must STILL skip
        // proactive capture!
        try (VclodRegionDiskCache reopened =
                new VclodRegionDiskCache(
                        tempDir, dev.voxelc.adapter.storage.Lz4BlockCompressor.fast())) {
            assertTrue(reopened.hasPersistedRegion(0, 0));
            assertFalse(reopened.isRegionLoadedInRam(0, 0));
            assertTrue(
                    driver.isColumnLod1AlreadyBackedOrPending(reopened, 3, 5),
                    "Persisted-on-disk warm region must skip proactive L1 capture (0 us warm-world overhead)");
        }

        // Unchanged upload/eviction outcomes must NOT redundantly bump
        // l0EmptyMaskTable.mutationVersion().
        driver.onSectionUploadOutcome(2, 4, 2, (byte) 0, true, false);
        long verAfterFirstOccupied = driver.l0EmptyMaskTable().mutationVersion();
        driver.onSectionUploadOutcome(2, 4, 2, (byte) 0, true, false);
        assertEquals(
                verAfterFirstOccupied,
                driver.l0EmptyMaskTable().mutationVersion(),
                "Duplicate occupied upload outcome must cause 0 extra l0Mask mutationVersion bumps");

        driver.onSectionUploadOutcome(2, 5, 2, (byte) 0, true, true);
        long verAfterFirstEmpty = driver.l0EmptyMaskTable().mutationVersion();
        driver.onSectionUploadOutcome(2, 5, 2, (byte) 0, true, true);
        assertEquals(
                verAfterFirstEmpty,
                driver.l0EmptyMaskTable().mutationVersion(),
                "Duplicate empty upload outcome must cause 0 extra l0Mask mutationVersion bumps");

        driver.onArenaSectionEvicted(99, 4, 99);
        assertEquals(
                verAfterFirstEmpty,
                driver.l0EmptyMaskTable().mutationVersion(),
                "Evicting an untracked section must cause 0 l0Mask mutationVersion bumps");
    }

    @Test
    void unloadedFrontierUnlitBacklogDrainsCleanlyAndHalfCompiledCornerStaysLod0() {
        CowSectionStreamDriver driver = new CowSectionStreamDriver();
        WorldStreamingScheduler scheduler = driver.scheduler();
        // Match Lane 2 unloadedFrontier pose: (2500.5, 140, 2500.5) -> camSec=(156, 156), RD=8,
        // r0=144m.
        float[] rings = {144.0f, 512.0f, 1024.0f, 2048.0f};
        boolean[] diskBacked = {false};
        scheduler.setColumnLod1BackedPredicate((cx, cz) ->
                !driver.l0EmptyMaskTable().hasAnyOccupiedInColumn(cx, cz) && diskBacked[0]);
        scheduler.setMaxStreamingDistanceSections(9);
        scheduler.updateCamera(2500.5, 140.0, 2500.5, 0.016, rings);

        // 1) Frontier column (152, 164) at exact cheb=8 awaiting light holds unlit backlog pending
        //    so settle waits do not freeze before outer-ring lighting drains.
        driver.enqueueUnlitColumnForTest(152, 164);
        assertTrue(driver.hasUnlitColumnDrainBacklog());
        assertTrue(
                driver.evaluateUnlitBacklogForTest(156, 156, 8, 64, (_, _) -> false),
                "Fresh cheb=8 frontier column awaiting skylight must hold drain backlog pending");
        assertFalse(
                driver.evaluateUnlitBacklogForTest(
                        156, 156, 8, 64, (cx, cz) -> cx == 152 && cz == 164),
                "Once cheb=8 frontier column becomes light-ready and drains, backlog clears cleanly");
        assertFalse(driver.hasUnlitColumnDrainBacklog());

        // 2) Burst > cap ready columns holds backlog pending until the next frame drains the
        // remainder.
        for (int i = 0; i < 20; i++) {
            driver.enqueueUnlitColumnForTest(150 + i, 160);
        }
        assertTrue(
                driver.evaluateUnlitBacklogForTest(156, 156, 8, 16, (_, _) -> true),
                "Hitting the per-frame drain cap with remaining columns must keep backlog pending");
        assertFalse(
                driver.evaluateUnlitBacklogForTest(156, 156, 8, 16, (_, _) -> true),
                "Second frame draining the remaining 4 columns clears backlog");

        // 3) Permanently unlit boundary column expires after 120 steps (never deadlocks
        // waitForPendingZero).
        driver.enqueueUnlitColumnForTest(152, 164);
        boolean stillPending = true;
        for (int step = 0; step < 125; step++) {
            stillPending = driver.evaluateUnlitBacklogForTest(156, 156, 8, 64, (_, _) -> false);
        }
        assertFalse(
                stillPending, "Stuck unlit column must time out cleanly after bounded wait steps");

        // 4) Unbacked corner (152, 164) (cheb=8, dist=144.75m > r0=144m): once top section sy=5
        // uploads at L0,
        //    even if proactive L1 archiving populates diskBacked=true mid-column, remaining
        // subsurface sy=4
        //    must STILL schedule at targetLod=0 (never abandoned as EMPTY L1 creating a 52px
        // interior hole!).
        driver.seedColumnEmptyMaskOnLightReady(
                152,
                164,
                -4,
                new boolean[] {
                    false, false, false, false, false, false, false, false, false, false, true, true
                });
        assertFalse(
                driver.l0EmptyMaskTable().hasAnyOccupiedInColumn(152, 164),
                "Air-only mask seeding must not mark column occupied before L0 geometry uploads");
        driver.onSectionUploadOutcome(152, 5, 164, (byte) 0, true, false);
        assertTrue(driver.l0EmptyMaskTable().hasAnyOccupiedInColumn(152, 164));

        diskBacked[0] = true;
        assertEquals(
                0,
                scheduler.currentTargetLodForSection(152, 4, 164, -1),
                "Half-compiled L0 corner column must keep remaining subsurface sections at targetLod=0");

        driver.onChunkUnload(152, 164);
        assertFalse(driver.l0EmptyMaskTable().hasAnyOccupiedInColumn(152, 164));
        assertEquals(
                1,
                scheduler.currentTargetLodForSection(152, 4, 164, -1),
                "After unload clears L0 occupancy, backed corner cleanly returns to targetLod=1");
    }

    @Test
    void unpackCenter4096MatchesGetAtAcross4Bit5BitAndUniformContainers() {
        var strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        BlockState[] distinct = {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.OAK_PLANKS.defaultBlockState(),
            Blocks.COBBLESTONE.defaultBlockState(),
            Blocks.SAND.defaultBlockState(),
            Blocks.GRAVEL.defaultBlockState(),
            Blocks.GOLD_ORE.defaultBlockState(),
            Blocks.IRON_ORE.defaultBlockState(),
            Blocks.COAL_ORE.defaultBlockState(),
            Blocks.OAK_LOG.defaultBlockState(),
            Blocks.GLASS.defaultBlockState(),
            Blocks.LAPIS_ORE.defaultBlockState(),
            Blocks.SANDSTONE.defaultBlockState(),
            Blocks.CLAY.defaultBlockState(),
            Blocks.GOLD_BLOCK.defaultBlockState(),
            Blocks.IRON_BLOCK.defaultBlockState(),
            Blocks.BRICKS.defaultBlockState(),
            Blocks.OBSIDIAN.defaultBlockState()
        };
        // 1. 4-bit (<=16 states) and 5-bit (>16 states) RawCenterSnapshot parity across all 4,096
        // voxels
        for (int paletteCount : new int[] {6, distinct.length}) {
            PalettedContainer<BlockState> container =
                    new PalettedContainer<>(distinct[0], strategy);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int pick = ((x * 7) + (z * 13) + (y * 19)) % paletteCount;
                        container.set(x, y, z, distinct[pick]);
                    }
                }
            }
            PalettedSectionFastReader.RawCenterSnapshot raw =
                    PalettedSectionFastReader.tryCaptureCenter(container);
            assertNotNull(raw);
            try {
                BlockState[] unpacked = new BlockState[4096];
                raw.unpackCenter4096(unpacked);
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            int idx = (y << 8) | (z << 4) | x;
                            assertEquals(
                                    container.get(x, y, z),
                                    unpacked[idx],
                                    "unpackCenter4096 mismatch at ("
                                            + x
                                            + ","
                                            + y
                                            + ","
                                            + z
                                            + ") palette="
                                            + paletteCount);
                        }
                    }
                }
            } finally {
                raw.release();
            }
        }
        // 2. Uniform container parity
        PalettedContainer<BlockState> uniform =
                new PalettedContainer<>(Blocks.STONE.defaultBlockState(), strategy);
        PalettedSectionFastReader.RawCenterSnapshot rawUni =
                PalettedSectionFastReader.tryCaptureCenter(uniform);
        assertNotNull(rawUni);
        try {
            assertTrue(rawUni.isUniform());
            BlockState[] unpacked = new BlockState[4096];
            rawUni.unpackCenter4096(unpacked);
            assertEquals(Blocks.STONE.defaultBlockState(), unpacked[0]);
            assertEquals(Blocks.STONE.defaultBlockState(), unpacked[4095]);
        } finally {
            rawUni.release();
        }
    }

    @Test
    void scalableLuxUnlitNullSkyColumnIsRejectedUntilSkyLayerPopulates() {
        DataLayer litSurface = new DataLayer(0);
        litSurface.set(0, 15, 0, 15);
        DataLayer zeroAbove = new DataLayer(0);

        // 1. ScalableLux INIT_STATE_NULL race: lightOnInColumn=true, occluding terrain present,
        //    but ALL sky DataLayers in [minSectionY..topNonAirSy] return null -> MUST return false!
        assertFalse(
                CowSectionLightHaloPacker.isColumnLightReady(
                        true, true, -4, 19, 4, true, _ -> null),
                "Unlit ScalableLux column with occluding terrain and all-null sky layers must NOT be ready");
        assertFalse(
                CowSectionLightHaloPacker.isColumnLightReady(
                        true, true, -4, 19, 19, true, _ -> null),
                "Unlit ScalableLux column reaching maxSectionY with all-null sky layers must NOT be ready");

        // 2. Once surface section sy=4 has a non-null DataLayer (and sy=5 is null or non-zero) ->
        // ready!
        assertTrue(
                CowSectionLightHaloPacker.isColumnLightReady(
                        true, true, -4, 19, 4, true, sy -> sy == 4 ? litSurface : null),
                "Lit column with non-null surface sky DataLayer must be ready");

        // 3. Above-surface section filled with uniform 0 sky light still rejects (vanilla unlit sky
        // guard).
        assertFalse(
                CowSectionLightHaloPacker.isColumnLightReady(
                        true,
                        true,
                        -4,
                        19,
                        4,
                        true,
                        sy -> sy == 5 ? zeroAbove : (sy == 4 ? litSurface : null)),
                "Column whose open-sky section above topNonAirSy is uniform 0 must NOT be ready");

        // 4. Glass-only skyblock (no occluding blocks) and Nether/End (hasSkyLight=false) stay
        // ready.
        assertTrue(
                CowSectionLightHaloPacker.isColumnLightReady(
                        true, true, -4, 19, 4, false, _ -> null));
        assertTrue(
                CowSectionLightHaloPacker.isColumnLightReady(
                        false, true, -4, 19, 4, true, _ -> null));
        assertFalse(
                CowSectionLightHaloPacker.isColumnLightReady(
                        true, false, -4, 19, 4, true, sy -> litSurface));
    }

    @Test
    void bedrockSubFloorSkyLightNeverLeaksFullFifteenWhenNull() {
        LayerLightEventListener allNullSky =
                new LayerLightEventListener() {
                    @Override
                    public DataLayer getDataLayerData(SectionPos pos) {
                        return null;
                    }

                    @Override
                    public int getLightValue(BlockPos pos) {
                        return 0;
                    }

                    @Override
                    public void checkBlock(BlockPos pos) {}

                    @Override
                    public boolean hasLightWork() {
                        return false;
                    }

                    @Override
                    public int runLightUpdates() {
                        return 0;
                    }

                    @Override
                    public void setLightEnabled(
                            net.minecraft.world.level.ChunkPos pos, boolean enabled) {}

                    @Override
                    public void propagateLightSources(net.minecraft.world.level.ChunkPos pos) {}

                    @Override
                    public void updateSectionStatus(SectionPos pos, boolean isEmpty) {}
                };
        byte[] halo = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        CowSectionLightHaloPacker.ColumnSkyCarry carry =
                new CowSectionLightHaloPacker.ColumnSkyCarry();
        BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();

        // Simulate sy = -4 (minSectionY) iterating dy = +1, 0, -1 (nsy = -3, -4, -5) with all-null
        // sky layers:
        // nsy = -5 (< minSectionY = -4) MUST pack sky == 0 at ly = -1, never leaking sky == 15!
        for (int dy = 1; dy >= -1; dy--) {
            CowSectionLightHaloPacker.packColumnNeighborLight(
                    null,
                    true,
                    allNullSky,
                    null,
                    carry,
                    0,
                    -4 + dy,
                    0,
                    0,
                    -4,
                    0,
                    -4,
                    19,
                    0,
                    dy,
                    0,
                    scratch,
                    halo);
        }
        int subFloorIdx =
                (0) * VoxelSectionSnapshot.HALO_SLICE
                        + (8 + 1) * VoxelSectionSnapshot.HALO_DIM
                        + (8 + 1); // ly = -1 -> ly+1 = 0
        assertEquals(
                0,
                (halo[subFloorIdx] >>> 4) & 0xF,
                "Sub-bedrock halo (nsy < minSectionY) with null sky layers must pack sky=0, never sky=15");

        // Also test packNeighborLightIntoHalo directly at nsy = -5 < minSectionY = -4:
        byte[] directHalo = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        CowSectionLightHaloPacker.packNeighborLightIntoHalo(
                null, allNullSky, null, true, 0, -5, 0, -4, 19, 0, -1, 0, directHalo);
        assertEquals(
                0,
                (directHalo[subFloorIdx] >>> 4) & 0xF,
                "packNeighborLightIntoHalo at nsy < minSectionY must clamp null sky to 0");
    }

    @Test
    void unlitSubterraneanFullSkyGuardRejectsSky15BedrockUnderOpaqueTerrain() {
        int[] sky15BedrockQuads = {
            QuadData.packWord0Raw(0, 0, 0, 8, 8, 3, 0xF0, false),
            QuadData.packWord1Raw(1, false, false, 0, 3, 0)
        };
        int[] darkBedrockQuads = {
            QuadData.packWord0Raw(0, 0, 0, 8, 8, 3, 0x00, false),
            QuadData.packWord1Raw(1, false, false, 0, 3, 0)
        };
        VclodCodec.RegionEntry sky15Floor =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(10, -4, 20),
                        (byte) 1,
                        (short) 0,
                        (byte) 0xF0,
                        sky15BedrockQuads,
                        new int[] {0xFFFFFFFF},
                        new int[0],
                        (byte) 0xFF,
                        new byte[0],
                        false);
        VclodCodec.RegionEntry darkFloor =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(10, -4, 20),
                        (byte) 1,
                        (short) 0,
                        (byte) 0x00,
                        darkBedrockQuads,
                        new int[] {0xFFFFFFFF},
                        new int[0],
                        (byte) 0xFF,
                        new byte[0],
                        false);
        VclodCodec.RegionEntry midOpaque1 =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(10, -3, 20),
                        (byte) 1,
                        (short) 0,
                        (byte) 0x00,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        new int[0],
                        (byte) 0xFF,
                        new byte[0],
                        false);
        VclodCodec.RegionEntry midOpaque2 =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(10, -2, 20),
                        (byte) 1,
                        (short) 0,
                        (byte) 0x00,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        new int[0],
                        (byte) 0xFF,
                        new byte[0],
                        false);

        assertTrue(
                CowSectionLightHaloPacker.hasUnlitSubterraneanFullSky(
                        List.of(sky15Floor, midOpaque1, midOpaque2), -4),
                "Column with >=2 opaque subterranean sections above sky=15 bedrock underside must be rejected");
        assertFalse(
                CowSectionLightHaloPacker.hasUnlitSubterraneanFullSky(
                        List.of(darkFloor, midOpaque1, midOpaque2), -4),
                "Properly lit column with sky=0 bedrock underside must be accepted");
        assertFalse(
                CowSectionLightHaloPacker.hasUnlitSubterraneanFullSky(List.of(sky15Floor), -4),
                "Thin 1-section void/superflat column (<2 opaque sections above) must not false-positive");
    }

    @Test
    void scalableLuxHiddenNullSkySectionDoesNotExtrudeSurfaceSkyLightIntoUnderground() {
        DataLayer sunlitSurface = new DataLayer(15);
        // Simulate ScalableLux: sy=4 has non-null sunlit DataLayer (sky=15 at y=0), while
        // underground sy=-4..-3
        // are INIT_STATE_HIDDEN: getDataLayerData returns null, BUT getLightValue(pos) returns 0!
        LayerLightEventListener scalableLuxHiddenSky =
                new LayerLightEventListener() {
                    @Override
                    public DataLayer getDataLayerData(SectionPos pos) {
                        return pos.y() >= 4 ? sunlitSurface : null;
                    }

                    @Override
                    public int getLightValue(BlockPos pos) {
                        return (pos.getY() >> 4) >= 4 ? 15 : 0;
                    }

                    @Override
                    public void checkBlock(BlockPos pos) {}

                    @Override
                    public boolean hasLightWork() {
                        return false;
                    }

                    @Override
                    public int runLightUpdates() {
                        return 0;
                    }

                    @Override
                    public void setLightEnabled(
                            net.minecraft.world.level.ChunkPos pos, boolean enabled) {}

                    @Override
                    public void propagateLightSources(net.minecraft.world.level.ChunkPos pos) {}

                    @Override
                    public void updateSectionStatus(SectionPos pos, boolean isEmpty) {}
                };
        byte[] halo = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        CowSectionLightHaloPacker.ColumnSkyCarry carry =
                new CowSectionLightHaloPacker.ColumnSkyCarry();
        BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();
        for (int dy = 1; dy >= -1; dy--) {
            CowSectionLightHaloPacker.packColumnNeighborLight(
                    null,
                    true,
                    scalableLuxHiddenSky,
                    null,
                    carry,
                    10,
                    -4 + dy,
                    20,
                    10,
                    -4,
                    20,
                    -4,
                    19,
                    0,
                    dy,
                    0,
                    scratch,
                    halo);
        }
        int centerIdx = VoxelSectionSnapshot.index(8, 8, 8);
        int topHaloIdx = VoxelSectionSnapshot.index(8, 16, 8);
        int botHaloIdx = VoxelSectionSnapshot.index(8, -1, 8);
        assertEquals(
                0,
                (halo[centerIdx] >>> 4) & 0xF,
                "ScalableLux INIT_STATE_HIDDEN null sky layer at sy=-4 must pack sky=0, never extrude sy=4 sky=15");
        assertEquals(
                0,
                (halo[topHaloIdx] >>> 4) & 0xF,
                "ScalableLux INIT_STATE_HIDDEN null sky layer at sy=-3 top halo must pack sky=0");
        assertEquals(
                0, (halo[botHaloIdx] >>> 4) & 0xF, "Sub-bedrock halo at sy=-5 must pack sky=0");
    }

    @Test
    void unlitSubterraneanFullSkyGuardCatchesSideAndCaveSky15EvenWhenBedrockDownIsZero() {
        // Reproduces exact Epoch-10 bypass: bedrock DOWN (dir=3, y=0) was clamped to sky=0,
        // while WEST (dir=1), NORTH (dir=5), and interior cave ceiling (dir=3, y=4) leaked sky=15!
        int[] poisonedQuads = {
            QuadData.packWord0Raw(0, 0, 0, 8, 8, 3, 0x00, false),
            QuadData.packWord1Raw(1, false, false, 0, 3, 0),
            QuadData.packWord0Raw(0, 1, 0, 8, 7, 1, 0xF0, false),
            QuadData.packWord1Raw(2, false, false, 0, 3, 0),
            QuadData.packWord0Raw(0, 1, 0, 8, 7, 5, 0xF0, false),
            QuadData.packWord1Raw(2, false, false, 0, 3, 0),
            QuadData.packWord0Raw(2, 4, 2, 4, 4, 3, 0xF0, false),
            QuadData.packWord1Raw(2, false, false, 0, 3, 0)
        };
        VclodCodec.RegionEntry poisonedFloor =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(305, -4, 234),
                        (byte) 1,
                        (short) 0,
                        (byte) 0xF0,
                        poisonedQuads,
                        new int[] {0xFFFFFFFF},
                        new int[0],
                        (byte) 0xFF,
                        new byte[0],
                        false);
        VclodCodec.RegionEntry cap1 =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(305, -3, 234),
                        (byte) 1,
                        (short) 0,
                        (byte) 0x00,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        new int[0],
                        (byte) 0xFF,
                        new byte[0],
                        false);
        VclodCodec.RegionEntry cap2 =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(305, -2, 234),
                        (byte) 1,
                        (short) 0,
                        (byte) 0x00,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        new int[0],
                        (byte) 0xFF,
                        new byte[0],
                        false);

        assertTrue(
                CowSectionLightHaloPacker.hasUnlitSubterraneanFullSky(
                        List.of(poisonedFloor, cap1, cap2), -4),
                "Detached-chunk sky=15 on sy=-4 WEST/NORTH/cave faces beneath >=2 full-opaque caps must be rejected even when y=0 DOWN is sky=0");
    }

    @Test
    void cleanRamEvictionPreservesBackedVsMissingColumnClassificationForProactiveArchiver(
            @TempDir Path tempDir) {
        CowSectionStreamDriver driver = new CowSectionStreamDriver();
        VclodCodec.RegionEntry colA =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(3, 4, 5),
                        (byte) 1,
                        dev.voxelc.schema.visibility.SectionVisibilityBuilder.ALL_VISIBLE,
                        (byte) 0xF0,
                        new int[] {0x01010101, 0x02020202},
                        new int[] {0xFFFFFFFF, 0xFF66AA44},
                        new int[0],
                        (byte) 0x55,
                        new byte[0],
                        false);
        VclodCodec.RegionEntry farCol =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(320, 4, 320),
                        (byte) 1,
                        dev.voxelc.schema.visibility.SectionVisibilityBuilder.ALL_VISIBLE,
                        (byte) 0xF0,
                        new int[] {0x01010101, 0x02020202},
                        new int[] {0xFFFFFFFF, 0xFF66AA44},
                        new int[0],
                        (byte) 0x55,
                        new byte[0],
                        false);
        try (VclodRegionDiskCache cache =
                new VclodRegionDiskCache(
                        tempDir,
                        VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS,
                        VclodRegionDiskCache.DEFAULT_FLUSH_THRESHOLD_BYTES,
                        0L,
                        1,
                        dev.voxelc.adapter.storage.Lz4BlockCompressor.fast())) {
            cache.putColumnAtomic(3, 5, 0, 7, List.of(colA), 1_000L);
            cache.flushAllSync();
            // Flushing a far page with maxCleanRamRegions=1 evicts clean RAM on page (0,0) while
            // preserving its 64-bit mask!
            cache.putColumnAtomic(320, 320, 0, 7, List.of(farCol), 2_000L);
            cache.flushAllSync();

            assertFalse(
                    cache.isLod1RegionLoadedInRam(0, 0),
                    "Clean RAM on quadrant (0,0) should be evicted by maxCleanRamRegions=1");
            assertTrue(
                    driver.isColumnLod1AlreadyBackedOrPending(cache, 3, 5),
                    "Persisted column (3,5) must stay classified as backed after clean-RAM eviction");
            assertFalse(
                    driver.isColumnLod1AlreadyBackedOrPending(cache, 4, 5),
                    "Missing column (4,5) in partially-persisted clean-RAM-evicted quadrant must NOT be skipped");
            assertFalse(
                    driver.isColumnLod1AlreadyBackedOrPending(cache, 100, 100),
                    "Unpersisted virgin region column must NOT be skipped");
        }
    }
}
