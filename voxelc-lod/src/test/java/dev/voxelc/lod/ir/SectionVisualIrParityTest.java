package dev.voxelc.lod.ir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.BakeDictionaryCodec;
import dev.voxelc.lod.CanonicalColumnSectionCarrier;
import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.McaPureJdkDecoder;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.schema.world.DecoArchetype;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;

/**
 * Red-first L0 parity tests verifying that online ({@link VoxelSectionSnapshot}-backed) and offline
 * ({@link McaPureJdkDecoder}-backed) {@link SectionVisualIR} produce bit-identical Stream-0 quads,
 * Stream-1 {@link MacroCard16} proxies (including MP RD-edge air-halo walls/fences/redstone), and
 * bottom-up {@code ColumnOpticalState} extraction.
 */
final class SectionVisualIrParityTest {

    @Test
    void onlineAndOfflineSectionVisualIrProduceBitIdenticalGeometryAndMpRdEdgeConnParity()
            throws Exception {
        List<dev.voxelc.lod.VclodCodec.MaterialKey> mats =
                List.of(
                        dev.voxelc.lod.VclodCodec.MaterialKey.SENTINEL,
                        new dev.voxelc.lod.VclodCodec.MaterialKey(
                                "minecraft:block/stone",
                                dev.voxelc.lod.VclodCodec.MaterialKey.ROLE_TOP),
                        new dev.voxelc.lod.VclodCodec.MaterialKey(
                                "minecraft:block/oak_planks#fence_lod1",
                                dev.voxelc.lod.VclodCodec.MaterialKey.ROLE_SIDE),
                        new dev.voxelc.lod.VclodCodec.MaterialKey(
                                "minecraft:block/cobblestone",
                                dev.voxelc.lod.VclodCodec.MaterialKey.ROLE_SIDE),
                        new dev.voxelc.lod.VclodCodec.MaterialKey(
                                "minecraft:block/redstone_dust_line0",
                                dev.voxelc.lod.VclodCodec.MaterialKey.ROLE_TOP));

        long fenceFlags =
                DecoArchetype.packIntoFlags(
                        BlockStateFlagBit.WOODEN_FENCE.mask()
                                | BlockStateFlagBit.STRUCTURAL_LATTICE.mask()
                                | BlockStateFlagBit.CUTOUT.mask(),
                        DecoArchetype.CONNECTED_PROP);
        long wallFlags =
                DecoArchetype.packIntoFlags(
                        BlockStateFlagBit.STRUCTURAL_LATTICE.mask()
                                | BlockStateFlagBit.STRUCTURE.mask()
                                | BlockStateFlagBit.BLOCKS_MOTION.mask(),
                        DecoArchetype.CONNECTED_PROP);
        long redstoneFlags =
                DecoArchetype.packLinearRedstone(
                        DecoArchetype.packIntoFlags(
                                BlockStateFlagBit.CUTOUT.mask()
                                        | BlockStateFlagBit.LIGHT_PERMEABLE.mask(),
                                DecoArchetype.LINEAR_INFRASTRUCTURE),
                        true);

        long fenceSpec =
                BakeDictionaryCodec.packMacroCardSpec(
                        true,
                        MacroCard16.PRIO_P1_FENCE_GRATE,
                        2,
                        64,
                        0b0100, // east=true across unloaded RD edge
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
        long wallSpec =
                BakeDictionaryCodec.packMacroCardSpec(
                        true,
                        MacroCard16.PRIO_P1_FENCE_GRATE,
                        3,
                        64,
                        0b0100, // east=tall across unloaded RD edge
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
        long redstoneSpec =
                BakeDictionaryCodec.packMacroCardSpec(
                        true,
                        MacroCard16.PRIO_P1_FENCE_GRATE,
                        4,
                        16,
                        0b1100, // east=side, west=up
                        false,
                        true,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        MacroCard16.BIAS_CROP_LIFT,
                        0,
                        0,
                        0,
                        false,
                        false,
                        0);

        BakeDictionaryCodec.BakedDictionary dict =
                new BakeDictionaryCodec.BakedDictionary(
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0x11223344L,
                        0x55667788L,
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
                                        "minecraft:oak_fence[east=true,north=false,south=false,west=false]",
                                        fenceFlags,
                                        0,
                                        2,
                                        95,
                                        new int[] {2, 2, 2, 2, 2, 2},
                                        0,
                                        0,
                                        0xFFA2824E,
                                        0,
                                        0x0660_0660_0660_0660L,
                                        fenceSpec),
                                new BakeDictionaryCodec.StateEntry(
                                        "minecraft:cobblestone_wall[east=tall,north=none,south=none,up=true,west=none]",
                                        wallFlags,
                                        0,
                                        2,
                                        90,
                                        new int[] {3, 3, 3, 3, 3, 3},
                                        0,
                                        0,
                                        0xFF7D7D7D,
                                        0,
                                        0x0660_0660_0660_0660L,
                                        wallSpec),
                                new BakeDictionaryCodec.StateEntry(
                                        "minecraft:redstone_wire[east=side,north=none,power=12,south=none,west=up]",
                                        redstoneFlags,
                                        0,
                                        2,
                                        40,
                                        new int[] {4, 4, 4, 4, 4, 4},
                                        0,
                                        0,
                                        0xFFAA0000,
                                        0,
                                        0x0000_0000_0000_FFFFL,
                                        redstoneSpec)),
                        List.of(
                                new BakeDictionaryCodec.BiomeColorEntry(
                                        "minecraft:plains",
                                        0xFF91BD59,
                                        0xFF77AB2F,
                                        0xFF3F76E4,
                                        0)));

        BlockStateDescriptorTable desc = dict.toDescriptorTable();
        int stoneId = dict.resolveStateId("minecraft:stone", Map.of());
        int fenceId =
                dict.resolveStateId(
                        "minecraft:oak_fence",
                        Map.of(
                                "east", "true", "north", "false", "south", "false", "west",
                                "false"));
        int wallId =
                dict.resolveStateId(
                        "minecraft:cobblestone_wall",
                        Map.of(
                                "east", "tall", "north", "none", "south", "none", "up", "true",
                                "west", "none"));
        int redstoneId =
                dict.resolveStateId(
                        "minecraft:redstone_wire",
                        Map.of(
                                "east", "side", "north", "none", "power", "12", "south", "none",
                                "west", "up"));

        // Online SectionVisualIR from VoxelSectionSnapshot (unloaded east neighbor chunk -> air
        // halo at x=16!)
        int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] haloLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] haloBiomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(haloLight, (byte) 0xF0);
        // Zero out unloaded East/West/North/South/Down borders to mirror single-section
        // McaPureJdkDecoder chunk.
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
            }
        }
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                haloStates[VoxelSectionSnapshot.index(x, 0, z)] = stoneId;
                haloStates[VoxelSectionSnapshot.index(x, 1, z)] = stoneId;
            }
        }
        // Place MP RD-edge connected fence, wall, and redstone dust right against unloaded x=15
        // boundary.
        haloStates[VoxelSectionSnapshot.index(15, 2, 4)] = fenceId;
        haloStates[VoxelSectionSnapshot.index(15, 2, 8)] = wallId;
        for (int x = 10; x <= 15; x++) {
            haloStates[VoxelSectionSnapshot.index(x, 2, 12)] = redstoneId;
        }
        int residentMask =
                (1 << 2) | (1 << 3); // center column resident, horizontal neighbors unloaded
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        residentMask,
                        true,
                        haloStates,
                        haloLight,
                        haloBiomes);

        int[] biome3 = new int[3];
        dict.resolveBiomeColors("minecraft:plains", 8, 8, biome3);
        long sectionKey = PackedNodeKey.fromSection(0, 0, 4, 0);
        SectionVisualIR onlineIr = new SectionVisualIR();
        onlineIr.copyFromVoxelSectionView(sectionKey, snap, biome3[0], biome3[1], biome3[2]);
        CanonicalColumnSectionCarrier.ExtractedSection online =
                CanonicalColumnSectionCarrier.extractLod1Section(onlineIr, desc, false, false);
        assertNotNull(online);

        // Offline McaPureJdkDecoder from identical NBT chunk!
        byte[] mca = buildSingleSectionMca(0, 0, 4, stoneId, fenceId, wallId, redstoneId, dict);
        McaPureJdkDecoder.RegionBakeResult offlineRes =
                McaPureJdkDecoder.decodeRegionToLod1Pages(0, 0, mca, dict, true);
        VclodV5Codec.PageNodeEntry offlineNode =
                offlineRes.lod1PagesByPageKey().get(VclodV5Codec.packPageKey(1, 0, 0)).getFirst();

        // Bit-identical Stream-0 quads, Stream-1 MacroCard16 proxies, visibilityMask, uniformLight,
        // octantFullOpaque8!
        assertArrayEquals(
                offlineNode.packedVoxelQuads(),
                online.pageNodeEntry().packedVoxelQuads(),
                "Online and offline SectionVisualIR must produce bit-identical Stream-0 voxel quads");
        assertArrayEquals(
                offlineNode.macroCards16(),
                online.pageNodeEntry().macroCards16(),
                "Online and offline SectionVisualIR must produce bit-identical Stream-1 MacroCard16 proxies");
        assertEquals(offlineNode.visibilityMask(), online.pageNodeEntry().visibilityMask());
        assertEquals(offlineNode.uniformLight(), online.pageNodeEntry().uniformLight());
        assertEquals(offlineNode.nodeFullOpaque8(), online.pageNodeEntry().nodeFullOpaque8());

        // Verify the isolated RD-edge fence at x=15 (against air halo) STILL emitted its P1 card!
        assertTrue(
                online.pageNodeEntry().macroCards16().length >= 3 * MacroCard16.INT_STRIDE,
                "MP RD-edge fence, wall, and 1D redstone chain must all emit P1 cards across air halo");
    }

    @Test
    void bottomUpColumnOpticalStateCarriesBitIdenticallyThroughSectionVisualIr() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        int sand = 1, water = 2, kelp = 3;
        b.set(
                sand,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                0,
                0xFFE3D295,
                1.0f,
                0.0f);
        b.set(
                water,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                20,
                0,
                0xBC3F76E4,
                1.0f,
                0.0f);
        b.set(
                kelp,
                BlockStateFlagBit.SUBMERGED_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.40f,
                25,
                0,
                0xFF2E8B47,
                0.8f,
                0.2f);
        BlockStateDescriptorTable desc = b.build();

        int[] sy2Halo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        int[] sy3Halo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    int sid = (y <= 1) ? sand : ((x == 4 && z == 4 && y <= 14) ? kelp : water);
                    sy2Halo[VoxelSectionSnapshot.index(x, y, z)] = sid;
                    if (y <= 10) {
                        sy3Halo[VoxelSectionSnapshot.index(x, y, z)] = water;
                    }
                    if (y == 15) {
                        sy3Halo[VoxelSectionSnapshot.index(x, -1, z)] = sid;
                    }
                    if (y == 0) {
                        sy2Halo[VoxelSectionSnapshot.index(x, 16, z)] = water;
                    }
                }
            }
        }

        VoxelSectionSnapshot snap2 =
                new VoxelSectionSnapshot(
                        0, 2, 0, 1L, 1L, false, 0x3F, true, sy2Halo, light, biomes);
        VoxelSectionSnapshot snap3 =
                new VoxelSectionSnapshot(
                        0, 3, 0, 1L, 1L, false, 0x3F, true, sy3Halo, light, biomes);

        // Path A: stateful ColumnOpticalState across sy=2 -> sy=3 (offline McaPureJdkDecoder path)
        CanonicalColumnSectionCarrier.ColumnOpticalState stateful =
                new CanonicalColumnSectionCarrier.ColumnOpticalState();
        SectionVisualIR irA2 = new SectionVisualIR();
        irA2.copyFromVoxelSectionView(
                PackedNodeKey.packLod0(0, 2, 0), snap2, 0xFF79C05A, 0xFF59AE30, 0xFF3F76E4);
        CanonicalColumnSectionCarrier.extractLod1Section(irA2, desc, stateful, false, false);
        SectionVisualIR irA3 = new SectionVisualIR();
        irA3.copyFromVoxelSectionView(
                PackedNodeKey.packLod0(0, 3, 0), snap3, 0xFF79C05A, 0xFF59AE30, 0xFF3F76E4);
        CanonicalColumnSectionCarrier.ExtractedSection outA =
                CanonicalColumnSectionCarrier.extractLod1Section(
                        irA3, desc, stateful, false, false);

        // Path B: pre-populated IR column optical state (online CowSectionSnapshot path)
        CanonicalColumnSectionCarrier.ColumnOpticalState prebuilt =
                new CanonicalColumnSectionCarrier.ColumnOpticalState();
        prebuilt.advanceSectionBottomUp(snap2, 2, desc);
        SectionVisualIR irB3 = new SectionVisualIR();
        irB3.copyFromVoxelSectionView(
                PackedNodeKey.packLod0(0, 3, 0), snap3, 0xFF79C05A, 0xFF59AE30, 0xFF3F76E4);
        prebuilt.copyIntoIr(irB3);
        CanonicalColumnSectionCarrier.ExtractedSection outB =
                CanonicalColumnSectionCarrier.extractLod1Section(irB3, desc, false, false);

        assertNotNull(outA);
        assertNotNull(outB);
        assertArrayEquals(
                outA.pageNodeEntry().packedVoxelQuads(),
                outB.pageNodeEntry().packedVoxelQuads(),
                "Prebuilt IR ColumnOpticalState and sequential ColumnOpticalState must yield bit-identical water quads");
    }

    private static byte[] buildSingleSectionMca(
            int cx,
            int cz,
            int sy,
            int stoneId,
            int fenceId,
            int wallId,
            int redstoneId,
            BakeDictionaryCodec.BakedDictionary dict)
            throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(10);
        out.writeUTF("");
        out.writeByte(3);
        out.writeUTF("DataVersion");
        out.writeInt(5023);
        out.writeByte(3);
        out.writeUTF("xPos");
        out.writeInt(cx);
        out.writeByte(3);
        out.writeUTF("zPos");
        out.writeInt(cz);
        out.writeByte(8);
        out.writeUTF("Status");
        out.writeUTF("minecraft:full");
        out.writeByte(1);
        out.writeUTF("isLightOn");
        out.writeByte(1);
        out.writeByte(9);
        out.writeUTF("sections");
        out.writeByte(10);
        out.writeInt(1);
        out.writeByte(1);
        out.writeUTF("Y");
        out.writeByte(sy);

        out.writeByte(10);
        out.writeUTF("block_states");
        out.writeByte(9);
        out.writeUTF("palette");
        out.writeByte(10);
        out.writeInt(5);
        // 0: air, 1: stone, 2: fence, 3: wall, 4: redstone
        writeStr(out, "", "minecraft:air");
        writeStr(out, "", "minecraft:stone");
        writePropsEntry(
                out,
                "minecraft:oak_fence",
                Map.of("east", "true", "north", "false", "south", "false", "west", "false"));
        writePropsEntry(
                out,
                "minecraft:cobblestone_wall",
                Map.of(
                        "east", "tall", "north", "none", "south", "none", "up", "true", "west",
                        "none"));
        writePropsEntry(
                out,
                "minecraft:redstone_wire",
                Map.of(
                        "east", "side", "north", "none", "power", "12", "south", "none", "west",
                        "up"));

        long[] data = new long[256];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                set4Bit(data, (0 << 8) | (z << 4) | x, 1);
                set4Bit(data, (1 << 8) | (z << 4) | x, 1);
            }
        }
        set4Bit(data, (2 << 8) | (4 << 4) | 15, 2);
        set4Bit(data, (2 << 8) | (8 << 4) | 15, 3);
        for (int x = 10; x <= 15; x++) {
            set4Bit(data, (2 << 8) | (12 << 4) | x, 4);
        }
        out.writeByte(12);
        out.writeUTF("data");
        out.writeInt(data.length);
        for (long l : data) {
            out.writeLong(l);
        }
        out.writeByte(0); // end block_states

        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);
        out.writeByte(7);
        out.writeUTF("SkyLight");
        out.writeInt(sky.length);
        out.write(sky);
        out.writeByte(0); // end section
        out.writeByte(0); // end root
        out.flush();

        byte[] compressed;
        try (ByteArrayOutputStream zb = new ByteArrayOutputStream();
                DeflaterOutputStream dos = new DeflaterOutputStream(zb)) {
            dos.write(baos.toByteArray());
            dos.finish();
            compressed = zb.toByteArray();
        }
        int sectors = (5 + compressed.length + 4095) / 4096;
        byte[] mca = new byte[(2 + sectors) * 4096];
        ByteBuffer hdr = ByteBuffer.wrap(mca).order(ByteOrder.BIG_ENDIAN);
        hdr.putInt(0, (2 << 8) | (sectors & 0xFF));
        int off = 2 * 4096;
        hdr.putInt(off, compressed.length + 1);
        mca[off + 4] = 2;
        System.arraycopy(compressed, 0, mca, off + 5, compressed.length);
        return mca;
    }

    private static void writeStr(DataOutputStream out, String key, String val) throws IOException {
        out.writeByte(8);
        out.writeUTF(key);
        out.writeUTF(val);
        out.writeByte(0);
    }

    private static void writePropsEntry(DataOutputStream out, String id, Map<String, String> props)
            throws IOException {
        out.writeByte(8);
        out.writeUTF("id");
        out.writeUTF(id);
        out.writeByte(10);
        out.writeUTF("properties");
        for (Map.Entry<String, String> e : props.entrySet()) {
            out.writeByte(8);
            out.writeUTF(e.getKey());
            out.writeUTF(e.getValue());
        }
        out.writeByte(0);
        out.writeByte(0);
    }

    private static void set4Bit(long[] data, int idx, int val) {
        int longIdx = idx >>> 4;
        int bitOff = (idx & 15) << 2;
        data[longIdx] = (data[longIdx] & ~(0xFL << bitOff)) | ((val & 0xFL) << bitOff);
    }
}
