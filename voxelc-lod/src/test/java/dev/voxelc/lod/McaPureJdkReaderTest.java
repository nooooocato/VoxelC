package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;

/**
 * L0 tests for {@link McaPureJdkDecoder} verifying pure-JDK Anvil {@code .mca} decoding, {@code
 * xPos/zPos} verification, torn/corrupt sector survival, legacy {@code DataVersion} filtering,
 * active {@code serverRd + 4} region skip math, and zero-MC {@code LOD 1..2} {@link MacroCard16}
 * synthesis.
 */
final class McaPureJdkReaderTest {

    private static BakeDictionaryCodec.BakedDictionary sampleDictionary() {
        List<VclodCodec.MaterialKey> mats =
                List.of(
                        VclodCodec.MaterialKey.SENTINEL,
                        new VclodCodec.MaterialKey(
                                "minecraft:block/stone", VclodCodec.MaterialKey.ROLE_TOP),
                        new VclodCodec.MaterialKey(
                                "minecraft:block/glass", VclodCodec.MaterialKey.ROLE_TOP),
                        new VclodCodec.MaterialKey(
                                "minecraft:block/oak_planks#fence_lod1",
                                VclodCodec.MaterialKey.ROLE_SIDE));
        long glassSpec =
                BakeDictionaryCodec.packMacroCardSpec(
                        true,
                        MacroCard16.PRIO_P0_GLASS_PORTAL,
                        2,
                        64,
                        0x3F,
                        false,
                        false,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        MacroCard16.BIAS_HULL_OUTSET,
                        0,
                        0,
                        0,
                        false,
                        false,
                        0);
        long fenceSpec =
                BakeDictionaryCodec.packMacroCardSpec(
                        true,
                        MacroCard16.PRIO_P1_FENCE_GRATE,
                        3,
                        64,
                        0x05,
                        true,
                        false,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        MacroCard16.BIAS_NONE,
                        0,
                        0,
                        0,
                        false,
                        false,
                        0);
        return new BakeDictionaryCodec.BakedDictionary(
                1,
                0x55AA55AAL,
                0x11223344L,
                mats,
                List.of(
                        new BakeDictionaryCodec.StateEntry(
                                "minecraft:stone",
                                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                                        | BlockStateFlagBit.THIN_SHELL_CANDIDATE.mask(),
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
                                "minecraft:glass",
                                BlockStateFlagBit.GLASS_SHELL.mask()
                                        | BlockStateFlagBit.TRANSLUCENT.mask(),
                                0,
                                0,
                                64,
                                new int[] {2, 2, 2, 2, 2, 2},
                                0,
                                0,
                                0x80DDEEFF,
                                0,
                                -1L,
                                glassSpec),
                        new BakeDictionaryCodec.StateEntry(
                                "minecraft:oak_fence",
                                BlockStateFlagBit.WOODEN_FENCE.mask()
                                        | BlockStateFlagBit.CUTOUT.mask(),
                                0,
                                2,
                                95,
                                new int[] {3, 3, 3, 3, 3, 3},
                                0,
                                0,
                                0xFFA2824E,
                                0x0F,
                                0x0660_0660_0660_0660L,
                                fenceSpec)),
                List.of(
                        new BakeDictionaryCodec.BiomeColorEntry(
                                "minecraft:plains", 0xFF91BD59, 0xFF77AB2F, 0xFF3F76E4, 0)));
    }

