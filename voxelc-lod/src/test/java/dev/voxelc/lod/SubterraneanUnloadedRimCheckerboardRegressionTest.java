package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * TDD regression suite for Epoch-11 subterranean unloaded-rim fake walls &amp; {@code LOD 2} {@code
 * 16 m} checkerboard prevention.
 */
final class SubterraneanUnloadedRimCheckerboardRegressionTest {

    private static final int STONE = 1;
    private static final int DEEPSLATE = 2;
    private static final int BEDROCK = 3;

    private static BlockStateDescriptorTable buildDescriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        long fullOpaque =
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.BLOCKS_MOTION.mask();
        for (int sid = 1; sid <= 3; sid++) {
            b.set(
                    sid,
                    fullOpaque,
                    0,
                    0,
                    1.0f,
                    new int[] {sid, sid, sid, sid, sid, sid},
                    0,
                    0,
                    0xFF606060,
                    0f,
                    0f,
                    -1L);
        }
        return b.build();
    }

    @Test
    void deepUndergroundUnloadedHorizontalNeighborEmitsZeroFakeWalls() {
        BlockStateDescriptorTable desc = buildDescriptors();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light =
                new byte[VoxelSectionSnapshot.HALO_VOLUME]; // All 0x00 -> sectionMaxSky == 0!

        // Solid deepslate + bedrock floor section (sy = -4), surrounded by solid stone on EAST
        // (+X), SOUTH (+Z), UP (+Y),
        // while WEST (-X) and NORTH (-Z) chunks already unloaded (residentMask missing bits 1 & 5,
        // halo = AIR).
        for (int y = 0; y < 16; y++) {
            int sid = (y == 0) ? BEDROCK : DEEPSLATE;
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = sid;
                }
            }
            for (int z = 0; z < 16; z++) {
                states[VoxelSectionSnapshot.index(16, y, z)] = sid; // EAST resident solid
            }
            for (int x = 0; x < 16; x++) {
                states[VoxelSectionSnapshot.index(x, y, 16)] = sid; // SOUTH resident solid
            }
        }
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                states[VoxelSectionSnapshot.index(x, 16, z)] = DEEPSLATE; // UP resident solid
            }
        }
        int residentMask =
                (1 << QuadDirection.EAST.dir())
                        | (1 << QuadDirection.UP.dir())
                        | (1 << QuadDirection.DOWN.dir())
                        | (1 << QuadDirection.SOUTH.dir());
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        305,
                        -4,
                        234,
                        1L,
                        1L,
                        false,
                        residentMask,
                        true,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);

        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);

        int westQuads = 0;
        int northQuads = 0;
        int downQuads = 0;
        int[] vq = lod1.packedVoxelQuads();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadDirection d = QuadDirection.fromDir((vq[q] >>> 20) & 7);
            if (d == QuadDirection.WEST) {
                westQuads++;
            } else if (d == QuadDirection.NORTH) {
                northQuads++;
            } else if (d == QuadDirection.DOWN) {
                downQuads++;
            }
        }
        assertEquals(
                0,
                westQuads,
                "Deep dark underground section (sectionMaxSky==0) must NOT emit fake WEST walls into unloaded neighbor");
        assertEquals(
                0,
                northQuads,
                "Deep dark underground section (sectionMaxSky==0) must NOT emit fake NORTH walls into unloaded neighbor");
        assertTrue(downQuads >= 1, "Bedrock DOWN floor at sy=-4 must still be preserved");
    }

    @Test
    void sunlitSectionBuriedMountainColumnAtUnloadedRimNeverGetsSky14Fallback() {
        BlockStateDescriptorTable desc = buildDescriptors();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];

        // Section sy = 3:
        // - x = 0..7: solid stone y = 0..15 AND y = 16 top halo (buried beneath mountain, zero sky
        // light inside column)
        // - x = 8..15: open air at y = 8..16 with sky = 15 (so sectionMaxSky() == 15!)
        // - WEST (-X) neighbor unloaded (bit 1 = 0).
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 8; x++) {
                for (int y = 0; y <= 16; y++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
            for (int x = 8; x < 16; x++) {
                for (int y = 0; y < 8; y++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
                for (int y = 8; y <= 16; y++) {
                    light[VoxelSectionSnapshot.index(x, y, z)] = (byte) 0xF0;
                }
            }
            // Resident EAST/SOUTH/NORTH solid stone
            for (int y = 0; y < 16; y++) {
                states[VoxelSectionSnapshot.index(16, y, z)] = STONE;
            }
        }
        int residentMask = 0x3F & ~(1 << QuadDirection.WEST.dir());
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        305,
                        3,
                        234,
                        1L,
                        1L,
                        false,
                        residentMask,
                        true,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);

        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);

        int[] vq = lod1.packedVoxelQuads();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            if (qd.direction() == QuadDirection.WEST && qd.x() == 0) {
                int sky = QuadData.unpackMacroSky4(vq[q]);
                assertEquals(
                        0,
                        sky,
                        "Mountain-buried solid column (opaque through y=16 top halo) at unloaded WEST rim "
                                + "must stay sky=0 instead of receiving sky=14 checkerboard fallback, got "
                                + qd);
            }
        }
    }

    @Test
    void currentGeometryEpochBumpedTo11AndRejectsEpoch10() {
        assertEquals(
                13,
                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                "CURRENT_GEOMETRY_EPOCH must bump to 13 so stale Epoch-12 log_top caches hard-drop cleanly");
        ByteBuffer hdr =
                ByteBuffer.allocate(VclodV5Codec.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5Codec.writeHeader(hdr, 0, 10, 0x1234L, 1, 64, 0x5678);
        assertEquals(
                VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH,
                VclodV5Codec.parseAndValidateHeader(
                                hdr, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0x1234L)
                        .status());
    }
}
