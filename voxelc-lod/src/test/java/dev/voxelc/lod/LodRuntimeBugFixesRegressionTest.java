package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.baker.HeadlessMcaBakerMain;
import dev.voxelc.lod.ir.SectionVisualIR;
import dev.voxelc.lod.storage.TestBlockCompressors;
import dev.voxelc.lod.storage.VclodInboxAdopter;
import dev.voxelc.lod.storage.VclodPyramidDiskStore;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Targeted L0 regression tests for Bugs 1b, 2, and 5 across pure-JDK {@code :voxelc-lod}. */
final class LodRuntimeBugFixesRegressionTest {

    // -------------------------------------------------------------------------
    // Bug 1b: Smooth per-macro-cell ocean biome blending (online & offline parity)
    // -------------------------------------------------------------------------

    @Test
    void bug1bPerMacroCellWaterBiomeTintBlendsSmoothlyWithOnlineOfflineParity() throws Exception {
        int coldOceanWater = 0xFF3F76E4;
        int warmOceanWater = 0xFF43D5EE;
        List<VclodCodec.MaterialKey> mats =
                List.of(
                        VclodCodec.MaterialKey.SENTINEL,
                        new VclodCodec.MaterialKey(
                                "minecraft:block/stone", VclodCodec.MaterialKey.ROLE_TOP),
                        new VclodCodec.MaterialKey(
                                "minecraft:block/water_still", VclodCodec.MaterialKey.ROLE_TOP));
        long waterFlags =
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask()
                        | BlockStateFlagBit.LIGHT_PERMEABLE.mask();
        BakeDictionaryCodec.BakedDictionary dict =
                new BakeDictionaryCodec.BakedDictionary(
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0x101L,
                        0x202L,
                        mats,
                        List.of(
                                new BakeDictionaryCodec.StateEntry(
                                        "minecraft:stone",
                                        BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                                        0,
                                        0,
                                        255,
                                        new int[] {1, 1, 1, 1, 1, 1},
                                        0,
                                        0,
                                        0xFF808080,
                                        0,
                                        -1L,
                                        0L),
                                new BakeDictionaryCodec.StateEntry(
                                        "minecraft:water[level=0]",
                                        waterFlags,
                                        0,
                                        1,
                                        180,
                                        new int[] {2, 2, 2, 2, 2, 2},
                                        0x3F,
                                        0,
                                        0xFF3F76E4,
                                        0,
                                        -1L,
                                        0L)),
                        List.of(
                                new BakeDictionaryCodec.BiomeColorEntry(
                                        "minecraft:ocean",
                                        0xFF8EB971,
                                        0xFF71A74D,
                                        coldOceanWater,
                                        0),
                                new BakeDictionaryCodec.BiomeColorEntry(
                                        "minecraft:warm_ocean",
                                        0xFF8EB971,
                                        0xFF71A74D,
                                        warmOceanWater,
                                        0)));

        BlockStateDescriptorTable desc = dict.toDescriptorTable();
        int stoneId = dict.resolveStateId("minecraft:stone", Map.of());
        int waterId = dict.resolveStateId("minecraft:water", Map.of("level", "0"));

        // Offline MCA: one 16x16 water section with west half (qx=0..1) = ocean, east half
        // (qx=2..3) = warm_ocean.
        byte[] mca = buildOceanSeamMca(0, 0, 3);
        McaPureJdkDecoder.RegionBakeResult offlineRes =
                McaPureJdkDecoder.decodeRegionToLod1Pages(0, 0, mca, dict, true);
        List<VclodV5Codec.PageNodeEntry> pageNodes =
                offlineRes.lod1PagesByPageKey().get(VclodV5Codec.packPageKey(1, 0, 0));
        assertNotNull(pageNodes);
        assertEquals(1, pageNodes.size());
        VclodV5Codec.PageNodeEntry offlineNode = pageNodes.getFirst();

        // Count distinct RGB water tints in offlineNode's localBiomePalette (must have >= 3: cold,
        // blended seam, warm).
        Set<Integer> distinctWaterRgbs = new HashSet<>();
        for (int i = 1; i < offlineNode.localBiomePalette().length; i++) {
            int argb = offlineNode.localBiomePalette()[i];
            if ((argb & 0x00FFFFFF) != 0x00FFFFFF) {
                distinctWaterRgbs.add(argb & 0x00FFFFFF);
            }
        }
        assertTrue(
                distinctWaterRgbs.size() >= 3,
                "Ocean biome seam inside one 16x16 section must emit smooth intermediate blended water tints, got "
                        + distinctWaterRgbs.size());

        // Online SectionVisualIR with identical 5x5 blended water grid must produce bit-identical
        // quads & palette!
        int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] haloLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(haloLight, (byte) 0xF0);
        for (int ly = 0; ly < 16; ly++) {
            for (int lz = 0; lz < 16; lz++) {
                haloLight[VoxelSectionSnapshot.index(16, ly, lz)] = 0;
                haloLight[VoxelSectionSnapshot.index(-1, ly, lz)] = 0;
                haloLight[VoxelSectionSnapshot.index(lz, ly, 16)] = 0;
                haloLight[VoxelSectionSnapshot.index(lz, ly, -1)] = 0;
            }
        }
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                haloLight[VoxelSectionSnapshot.index(lx, -1, lz)] = 0;
                haloStates[VoxelSectionSnapshot.index(lx, 0, lz)] = stoneId;
                for (int ly = 1; ly <= 13; ly++) {
                    haloStates[VoxelSectionSnapshot.index(lx, ly, lz)] = waterId;
                }
            }
        }
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        (1 << 2) | (1 << 3),
                        true,
                        haloStates,
                        haloLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        SectionVisualIR onlineIr = new SectionVisualIR();
        onlineIr.copyFromVoxelSectionView(
                PackedNodeKey.fromSection(0, 0, 3, 0),
                snap,
                0xFF8EB971,
                0xFF71A74D,
                warmOceanWater);
        int[] grid = onlineIr.waterTintGrid8x8Array();
        for (int mz = 0; mz < 8; mz++) {
            for (int mx = 0; mx < 8; mx++) {
                int cx = (mx << 1) + 1;
                int sumR = 0;
                int sumG = 0;
                int sumB = 0;
                for (int oz = -2; oz <= 2; oz++) {
                    for (int ox = -2; ox <= 2; ox++) {
                        int lx = Math.clamp(cx + ox, 0, 15);
                        int argb = (lx < 8) ? coldOceanWater : warmOceanWater;
                        sumR += (argb >>> 16) & 0xFF;
                        sumG += (argb >>> 8) & 0xFF;
                        sumB += argb & 0xFF;
                    }
                }
                grid[(mz << 3) | mx] =
                        0xFF000000 | ((sumR / 25) << 16) | ((sumG / 25) << 8) | (sumB / 25);
            }
        }
        onlineIr.setHasPerCellWaterTintGrid(true);
        CanonicalColumnSectionCarrier.ExtractedSection online =
                CanonicalColumnSectionCarrier.extractLod1Section(onlineIr, desc, false, false);
        assertNotNull(online);
        assertArrayEquals(
                offlineNode.packedVoxelQuads(),
                online.pageNodeEntry().packedVoxelQuads(),
                "Online and offline per-cell ocean biome blending must produce bit-identical Stream-0 water quads");
        assertArrayEquals(
                offlineNode.localBiomePalette(),
                online.pageNodeEntry().localBiomePalette(),
                "Online and offline per-cell ocean biome blending must produce identical biome palettes");
    }

    // -------------------------------------------------------------------------
    // Bug 2: Zero L2..L4 hanging bedrock curtains & buried skyVis == 0.0f
    // -------------------------------------------------------------------------

    @Test
    void bug2SuperNodeFloorAndBuriedCellsEmitZeroFloorSkirtsAndZeroSkyLight() {
        // 1. L2..L4 super-node (snapshot == null) solid slab at v == 0 must emit ZERO
        // FLAG_FLOOR_SKIRT_DOWN quads!
        MacroVoxelDownsampler.MacroCell[] cells = new MacroVoxelDownsampler.MacroCell[4096];
        MacroVoxelDownsampler.MacroCell bedrock =
                new MacroVoxelDownsampler.MacroCell(
                        true,
                        208,
                        208,
                        0xFFFFFFFF,
                        0xFFFFFFFF,
                        false,
                        false,
                        false,
                        3,
                        0,
                        1.0f,
                        0.0f,
                        0xFF333333,
                        false,
                        false,
                        0,
                        false);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                cells[(0 << 8) | (z << 4) | x] = bedrock;
                cells[(1 << 8) | (z << 4) | x] = bedrock;
            }
        }
        for (int lod : new int[] {2, 3, 4}) {
            MacroVoxelDownsampler.DownsampledSection sec =
                    MacroSectionMesher.emitMacroQuads(lod, cells);
            assertTrue(sec.quadCount() > 0);
            for (int i = 0; i < sec.quadCount(); i++) {
                int w1 = sec.packedVoxelQuads()[i * 2 + 1];
                assertEquals(
                        0,
                        w1 & QuadData.FLAG_FLOOR_SKIRT_DOWN,
                        "L"
                                + lod
                                + " super-node (snapshot==null) must NEVER stamp FLAG_FLOOR_SKIRT_DOWN curtains");
            }
        }

        // 2. Buried uniform-opaque 2x2x2 cells must have skyVis == 0.0f (skyLight == 0 when meshed
        // with snapshot==null)
        // AND buried L1 subterranean v==0 faces (skyLight==0) must emit ZERO FLAG_FLOOR_SKIRT_DOWN
        // quads!
        BlockStateDescriptorTable.Builder tb = new BlockStateDescriptorTable.Builder(4);
        tb.set(
                1,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0,
                0xFF555555,
                0f,
                0f);
        tb.set(
                2,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                11,
                11,
                0,
                0xFF444444,
                0f,
                0f);
        BlockStateDescriptorTable desc = tb.build();
        int[] halo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = -1; y <= 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    // Uniform stone on west half (hits tryWriteUniformSimpleOpaque2x2x2), mixed on
                    // east half.
                    halo[VoxelSectionSnapshot.index(x, y, z)] =
                            (x < 8) ? 1 : (((x + y + z) & 1) == 0 ? 1 : 2);
                }
            }
        }
        byte[] darkLight =
                new byte[VoxelSectionSnapshot.HALO_VOLUME]; // sky=0, block=0 (underground bedrock!)
        VoxelSectionSnapshot buriedSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        -4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        halo,
                        darkLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[] {0, 0, 0, 0, 0, 0});

        MacroCellAggregator.MacroCellGridSoa grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        buriedSnap, 1, desc, 0xFF79C05A, 0xFF59AE30, 0xFF3F76E4);
        int uniformIdx = grid.index(1, 1, 1);
        int mixedIdx = grid.index(5, 1, 1);
        assertEquals(
                0.0f,
                grid.skyVis[uniformIdx],
                1e-6f,
                "Buried uniform-opaque 2x2x2 cell must have skyVis == 0.0f (eliminating skyLight=3 glow)");
        assertEquals(
                0.0f,
                grid.skyVis[mixedIdx],
                1e-6f,
                "Buried mixed-block full-opaque 2x2x2 cell must have skyVis == 0.0f");

        MacroVoxelDownsampler.DownsampledSection superMeshed =
                MacroSectionMesher.emitMacroSectionSoa(2, grid, null, desc, null);
        for (int i = 0; i < superMeshed.quadCount(); i++) {
            int w0 = superMeshed.packedVoxelQuads()[i * 2];
            int w1 = superMeshed.packedVoxelQuads()[i * 2 + 1];
            assertEquals(
                    0,
                    QuadData.unpackMacroSky4(w0),
                    "Buried L2..L4 underside quad must have skyLight == 0");
            assertEquals(
                    0,
                    w1 & QuadData.FLAG_FLOOR_SKIRT_DOWN,
                    "Buried L2..L4 underside must emit 0 floor skirt quads");
        }

        MacroVoxelDownsampler.DownsampledSection buriedLod1 =
                MacroSectionMesher.emitMacroSectionSoa(1, grid, buriedSnap, desc, null);
        for (int i = 0; i < buriedLod1.quadCount(); i++) {
            int w1 = buriedLod1.packedVoxelQuads()[i * 2 + 1];
            assertEquals(
                    0,
                    w1 & QuadData.FLAG_FLOOR_SKIRT_DOWN,
                    "Buried subterranean L1 bedrock (skyLight==0) must emit 0 floor skirt quads");
        }
    }

    // -------------------------------------------------------------------------
    // Bug 5: Strip L1 volumetricSidecar after L2..L4 rollup & propagate fine1m LRU
    // -------------------------------------------------------------------------

    @Test
    void bug5BakerStripsLod1SidecarAfterRollupAndAdopterTracksFine1mInDiskLru(@TempDir Path tempDir)
            throws Exception {
        Path regionDir = tempDir.resolve("region");
        Path inboxDir = tempDir.resolve("inbox");
        Path workDir = tempDir.resolve("work");
        Path pyramidDir = tempDir.resolve("pyramid_v5");
        Files.createDirectories(regionDir);
        Files.createDirectories(workDir);

        long modHash = 0x99L;
        long opticalHash = 0x55AA_1234L;
        List<VclodCodec.MaterialKey> mats =
                List.of(
                        VclodCodec.MaterialKey.SENTINEL,
                        new VclodCodec.MaterialKey(
                                "minecraft:block/stone", VclodCodec.MaterialKey.ROLE_TOP),
                        new VclodCodec.MaterialKey(
                                "minecraft:block/oak_planks", VclodCodec.MaterialKey.ROLE_SIDE));
        BakeDictionaryCodec.BakedDictionary dict =
                new BakeDictionaryCodec.BakedDictionary(
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        modHash,
                        opticalHash,
                        mats,
                        List.of(
                                new BakeDictionaryCodec.StateEntry(
                                        "minecraft:stone",
                                        BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                                        0,
                                        0,
                                        255,
                                        new int[] {1, 1, 1, 1, 1, 1},
                                        0,
                                        0,
                                        0xFF808080,
                                        0,
                                        -1L,
                                        0L),
                                new BakeDictionaryCodec.StateEntry(
                                        "minecraft:oak_planks",
                                        BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                                                | BlockStateFlagBit.STRUCTURE.mask(),
                                        0,
                                        0,
                                        255,
                                        new int[] {2, 2, 2, 2, 2, 2},
                                        0,
                                        0,
                                        0xFFA2824E,
                                        0,
                                        -1L,
                                        0L)),
                        List.of(
                                new BakeDictionaryCodec.BiomeColorEntry(
                                        "minecraft:plains",
                                        0xFF91BD59,
                                        0xFF77AB2F,
                                        0xFF3F76E4,
                                        0)));
        Path dictFile = workDir.resolve("BakeDictionary.bin");
        Files.write(dictFile, BakeDictionaryCodec.encode(dict));

        // Build a chunk with a thin-shell 1m structure (hollow 1-block oak_planks box -> qualifies
        // fine1m!) inside near radius.
        Files.write(regionDir.resolve("r.0.0.mca"), buildThinShellStructureMca(0, 0, 4));

        HeadlessMcaBakerMain.BakeJobConfig cfg =
                new HeadlessMcaBakerMain.BakeJobConfig(
                        regionDir,
                        dictFile,
                        inboxDir,
                        workDir.resolve("progress.json"),
                        workDir.resolve("checkpoint.txt"),
                        workDir.resolve("cancel.flag"),
                        -1L,
                        1,
                        0,
                        0,
                        512,
                        -1,
                        true,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        modHash);
        HeadlessMcaBakerMain.BakeProgressSnapshot snap =
                HeadlessMcaBakerMain.bakeRegions(cfg, TestBlockCompressors.deflate(), null, null);
        assertEquals("COMPLETED", snap.state());
        assertEquals(1, snap.writtenInboxFiles());

        Path inboxFile = inboxDir.resolve("r.0.0.vclod-inbox");
        assertTrue(Files.isRegularFile(inboxFile));
        VclodInboxBatchCodec.DecodedBatch batch =
                VclodInboxBatchCodec.decode(
                        Files.readAllBytes(inboxFile), VclodV5Codec.CURRENT_GEOMETRY_EPOCH);
        boolean sawLod1 = false;
        boolean sawLod2 = false;
        boolean sawFine1mFlag = false;
        VclodCodec.MaterialIdResolver testResolver = key -> 1;
        for (VclodInboxBatchCodec.EncodedPageRecord rec : batch.pages()) {
            if (rec.lodLevel() == 1) {
                sawLod1 = true;
                sawFine1mFlag |= rec.containsFine1m();
                byte[] full = rec.v5HeaderAndCompressedPayload();
                VclodV5Codec.PageHeader hdr =
                        VclodV5Codec.parseAndValidateHeader(
                                ByteBuffer.wrap(full, 0, VclodV5Codec.HEADER_BYTES)
                                        .order(ByteOrder.LITTLE_ENDIAN),
                                0,
                                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                                opticalHash);
                byte[] raw = new byte[hdr.rawLen()];
                TestBlockCompressors.deflate()
                        .decompress(
                                full,
                                VclodV5Codec.HEADER_BYTES,
                                full.length - VclodV5Codec.HEADER_BYTES,
                                raw,
                                0,
                                raw.length);
                VclodV5Codec.DecodedPage dec =
                        VclodV5Codec.decodeRawPage(
                                ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN),
                                0,
                                raw.length,
                                hdr.entryCount(),
                                testResolver);
                assertFalse(dec.nodes().isEmpty());
                for (VclodV5Codec.PageNodeEntry node : dec.nodes()) {
                    assertEquals(
                            0,
                            node.volumetricSidecar().length,
                            "Pre-baked L1 page must strip redundant volumetricSidecar after L2..L4 rollup");
                }
            } else if (rec.lodLevel() == 2) {
                sawLod2 = true;
            }
        }
        assertTrue(sawLod1 && sawLod2, "Pre-baked inbox must emit both L1 and rolled-up L2 pages");
        assertTrue(
                sawFine1mFlag, "Thin-shell structure L1 inbox record must set containsFine1m=true");

        // Adopting the inbox file into VclodPyramidDiskStore must populate VclodStatic1mDiskLru
        // (fine1mDiskLruBytes > 0)!
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(
                        pyramidDir,
                        256 * 1024L,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        opticalHash,
                        TestBlockCompressors.deflate())) {
            VclodInboxAdopter.AdoptResult adopted =
                    VclodInboxAdopter.adoptPendingBatches(inboxDir, store, 16);
            assertEquals(1, adopted.adoptedFiles());
            assertTrue(adopted.adoptedPages() >= 2);
            assertTrue(
                    store.fine1mDiskLruBytes() > 0L,
                    "Adopted fine1m inbox pages must be tracked by VclodStatic1mDiskLru (fine1mDiskLruBytes > 0)");
            assertTrue(
                    store.fine1mDiskLruEntryCount() >= 1,
                    "Adopted fine1m inbox pages must increment fine1mDiskLruEntryCount");
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static byte[] buildOceanSeamMca(int cx, int cz, int sy) throws IOException {
        ByteArrayOutputStream nbtOut = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(nbtOut)) {
            dos.writeByte(10);
            dos.writeUTF("");
            dos.writeByte(3);
            dos.writeUTF("DataVersion");
            dos.writeInt(5023);
            dos.writeByte(3);
            dos.writeUTF("xPos");
            dos.writeInt(cx);
            dos.writeByte(3);
            dos.writeUTF("zPos");
            dos.writeInt(cz);
            dos.writeByte(8);
            dos.writeUTF("Status");
            dos.writeUTF("minecraft:full");
            dos.writeByte(1);
            dos.writeUTF("isLightOn");
            dos.writeByte(1);
            dos.writeByte(9);
            dos.writeUTF("sections");
            dos.writeByte(10);
            dos.writeInt(1);

            dos.writeByte(1);
            dos.writeUTF("Y");
            dos.writeByte(sy);

            dos.writeByte(10);
            dos.writeUTF("block_states");
            dos.writeByte(9);
            dos.writeUTF("palette");
            dos.writeByte(10);
            dos.writeInt(3);
            dos.writeByte(8);
            dos.writeUTF("Name");
            dos.writeUTF("minecraft:air");
            dos.writeByte(0);
            dos.writeByte(8);
            dos.writeUTF("Name");
            dos.writeUTF("minecraft:stone");
            dos.writeByte(0);
            dos.writeByte(8);
            dos.writeUTF("Name");
            dos.writeUTF("minecraft:water");
            dos.writeByte(10);
            dos.writeUTF("Properties");
            dos.writeByte(8);
            dos.writeUTF("level");
            dos.writeUTF("0");
            dos.writeByte(0);
            dos.writeByte(0);
            int[] idx4096 = new int[4096];
            for (int y = 0; y < 16; y++) {
                int st = (y == 0) ? 1 : (y <= 13 ? 2 : 0);
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        idx4096[(y << 8) | (z << 4) | x] = st;
                    }
                }
            }
            long[] packedBlocks = packIndices(idx4096, 4);
            dos.writeByte(12);
            dos.writeUTF("data");
            dos.writeInt(packedBlocks.length);
            for (long l : packedBlocks) dos.writeLong(l);
            dos.writeByte(0);

            dos.writeByte(10);
            dos.writeUTF("biomes");
            dos.writeByte(9);
            dos.writeUTF("palette");
            dos.writeByte(8);
            dos.writeInt(2);
            dos.writeUTF("minecraft:ocean");
            dos.writeUTF("minecraft:warm_ocean");
            int[] biomeIdx64 = new int[64];
            for (int qy = 0; qy < 4; qy++) {
                for (int qz = 0; qz < 4; qz++) {
                    for (int qx = 0; qx < 4; qx++) {
                        biomeIdx64[(qy << 4) | (qz << 2) | qx] = (qx < 2) ? 0 : 1;
                    }
                }
            }
            long[] packedBiomes = packIndices(biomeIdx64, 1);
            dos.writeByte(12);
            dos.writeUTF("data");
            dos.writeInt(packedBiomes.length);
            for (long l : packedBiomes) dos.writeLong(l);
            dos.writeByte(0);

            byte[] skyLight = new byte[2048];
            Arrays.fill(skyLight, (byte) 0xFF);
            dos.writeByte(7);
            dos.writeUTF("SkyLight");
            dos.writeInt(skyLight.length);
            dos.write(skyLight);
            dos.writeByte(0);
            dos.writeByte(0);
        }
        return wrapSingleChunkMca(cx, cz, nbtOut.toByteArray());
    }

    private static byte[] buildThinShellStructureMca(int cx, int cz, int sy) throws IOException {
        ByteArrayOutputStream nbtOut = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(nbtOut)) {
            dos.writeByte(10);
            dos.writeUTF("");
            dos.writeByte(3);
            dos.writeUTF("DataVersion");
            dos.writeInt(5023);
            dos.writeByte(3);
            dos.writeUTF("xPos");
            dos.writeInt(cx);
            dos.writeByte(3);
            dos.writeUTF("zPos");
            dos.writeInt(cz);
            dos.writeByte(8);
            dos.writeUTF("Status");
            dos.writeUTF("minecraft:full");
            dos.writeByte(1);
            dos.writeUTF("isLightOn");
            dos.writeByte(1);
            dos.writeByte(9);
            dos.writeUTF("sections");
            dos.writeByte(10);
            dos.writeInt(1);

            dos.writeByte(1);
            dos.writeUTF("Y");
            dos.writeByte(sy);
            dos.writeByte(10);
            dos.writeUTF("block_states");
            dos.writeByte(9);
            dos.writeUTF("palette");
            dos.writeByte(10);
            dos.writeInt(3);
            dos.writeByte(8);
            dos.writeUTF("Name");
            dos.writeUTF("minecraft:air");
            dos.writeByte(0);
            dos.writeByte(8);
            dos.writeUTF("Name");
            dos.writeUTF("minecraft:stone");
            dos.writeByte(0);
            dos.writeByte(8);
            dos.writeUTF("Name");
            dos.writeUTF("minecraft:oak_planks");
            dos.writeByte(0);
            int[] idx4096 = new int[4096];
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    idx4096[(z << 4) | x] = 1;
                }
            }
            for (int y = 1; y <= 6; y++) {
                for (int z = 2; z <= 12; z++) {
                    for (int x = 2; x <= 12; x++) {
                        boolean wall = (x == 2 || x == 12 || z == 2 || z == 12);
                        boolean doorway = (z == 2 && x >= 6 && x <= 8 && y <= 3);
                        if (wall && !doorway) {
                            idx4096[(y << 8) | (z << 4) | x] = 2;
                        }
                    }
                }
            }
            long[] packed = packIndices(idx4096, 4);
            dos.writeByte(12);
            dos.writeUTF("data");
            dos.writeInt(packed.length);
            for (long l : packed) dos.writeLong(l);
            dos.writeByte(0);

            dos.writeByte(10);
            dos.writeUTF("biomes");
            dos.writeByte(9);
            dos.writeUTF("palette");
            dos.writeByte(8);
            dos.writeInt(1);
            dos.writeUTF("minecraft:plains");
            dos.writeByte(0);

            byte[] skyLight = new byte[2048];
            Arrays.fill(skyLight, (byte) 0xFF);
            dos.writeByte(7);
            dos.writeUTF("SkyLight");
            dos.writeInt(skyLight.length);
            dos.write(skyLight);
            dos.writeByte(0);
            dos.writeByte(0);
        }
        return wrapSingleChunkMca(cx, cz, nbtOut.toByteArray());
    }

    private static long[] packIndices(int[] indices, int bitsPerEntry) {
        int entriesPerLong = 64 / bitsPerEntry;
        int numLongs = (indices.length + entriesPerLong - 1) / entriesPerLong;
        long[] out = new long[numLongs];
        long mask = (1L << bitsPerEntry) - 1L;
        for (int i = 0; i < indices.length; i++) {
            int li = i / entriesPerLong;
            int off = (i % entriesPerLong) * bitsPerEntry;
            out[li] |= (indices[i] & mask) << off;
        }
        return out;
    }

    private static byte[] wrapSingleChunkMca(int cx, int cz, byte[] rawNbt) throws IOException {
        ByteArrayOutputStream comp = new ByteArrayOutputStream();
        try (DeflaterOutputStream def = new DeflaterOutputStream(comp)) {
            def.write(rawNbt);
        }
        byte[] zlibBytes = comp.toByteArray();
        int recordLen = 1 + zlibBytes.length;
        int sectors = (4 + recordLen + 4095) / 4096;
        byte[] mca = new byte[(2 + sectors) * 4096];
        int locSlot = ((cx & 31) + (cz & 31) * 32) * 4;
        ByteBuffer hdr = ByteBuffer.wrap(mca).order(ByteOrder.BIG_ENDIAN);
        hdr.putInt(locSlot, (2 << 8) | (sectors & 0xFF));
        int off = 2 * 4096;
        hdr.putInt(off, recordLen);
        mca[off + 4] = 2;
        System.arraycopy(zlibBytes, 0, mca, off + 5, zlibBytes.length);
        return mca;
    }
}