    @Test
    void decodesValidChunkSynthesizesMacroCard16AndSurvivesTornCorruptAndLegacyChunks()
            throws Exception {
        // Build synthetic r.0.0.mca with 4 chunk slots:
        //  (0,0): valid modern chunk (DataVersion=4189) containing stone floor + glass wall + fence
        // run
        //  (1,0): mismatched xPos/zPos (claims xPos=99 instead of 1) -> must be rejected as corrupt
        //  (2,0): legacy DataVersion=1631 (1.13 un-upgraded) -> must be skipped as legacy for live
        // backfill
        //  (3,0): corrupt zlib stream -> must be survived without throwing
        byte[] validNbt = buildModernChunkNbt(0, 0, 4189);
        byte[] wrongCoordNbt = buildModernChunkNbt(99, 0, 4189);
        byte[] legacyNbt = buildModernChunkNbt(2, 0, 1631);

        byte[] s0 = zlibCompress(validNbt);
        byte[] s1 = zlibCompress(wrongCoordNbt);
        byte[] s2 = zlibCompress(legacyNbt);
        byte[] s3 =
                new byte[] {
                    0x78, (byte) 0x9C, 0x01, 0x02, (byte) 0xFF, (byte) 0xFE, 0x00
                }; // corrupt zlib

        byte[] mca =
                assembleMca(
                        new int[] {0, 1, 2, 3},
                        new int[] {0, 0, 0, 0},
                        new byte[][] {s0, s1, s2, s3});
        McaPureJdkDecoder.RegionBakeResult result =
                McaPureJdkDecoder.decodeRegionToLod1Pages(0, 0, mca, sampleDictionary(), true);

        assertEquals(1, result.stats().decodedChunks(), "Only chunk (0,0) must succeed");
        assertEquals(
                1,
                result.stats().skippedLegacyChunks(),
                "Legacy DataVersion chunk must be skipped");
        assertEquals(
                2,
                result.stats().skippedCorruptChunks(),
                "Wrong xPos and corrupt zlib must both be skipped");
        assertTrue(result.stats().emittedLod1Sections() >= 1);

        long pageKey = VclodV5Codec.packPageKey(1, 0, 0);
        List<VclodV5Codec.PageNodeEntry> entries = result.lod1PagesByPageKey().get(pageKey);
        assertTrue(
                entries != null && !entries.isEmpty(), "Expected baked LOD 1 nodes in page (0,0)");
        boolean hasStream0 = entries.stream().anyMatch(e -> e.packedVoxelQuads().length > 0);
        boolean hasMacroCards = entries.stream().anyMatch(e -> e.macroCards16().length > 0);
        assertTrue(hasStream0, "Expected baked Stream-0 stone quads from pure-JDK .mca decode");
        assertTrue(
                hasMacroCards,
                "Expected zero-MC MacroCard16 proxies synthesized directly from BakeDictionary");
    }

    @Test
    void activeRegionSkipProtectsServerRdPlus4Envelope() {
        // Camera at chunk (0,0), serverRd=12 -> activeSkipRadius = 16 -> chunks [-16..16] are
        // active.
        assertTrue(McaPureJdkDecoder.intersectsActiveRegionRadius(0, 0, 0, 0, 16));
        assertTrue(McaPureJdkDecoder.intersectsActiveRegionRadius(-1, -1, 0, 0, 16));
        // Region (1, 0) covers chunks [32..63], distance 32 > 16 -> safe to bake!
        assertFalse(McaPureJdkDecoder.intersectsActiveRegionRadius(1, 0, 0, 0, 16));
        assertFalse(McaPureJdkDecoder.intersectsActiveRegionRadius(-2, 0, 0, 0, 16));
    }

    private static byte[] buildModernChunkNbt(int cx, int cz, int dataVersion) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(10); // root TAG_Compound
        out.writeUTF("");
        writeIntTag(out, "DataVersion", dataVersion);
        writeIntTag(out, "xPos", cx);
        writeIntTag(out, "zPos", cz);

        // sections: TAG_List of 1 TAG_Compound
        out.writeByte(9);
        out.writeUTF("sections");
        out.writeByte(10);
        out.writeInt(1);

        // Section Y=4
        out.writeByte(1);
        out.writeUTF("Y");
        out.writeByte(4);

        // block_states compound: palette [air, stone, glass, oak_fence] + 4-bit data (256 longs)
        out.writeByte(10);
        out.writeUTF("block_states");
        out.writeByte(9);
        out.writeUTF("palette");
        out.writeByte(10);
        out.writeInt(4);
        writeBlockPaletteEntry(out, "minecraft:air");
        writeBlockPaletteEntry(out, "minecraft:stone");
        writeBlockPaletteEntry(out, "minecraft:glass");
        writeBlockPaletteEntry(out, "minecraft:oak_fence");

