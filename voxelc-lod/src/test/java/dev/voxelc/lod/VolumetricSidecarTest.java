package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for Epoch-4 {@link VolumetricSidecar}, {@code CURRENT_GEOMETRY_EPOCH 3 -> 4},
 * {@code 0 B} exemption rules (air, {@code 0xFF}, {@code LOD 2..4}), and the {@code 4 B -> 2 B}
 * kill-switch.
 */
final class VolumetricSidecarTest {

    @Test
    void geometryEpochBumpedToTenAndRejectsLegacyEpochPages() {
        assertEquals(13, VclodV5Codec.CURRENT_GEOMETRY_EPOCH);
        ByteBuffer hdr =
                ByteBuffer.allocate(VclodV5Codec.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (int legacyEpoch = 3; legacyEpoch <= 12; legacyEpoch++) {
            VclodV5Codec.writeHeader(hdr, 0, legacyEpoch, 0L, 1, 64, 0);
            VclodV5Codec.PageHeader parsed =
                    VclodV5Codec.parseAndValidateHeader(
                            hdr, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L);
            assertEquals(VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH, parsed.status());
        }
    }

    @Test
    void sidecarIsZeroBytesOnAirFullOpaque255AndLod2Through4() {
        assertFalse(VolumetricSidecar.shouldEmit(1, (byte) 0xFF, true));
        assertFalse(VolumetricSidecar.shouldEmit(1, (byte) 0x55, false));
        assertFalse(VolumetricSidecar.shouldEmit(2, (byte) 0x55, true));
        assertFalse(VolumetricSidecar.shouldEmit(3, (byte) 0x00, true));
        assertFalse(VolumetricSidecar.shouldEmit(4, (byte) 0x00, true));
        assertTrue(VolumetricSidecar.shouldEmit(1, (byte) 0x0F, true));

        byte[] sampleSidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                new long[] {0x1L, 0, 0, 0, 0, 0, 0, 0},
                                new long[0],
                                1L,
                                0L,
                                new long[] {0x1L, 0, 0, 0, 0, 0, 0, 0},
                                new int[] {
                                    VolumetricSidecar.packCellOpticalWord4B(15, 15, 15, 15, 0, 0, 0)
                                },
                                false));
        int[] vq = {0x0020_0001, 1};
        int[] pal = {0xFFFFFFFF};
        VclodV5Codec.PageNodeEntry buried =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 1, 2, 1),
                        (byte) 1,
                        (byte) 0xFF,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 32,
                        (short) 47,
                        vq,
                        new int[0],
                        pal,
                        sampleSidecar);
        VclodV5Codec.PageNodeEntry lod2 =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(2, 0, 0, 0),
                        (byte) 2,
                        (byte) 0x0F,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 0,
                        (short) 63,
                        vq,
                        new int[0],
                        pal,
                        sampleSidecar);

        VclodCodec.ReusableByteBuffer buf = new VclodCodec.ReusableByteBuffer(4096);
        int rawLen =
                VclodV5Codec.encodeRawPage(
                        List.of(buried, lod2), VclodCodec.IDENTITY_KEY_LOOKUP, buf);
        VclodV5Codec.DecodedPage decoded =
                VclodV5Codec.decodeRawPage(
                        ByteBuffer.wrap(buf.array(), 0, rawLen).order(ByteOrder.LITTLE_ENDIAN),
                        0,
                        rawLen,
                        2,
                        VclodCodec.IDENTITY_ID_RESOLVER);
        assertEquals(0, decoded.nodes().get(0).volumetricSidecar().length);
        assertEquals(0, decoded.nodes().get(1).volumetricSidecar().length);
    }

    @Test
    void sidecarRoundTripsSurfaceAndFluidSectionsUnderAmortized64BPerSectionBudget() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(3);
        b.set(
                0,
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
                1,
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
                2,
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
        BlockStateDescriptorTable desc = b.build();

        int[] halo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 8; y++) {
                    halo[VoxelSectionSnapshot.index(x, y, z)] = 1;
                }
                if (x >= 8 && z >= 8) {
                    halo[VoxelSectionSnapshot.index(x, 8, z)] = 2;
                    halo[VoxelSectionSnapshot.index(x, 9, z)] = 2;
                }
            }
        }
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        2,
                        4,
                        2,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        halo,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection sec =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap, desc, 0xFF79C05A, 0xFF59AE30, 0xFF3F76E4, null, 4);
        assertTrue(
                sec.volumetricSidecar().length > 0,
                "Mixed terrain + water surface LOD 1 section must emit sidecar");

        VolumetricSidecar.SectionSidecar parsed = VolumetricSidecar.decode(sec.volumetricSidecar());
        assertNotNull(parsed);
        assertTrue(parsed.hasFluidMask());
        assertFalse(parsed.compact2B());
        assertTrue(parsed.topOccupied64() != 0L);

        // Amortized across a realistic 24-section column (18 air 0B, 4 buried rock 0B, 2
        // surface/cave):
        double amortizedRaw = (sec.volumetricSidecar().length * 2.0) / 24.0;
        assertTrue(
                amortizedRaw <= VolumetricSidecar.AMORTIZED_BYTES_PER_SECTION_BUDGET,
                "Expected <= 64 B/section amortized sidecar, got " + amortizedRaw);

        // Full encodeRawPage -> decodeRawPage + 0 B heap off-heap decode round-trip!
        VclodV5Codec.PageNodeEntry entry =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 2, 4, 2),
                        (byte) 1,
                        (byte) 0x0F,
                        sec.uniformLight(),
                        sec.visibilityMask(),
                        (short) 64,
                        (short) 79,
                        sec.packedVoxelQuads(),
                        sec.macroCards16(),
                        sec.biomePalette(),
                        sec.volumetricSidecar());
        VclodCodec.ReusableByteBuffer raw = new VclodCodec.ReusableByteBuffer(8192);
        int rawLen =
                VclodV5Codec.encodeRawPage(List.of(entry), VclodCodec.IDENTITY_KEY_LOOKUP, raw);
        ByteBuffer rawWrap = ByteBuffer.wrap(raw.array(), 0, rawLen).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5Codec.DecodedPage dec =
                VclodV5Codec.decodeRawPage(rawWrap, 0, rawLen, 1, VclodCodec.IDENTITY_ID_RESOLVER);
        assertArrayEquals(sec.volumetricSidecar(), dec.nodes().getFirst().volumetricSidecar());

        VclodV5Codec.OffHeapPageDecodeScratch offHeap =
                new VclodV5Codec.OffHeapPageDecodeScratch(4096, 4096);
        int offHeapCount =
                VclodV5Codec.decodeRawPageIntoOffHeap(
                        ByteBuffer.allocateDirect(rawLen)
                                .order(ByteOrder.LITTLE_ENDIAN)
                                .put(raw.array(), 0, rawLen)
                                .flip(),
                        0,
                        rawLen,
                        1,
                        VclodCodec.IDENTITY_ID_RESOLVER,
                        null,
                        offHeap,
                        false);
        assertEquals(1, offHeapCount);
        assertEquals(sec.volumetricSidecar().length, offHeap.entrySidecarByteLength(0));
    }

    @Test
    void killSwitchDegradesFourByteWordsToTwoByteCompactModeWhenBudgetExceeded() {
        long[] solid = {0xFFFFFFFFFFFFFFFFL, 0L, 0L, 0L, 0L, 0L, 0L, 0L};
        long[] optMask = {0xFFFFFFFFFFFFFFFFL, 0L, 0L, 0L, 0L, 0L, 0L, 0L};
        int[] words4B = new int[64];
        for (int i = 0; i < 64; i++) {
            words4B[i] =
                    VolumetricSidecar.packCellOpticalWord4B(
                            12, 12, 12, 9, i & 7, 4, VolumetricSidecar.ROLE_SOLID);
        }
        byte[] full4B =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                solid, new long[0], -1L, 0L, optMask, words4B, false));
        assertTrue(VolumetricSidecar.shouldDegradeToCompact2B(400L, full4B.length, 100_000L));
        assertTrue(VolumetricSidecar.shouldDegradeToCompact2B(10_000L, full4B.length, 3_000_000L));
        assertFalse(VolumetricSidecar.shouldDegradeToCompact2B(10_000L, full4B.length, 500_000L));

        byte[] compact2B = VolumetricSidecar.rewriteAsCompact2B(full4B);
        assertEquals(
                full4B.length - 128, compact2B.length, "4 B -> 2 B must halve optical word bytes");
        VolumetricSidecar.SectionSidecar decoded = VolumetricSidecar.decode(compact2B);
        assertNotNull(decoded);
        assertTrue(decoded.compact2B());
        assertEquals(12, VolumetricSidecar.unpackAlphaX4(decoded.opticalWords()[0]));
        assertEquals(9, VolumetricSidecar.unpackSigmaOrFill4(decoded.opticalWords()[0]));
    }
}