        long[] data = new long[256]; // 16 entries/long at 4 bits/entry
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                // y=0..1 solid stone floor
                set4Bit(data, (0 << 8) | (z << 4) | x, 1);
                set4Bit(data, (1 << 8) | (z << 4) | x, 1);
            }
        }
        // y=2..5 glass wall on z=4, x=2..9
        for (int y = 2; y <= 5; y++) {
            for (int x = 2; x <= 9; x++) {
                set4Bit(data, (y << 8) | (4 << 4) | x, 2);
            }
        }
        // y=2 connected fence run on z=10, x=2..11
        for (int x = 2; x <= 11; x++) {
            set4Bit(data, (2 << 8) | (10 << 4) | x, 3);
        }
        out.writeByte(12); // TAG_Long_Array
        out.writeUTF("data");
        out.writeInt(data.length);
        for (long l : data) {
            out.writeLong(l);
        }
        out.writeByte(0); // end block_states

        // SkyLight = all 0xFF
        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);
        out.writeByte(7);
        out.writeUTF("SkyLight");
        out.writeInt(sky.length);
        out.write(sky);

        out.writeByte(0); // end section compound
        out.writeByte(0); // end root compound
        out.flush();
        return baos.toByteArray();
    }

    @Test
    void decodesMc263HeterogeneousWrappedStringsAndLowercaseIdProperties() throws Exception {
        BakeDictionaryCodec.BakedDictionary dict = sampleDictionary();
        // Build an MC 26.3+ (DataVersion 5023) chunk with heterogeneous palette:
        //   0: {"": "minecraft:air"}
        //   1: {"": "minecraft:stone"}
        //   2: {"id": "minecraft:oak_fence", "properties": {"east": "true", "west": "true"}}
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(10);
        out.writeUTF("");
        writeIntTag(out, "DataVersion", 5023);
        writeIntTag(out, "xPos", 3);
        writeIntTag(out, "zPos", 4);
        out.writeByte(9);
        out.writeUTF("sections");
        out.writeByte(10);
        out.writeInt(1);
        out.writeByte(1);
        out.writeUTF("Y");
        out.writeByte(4);
        out.writeByte(10);
        out.writeUTF("block_states");
        out.writeByte(9);
        out.writeUTF("palette");
        out.writeByte(10);
        out.writeInt(3);
        // Entry 0: {"": "minecraft:air"}
        out.writeByte(8);
        out.writeUTF("");
        out.writeUTF("minecraft:air");
        out.writeByte(0);
        // Entry 1: {"": "minecraft:stone"}
        out.writeByte(8);
        out.writeUTF("");
        out.writeUTF("minecraft:stone");
        out.writeByte(0);
        // Entry 2: {"id": "minecraft:oak_fence", "properties": {"east": "true", "west": "true"}}
        out.writeByte(8);
        out.writeUTF("id");
        out.writeUTF("minecraft:oak_fence");
        out.writeByte(10);
        out.writeUTF("properties");
        out.writeByte(8);
        out.writeUTF("east");
        out.writeUTF("true");
        out.writeByte(8);
        out.writeUTF("west");
        out.writeUTF("true");
        out.writeByte(0); // end properties
        out.writeByte(0); // end entry 2
        long[] data = new long[256];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                set4Bit(data, (z << 4) | x, 1);
                set4Bit(data, (1 << 8) | (z << 4) | x, 1);
            }
        }
        for (int x = 2; x <= 11; x++) {
            set4Bit(data, (2 << 8) | (8 << 4) | x, 2);
        }
        out.writeByte(12);
        out.writeUTF("data");
        out.writeInt(data.length);
        for (long l : data) {
            out.writeLong(l);
        }
        out.writeByte(0); // end block_states
        out.writeByte(0); // end section
        out.writeByte(0); // end root
        out.flush();

        byte[] mca =
                assembleMca(
                        new int[] {3},
                        new int[] {4},
                        new byte[][] {zlibCompress(baos.toByteArray())});
        McaPureJdkDecoder.RegionBakeResult res =
                McaPureJdkDecoder.decodeRegionToLod1Pages(0, 0, mca, dict, true);
        assertEquals(1, res.stats().decodedChunks());
        assertEquals(
                1,
                res.stats().emittedLod1Sections(),
                "MC 26.3+ wrapped string and lowercase id/properties palette must emit LOD 1 geometry");
        VclodV5Codec.PageNodeEntry node =
                res.lod1PagesByPageKey().values().iterator().next().getFirst();
        assertTrue(node.packedVoxelQuads().length >= 2);
        assertTrue(
                node.macroCards16().length >= 4,
                "MC 26.3+ oak_fence entry must emit MacroCard16 proxies");
    }

    @Test
    void undergroundOmittedSkyLightDefaultsToZeroWhileOpenSkyAboveStaysLitAndCavesRemainIntact()
            throws Exception {
        // Multi-section chunk:
        //   Y=2 (underground cave, SkyLight omitted -> must default sky=0, caves preserved!)
        //   Y=4 (surface with explicit SkyLight=0xFF -> sky=15)
        //   Y=5 (open sky above explicit SkyLight, SkyLight omitted -> must default sky=15)
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(10);
        out.writeUTF("");
        writeIntTag(out, "DataVersion", 4189);
        writeIntTag(out, "xPos", 0);
        writeIntTag(out, "zPos", 0);
        out.writeByte(9);
        out.writeUTF("sections");
        out.writeByte(10);
        out.writeInt(3);

        writeStoneFloorSection(out, 2, null);
        byte[] fullSky = new byte[2048];
        Arrays.fill(fullSky, (byte) 0xFF);
        writeStoneFloorSection(out, 4, fullSky);
        writeStoneFloorSection(out, 5, null);

        out.writeByte(0); // end root
        out.flush();

        byte[] mca =
                assembleMca(
                        new int[] {0},
                        new int[] {0},
                        new byte[][] {zlibCompress(baos.toByteArray())});
        McaPureJdkDecoder.RegionBakeResult res =
                McaPureJdkDecoder.decodeRegionToLod1Pages(0, 0, mca, sampleDictionary(), true);
        assertEquals(
                3,
                res.stats().emittedLod1Sections(),
                "Underground cave section must remain intact alongside surface and sky sections");
        List<VclodV5Codec.PageNodeEntry> entries =
                res.lod1PagesByPageKey().get(VclodV5Codec.packPageKey(1, 0, 0));
        assertEquals(3, entries.size());
        VclodV5Codec.PageNodeEntry cave =
                entries.stream()
                        .filter(e -> PackedNodeKey.originSectionY(e.nodeKey()) == 2)
                        .findFirst()
                        .orElseThrow();
        VclodV5Codec.PageNodeEntry surface =
                entries.stream()
                        .filter(e -> PackedNodeKey.originSectionY(e.nodeKey()) == 4)
                        .findFirst()
                        .orElseThrow();
        VclodV5Codec.PageNodeEntry aboveSky =
                entries.stream()
                        .filter(e -> PackedNodeKey.originSectionY(e.nodeKey()) == 5)
                        .findFirst()
                        .orElseThrow();
        assertEquals(
                0,
                (cave.uniformLight() >>> 4) & 0xF,
                "Underground section with omitted SkyLight below explicit SkyLight must bake with skyLight=0");
        assertEquals(
                15, (surface.uniformLight() >>> 4) & 0xF, "Surface section must keep skyLight=15");
        assertEquals(
                15,
                (aboveSky.uniformLight() >>> 4) & 0xF,
                "Open-sky section above highest explicit SkyLight must default to skyLight=15");
    }

    private static void writeStoneFloorSection(
            DataOutputStream out, int sy, byte[] optionalSkyLight) throws IOException {
        out.writeByte(1);
        out.writeUTF("Y");
        out.writeByte(sy);
        out.writeByte(10);
        out.writeUTF("block_states");
        out.writeByte(9);
        out.writeUTF("palette");
        out.writeByte(10);
        out.writeInt(2);
        writeBlockPaletteEntry(out, "minecraft:air");
        writeBlockPaletteEntry(out, "minecraft:stone");
        long[] data = new long[256];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                set4Bit(data, (z << 4) | x, 1);
                set4Bit(data, (1 << 8) | (z << 4) | x, 1);
            }
        }
        out.writeByte(12);
        out.writeUTF("data");
        out.writeInt(data.length);
        for (long l : data) {
            out.writeLong(l);
        }
        out.writeByte(0); // end block_states
        if (optionalSkyLight != null) {
            out.writeByte(7);
            out.writeUTF("SkyLight");
            out.writeInt(optionalSkyLight.length);
            out.write(optionalSkyLight);
        }
        out.writeByte(0); // end section
    }

    @Test
    void skipsIncompleteUnlitProtoChunksWhileBakingFullChunks() throws Exception {
        byte[] fullChunk = buildChunkWithStatus(0, 0, "minecraft:full", (byte) 1, true);
        byte[] terrainProto = buildChunkWithStatus(1, 0, "minecraft:terrain", null, false);
        byte[] initLightProto =
                buildChunkWithStatus(2, 0, "minecraft:initialize_light", (byte) 0, false);
        byte[] structProto = buildChunkWithStatus(3, 0, "minecraft:structure_starts", null, false);

        byte[] mca =
                assembleMca(
                        new int[] {0, 1, 2, 3},
                        new int[] {0, 0, 0, 0},
                        new byte[][] {
                            zlibCompress(fullChunk),
                            zlibCompress(terrainProto),
                            zlibCompress(initLightProto),
                            zlibCompress(structProto)
                        });
        McaPureJdkDecoder.RegionBakeResult res =
                McaPureJdkDecoder.decodeRegionToLod1Pages(0, 0, mca, sampleDictionary(), true);
        assertEquals(
                1,
                res.stats().decodedChunks(),
                "Only Status=minecraft:full chunk must be baked; unlit ProtoChunks must be skipped");
        assertEquals(1, res.stats().emittedLod1Sections());
        List<VclodV5Codec.PageNodeEntry> entries =
                res.lod1PagesByPageKey().get(VclodV5Codec.packPageKey(1, 0, 0));
        assertEquals(1, entries.size());
        assertEquals(0, PackedNodeKey.originSectionX(entries.getFirst().nodeKey()));
    }

    @Test
    void usesInRegionHorizontalNeighborsToCullSolidSeamsAndSampleNeighborSkyLight()
            throws Exception {
        // Chunk (0, 0): solid stone cube at Y=4 (SkyLight omitted -> 0 inside stone) + solid roof
        // at Y=5 (SkyLight=0).
        // Chunk (0, 1) [SOUTH]: solid stone cube at Y=4 -> shared SOUTH face of (0,0) Y=4 must be
        // culled!
        // Chunk (1, 0) [EAST]: open sunlit air at Y=4 (SkyLight=0xFF) -> EAST cliff face of (0,0)
        // Y=4 must get sky=15!
        byte[] solidCenter = buildSolidCubeChunk(0, 0, true, false);
        byte[] solidSouth = buildSolidCubeChunk(0, 1, true, false);
        byte[] openAirEast = buildOpenSkyAirChunk(1, 0);

        byte[] mca =
                assembleMca(
                        new int[] {0, 0, 1},
                        new int[] {0, 1, 0},
                        new byte[][] {
                            zlibCompress(solidCenter),
                            zlibCompress(solidSouth),
                            zlibCompress(openAirEast)
                        });
        McaPureJdkDecoder.RegionBakeResult res =
                McaPureJdkDecoder.decodeRegionToLod1Pages(0, 0, mca, sampleDictionary(), true);
        assertEquals(
                3,
                res.stats().decodedChunks(),
                "All 3 full chunks must decode cleanly: " + res.stats());
        List<VclodV5Codec.PageNodeEntry> entries =
                res.lod1PagesByPageKey().get(VclodV5Codec.packPageKey(1, 0, 0));
        VclodV5Codec.PageNodeEntry centerY4 =
                entries.stream()
                        .filter(e ->
                                PackedNodeKey.originSectionX(e.nodeKey()) == 0
                                        && PackedNodeKey.originSectionY(e.nodeKey()) == 4
                                        && PackedNodeKey.originSectionZ(e.nodeKey()) == 0)
                        .findFirst()
                        .orElseThrow();

        int eastQuads = 0;
        int southQuads = 0;
        int[] vq = centerY4.packedVoxelQuads();
        for (int i = 0; i + 1 < vq.length; i += 2) {
            int dir = QuadData.unpackDirectionDir(vq[i]);
            if (dir == 0) { // EAST (+X)
                eastQuads++;
                int sky4 = QuadData.unpackMacroSky4(vq[i]);
                assertEquals(
                        15,
                        sky4,
                        "EAST cliff face of solid mountain section bordering sunlit air neighbor chunk must sample sky=15");
            } else if (dir == 4) { // SOUTH (+Z)
                southQuads++;
            }
        }
        assertTrue(eastQuads > 0, "EAST cliff face bordering open-air neighbor must be emitted");
        assertEquals(
                0,
                southQuads,
                "SOUTH seam face bordering solid neighbor chunk inside .mca must be culled");
    }

    private static byte[] buildChunkWithStatus(
            int cx, int cz, String status, Byte isLightOn, boolean includeSky) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(10);
        out.writeUTF("");
        writeIntTag(out, "DataVersion", 4189);
        writeIntTag(out, "xPos", cx);
        writeIntTag(out, "zPos", cz);
        out.writeByte(8);
        out.writeUTF("Status");
        out.writeUTF(status);
        if (isLightOn != null) {
            out.writeByte(1);
            out.writeUTF("isLightOn");
            out.writeByte(isLightOn);
        }
        out.writeByte(9);
        out.writeUTF("sections");
        out.writeByte(10);
        out.writeInt(1);
        byte[] sky = null;
        if (includeSky) {
            sky = new byte[2048];
            Arrays.fill(sky, (byte) 0xFF);
        }
        writeStoneFloorSection(out, 4, sky);
        out.writeByte(0);
        out.flush();
        return baos.toByteArray();
    }

    private static byte[] buildSolidCubeChunk(int cx, int cz, boolean addRoofY5, boolean includeSky)
            throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(10);
        out.writeUTF("");
        writeIntTag(out, "DataVersion", 4189);
        writeIntTag(out, "xPos", cx);
        writeIntTag(out, "zPos", cz);
        out.writeByte(8);
        out.writeUTF("Status");
        out.writeUTF("minecraft:full");
        out.writeByte(1);
        out.writeUTF("isLightOn");
        out.writeByte(1);
        out.writeByte(9);
        out.writeUTF("sections");
        out.writeByte(10);
        out.writeInt(addRoofY5 ? 4 : 3);
        byte[] zeroSky = new byte[2048];
        writeSolidCubeSection(out, 3, null);
        writeSolidCubeSection(out, 4, includeSky ? zeroSky : null);
        if (addRoofY5) {
            writeSolidCubeSection(out, 5, zeroSky);
        }
        byte[] fullSky = new byte[2048];
        Arrays.fill(fullSky, (byte) 0xFF);
        writeAirSection(out, 6, fullSky);
        out.writeByte(0);
        out.flush();
        return baos.toByteArray();
    }

    private static byte[] buildOpenSkyAirChunk(int cx, int cz) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(10);
        out.writeUTF("");
        writeIntTag(out, "DataVersion", 4189);
        writeIntTag(out, "xPos", cx);
        writeIntTag(out, "zPos", cz);
        out.writeByte(8);
        out.writeUTF("Status");
        out.writeUTF("minecraft:full");
        out.writeByte(1);
        out.writeUTF("isLightOn");
        out.writeByte(1);
        out.writeByte(9);
        out.writeUTF("sections");
        out.writeByte(10);
        out.writeInt(2);
        byte[] fullSky = new byte[2048];
        Arrays.fill(fullSky, (byte) 0xFF);
        writeAirSection(out, 4, fullSky);
        writeAirSection(out, 5, fullSky);
        out.writeByte(0);
        out.flush();
        return baos.toByteArray();
    }

    private static void writeSolidCubeSection(DataOutputStream out, int sy, byte[] optionalSkyLight)
            throws IOException {
        out.writeByte(1);
        out.writeUTF("Y");
        out.writeByte(sy);
        out.writeByte(10);
        out.writeUTF("block_states");
        out.writeByte(9);
        out.writeUTF("palette");
        out.writeByte(10);
        out.writeInt(1);
        writeBlockPaletteEntry(out, "minecraft:stone");
        out.writeByte(0); // end block_states
        if (optionalSkyLight != null) {
            out.writeByte(7);
            out.writeUTF("SkyLight");
            out.writeInt(optionalSkyLight.length);
            out.write(optionalSkyLight);
        }
        out.writeByte(0);
    }

    private static void writeAirSection(DataOutputStream out, int sy, byte[] optionalSkyLight)
            throws IOException {
        out.writeByte(1);
        out.writeUTF("Y");
        out.writeByte(sy);
        out.writeByte(10);
        out.writeUTF("block_states");
        out.writeByte(9);
        out.writeUTF("palette");
        out.writeByte(10);
        out.writeInt(1);
        writeBlockPaletteEntry(out, "minecraft:air");
        out.writeByte(0); // end block_states
        if (optionalSkyLight != null) {
            out.writeByte(7);
            out.writeUTF("SkyLight");
            out.writeInt(optionalSkyLight.length);
            out.write(optionalSkyLight);
        }
        out.writeByte(0);
    }

    private static void set4Bit(long[] data, int idx, int val) {
        int longIdx = idx >>> 4;
        int bitOff = (idx & 15) << 2;
        data[longIdx] = (data[longIdx] & ~(0xFL << bitOff)) | ((val & 0xFL) << bitOff);
    }

    private static void writeIntTag(DataOutputStream out, String name, int val) throws IOException {
        out.writeByte(3);
        out.writeUTF(name);
        out.writeInt(val);
    }

    private static void writeBlockPaletteEntry(DataOutputStream out, String name)
            throws IOException {
        out.writeByte(8);
        out.writeUTF("Name");
        out.writeUTF(name);
        out.writeByte(0);
    }

    private static byte[] zlibCompress(byte[] raw) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DeflaterOutputStream dos = new DeflaterOutputStream(baos)) {
            dos.write(raw);
        }
        return baos.toByteArray();
    }

    private static byte[] assembleMca(int[] lxs, int[] lzs, byte[][] payloads) {
        int sectorCursor = 2;
        int[] offsets = new int[payloads.length];
        int[] counts = new int[payloads.length];
        for (int i = 0; i < payloads.length; i++) {
            int total = 5 + payloads[i].length;
            int sec = (total + 4095) / 4096;
            offsets[i] = sectorCursor;
            counts[i] = sec;
            sectorCursor += sec;
        }
        byte[] mca = new byte[sectorCursor * 4096];
        ByteBuffer buf = ByteBuffer.wrap(mca).order(ByteOrder.BIG_ENDIAN);
        for (int i = 0; i < payloads.length; i++) {
            int idx = ((lzs[i] << 5) | lxs[i]) << 2;
            buf.putInt(idx, (offsets[i] << 8) | (counts[i] & 0xFF));
            int off = offsets[i] * 4096;
            buf.putInt(off, payloads[i].length + 1);
            buf.put(off + 4, (byte) 2); // zlib
            System.arraycopy(payloads[i], 0, mca, off + 5, payloads[i].length);
        }
        return mca;
    }
}
