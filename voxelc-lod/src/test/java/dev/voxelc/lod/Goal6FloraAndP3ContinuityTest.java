package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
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
 * L0 contract tests for Track {@code U3.1} {@code FR-5} {@code GOAL-6}:
 *
 * <ul>
 *   <li>Section-floor {@code y = 0} crop support on non-full-cube {@code BLOCKS_MOTION && !FLUID}
 *       farmland/path blocks.
 *   <li>Stratified {@code evenPitch}-first Morton {@code P3} trim eliminating half-chunk baldness
 *       across all four quadrants under {@code 256}-card node pressure.
 *   <li>Pack/decode {@code dSurv <= 650 m}-filtered {@code LOD 2 P3} continuity ({@code <=
 *       48/node}, {@code <= 2.2 MiB} RAM cap, skipped cleanly when {@code STATIC_GENERAL_QUAD >=
 *       64%}).
 * </ul>
 */
final class Goal6FloraAndP3ContinuityTest {

    private static final int STONE = 1;
    private static final int FARMLAND = 2;
    private static final int WATER = 3;
    private static final int WHEAT = 4;
    private static final int POPPY = 5;
    private static final int BAMBOO = 6;

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        b.set(
                STONE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask()
                        | BlockStateFlagBit.SOIL_SUPPORT.mask(),
                0,
                0,
                1.0f,
                10,
                0,
                0xFF7D7D7D,
                0f,
                0f);
        b.set(
                FARMLAND,
                BlockStateFlagBit.BLOCKS_MOTION.mask() | BlockStateFlagBit.SOIL_SUPPORT.mask(),
                0,
                0,
                0.9375f,
                11,
                0,
                0xFF5D3A1A,
                0f,
                0f);
        b.set(
                WATER,
                BlockStateFlagBit.FLUID.mask() | BlockStateFlagBit.TRANSLUCENT.mask(),
                0,
                0,
                0.74f,
                12,
                0,
                0xFF3F76E4,
                0f,
                0f);
        b.set(
                WHEAT,
                BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.45f,
                20,
                0,
                0xFFE6C83A,
                0.85f,
                0.8f);
        b.set(
                POPPY,
                BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.30f,
                21,
                0,
                0xFFE03030,
                0.50f,
                0.4f);
        b.set(
                BAMBOO,
                BlockStateFlagBit.VERTICAL_COLUMN.mask()
                        | BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask()
                        | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.35f,
                30,
                0,
                0xFF5FA028,
                0f,
                0f);
        return b.build();
    }

    private static VoxelSectionSnapshot snapshotFrom(int[] blocks) {
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(biomes, 1);
        return new VoxelSectionSnapshot(0, 4, 0, 1L, 1L, false, 0x3F, true, blocks, light, biomes);
    }

    @Test
    void sectionFloorY0CropsSurviveOnNonFullCubeFarmlandAndRejectWaterBelow() {
        BlockStateDescriptorTable desc = descriptors();
        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                // Farmland sits at y = -1 across most of section; water occupies x=14..15 at y =
                // -1!
                boolean wet = x >= 14;
                blocks[VoxelSectionSnapshot.index(x, -1, z)] = wet ? WATER : FARMLAND;
                if (!wet && (x & 1) == 0 && (z & 1) == 0) {
                    blocks[VoxelSectionSnapshot.index(x, 0, z)] = WHEAT;
                }
            }
        }
        // Plant one stray wheat directly above water at (14, 0, 2) -> must NOT trigger farmland
        // floor!
        blocks[VoxelSectionSnapshot.index(14, 0, 2)] = WHEAT;

        VoxelSectionSnapshot snap = snapshotFrom(blocks);
        MacroCellAggregator.MacroCellGridSoa grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult res =
                MacroStream1ProxyExtractor.extract(1, snap, grid, desc, 0xFF79C05A, 0xFF59AE30);

        int[] cards = res.cards4();
        int wheatCount = 0;
        boolean sawWaterSupported = false;
        for (int i = 0; i < res.cardCount(); i++) {
            int b = i * MacroCard16.INT_STRIDE;
            int w0 = cards[b];
            int w3 = cards[b + 3];
            if (MacroCard16.unpackPrio2(w3) == MacroCard16.PRIO_P3_CROP_FLORA) {
                wheatCount++;
                int wx = MacroCard16.unpackOxQ(w0) / MacroCard16.UNITS_PER_METER;
                if (wx >= 14) {
                    sawWaterSupported = true;
                }
            }
        }
        assertTrue(
                wheatCount >= 16,
                "y=0 wheat on BLOCKS_MOTION farmland must emit P3 crop cards, got " + wheatCount);
        assertFalse(sawWaterSupported, "FLUID below y=0 must never support P3 crops");
    }

    @Test
    void stratifiedEvenPitchFirstMortonTrimPreventsHalfChunkBaldnessUnderCapPressure() {
        BlockStateDescriptorTable desc = descriptors();
        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                blocks[VoxelSectionSnapshot.index(x, 0, z)] = STONE;
                // Place 64 distinct flora cells across all 8x8 2m cells (mix of wheat & poppy so
                // stitches don't erase)
                if ((x & 1) == 0 && (z & 1) == 0) {
                    blocks[VoxelSectionSnapshot.index(x, 1, z)] =
                            (((x ^ z) & 2) == 0) ? WHEAT : POPPY;
                }
                // Fill upper volume (y=4..12) with many short non-contiguous bamboo stalks (P2 >
                // 180 cards) to trip cap!
                if (x < 14 && (z & 1) == 0 && (x & 1) == 0) {
                    blocks[VoxelSectionSnapshot.index(x, 4, z)] = BAMBOO;
                    blocks[VoxelSectionSnapshot.index(x, 7, z)] = BAMBOO;
                    blocks[VoxelSectionSnapshot.index(x, 10, z)] = BAMBOO;
                    blocks[VoxelSectionSnapshot.index(x, 13, z)] = BAMBOO;
                }
            }
        }

        VoxelSectionSnapshot snap = snapshotFrom(blocks);
        MacroCellAggregator.MacroCellGridSoa grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult res =
                MacroStream1ProxyExtractor.extract(1, snap, grid, desc, 0xFF79C05A, 0xFF59AE30);

        assertEquals(MacroStream1ProxyExtractor.CAP_LOD1_NODE, res.cardCount());
        int evenCode =
                MacroCard16.encodeSurvivalDistMeters(
                        MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS);
        int oddCode =
                MacroCard16.encodeSurvivalDistMeters(
                        MacroStream1ProxyExtractor.P3_ODD_SURVIVAL_METERS);
        int[] quadHits = new int[4];
        int p3OddKept = 0;
        int p3EvenKept = 0;
        int[] cards = res.cards4();
        for (int i = 0; i < res.cardCount(); i++) {
            int b = i * MacroCard16.INT_STRIDE;
            int w3 = cards[b + 3];
            if (MacroCard16.unpackPrio2(w3) != MacroCard16.PRIO_P3_CROP_FLORA) {
                continue;
            }
            int dCode = MacroCard16.gpuSurvKey(cards[b + 2]);
            if (dCode == evenCode) p3EvenKept++;
            if (dCode == oddCode) p3OddKept++;
            int x = MacroCard16.unpackOxQ(cards[b]) / MacroCard16.UNITS_PER_METER;
            int z = MacroCard16.unpackOzQ(cards[b]) / MacroCard16.UNITS_PER_METER;
            quadHits[((z >= 8) ? 2 : 0) | ((x >= 8) ? 1 : 0)]++;
        }
        assertTrue(p3EvenKept > 0, "evenPitch P3 cards must survive priority trim");
        if (p3OddKept > 0) {
            assertTrue(
                    p3EvenKept >= 16,
                    "All evenPitch P3 cards must survive before any oddPitch P3 card drops");
        }
        for (int q = 0; q < 4; q++) {
            assertTrue(
                    quadHits[q] > 0,
                    "Stratified Morton trim must leave P3 coverage in quadrant " + q);
        }
    }

    @Test
    void lod2DSurvFilteredP3CapsAt48AndSkipsAt64PctOr2200KiBBudget() {
        int evenCode =
                MacroCard16.encodeSurvivalDistMeters(
                        MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS);
        int oddCode =
                MacroCard16.encodeSurvivalDistMeters(
                        MacroStream1ProxyExtractor.P3_ODD_SURVIVAL_METERS);
        int[][] octants = new int[8][];
        // Put 12 evenPitch P3 cards (650m -> 96 total across 8 octants > 48 cap!) + 4 oddPitch
        // (380m -> dropped)
        for (int oct = 0; oct < 8; oct++) {
            int[] arr = new int[16 * MacroCard16.INT_STRIDE];
            for (int i = 0; i < 16; i++) {
                int b = i * MacroCard16.INT_STRIDE;
                int xq = (i % 4) * 16;
                int zq = (i / 4) * 16;
                int dCode = (i < 12) ? evenCode : oddCode;
                arr[b] = MacroCard16.packW0(xq, 4, zq, 4 + (i & 1), MacroCard16.BIAS_CROP_LIFT);
                arr[b + 1] =
                        MacroCard16.packW1(4, 4, 20, GeneralQuadLayout.LAYER_CUTOUT, true, true);
                arr[b + 2] = MacroCard16.packW2(0xE6C83A, dCode);
                arr[b + 3] =
                        MacroCard16.packRuntimeMatHi4(
                                MacroCard16.packW3(
                                        15,
                                        0,
                                        0,
                                        0,
                                        0,
                                        MacroCard16.PRIO_P3_CROP_FLORA,
                                        0,
                                        false,
                                        false,
                                        GeneralQuadLayout.ALPHA_CUTOFF_0_5),
                                20);
            }
            octants[oct] = arr;
        }

        int[] lod2Cards = VclodV5Codec.rollupMacroCards2x2x2(octants, 16, 2);
        int lod2Count = lod2Cards.length / MacroCard16.INT_STRIDE;
        assertTrue(
                lod2Count >= 32 && lod2Count <= VclodV5Codec.LOD2_P3_MAX_CARDS_PER_NODE,
                "LOD 2 rollup must retain 32..48 stratified evenPitch P3 cards, got " + lod2Count);
        for (int i = 0; i < lod2Count; i++) {
            int w2 = lod2Cards[i * MacroCard16.INT_STRIDE + 2];
            assertEquals(
                    evenCode,
                    MacroCard16.gpuSurvKey(w2),
                    "LOD 2 rollup must filter out oddPitch (380m) P3 cards cleanly");
        }

        VclodV5Codec.PageNodeEntry node =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(2, 0, 0, 0),
                        (byte) 2,
                        (byte) 0,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 0,
                        (short) 63,
                        new int[0],
                        lod2Cards,
                        new int[] {0xFFFFFFFF},
                        new byte[0],
                        false);

        // Pack-time gate: allow when util < 64% & budget available, skip P3 when >= 64% or >= 2.2
        // MiB!
        assertTrue(SectionPayloadPacker.shouldAllowLod2P3(63, 0L));
        assertFalse(SectionPayloadPacker.shouldAllowLod2P3(64, 0L));
        assertFalse(SectionPayloadPacker.shouldAllowLod2P3(40, VclodV5Codec.LOD2_P3_MAX_RAM_BYTES));

        PackedSectionPayload enabled = SectionPayloadPacker.packSuperNodeEntry(node, null, true);
        assertEquals(
                lod2Count, enabled.generalQuadCount(), "LOD 2 P3 cards admitted when under budget");

        PackedSectionPayload skipped = SectionPayloadPacker.packSuperNodeEntry(node, null, false);
        assertEquals(
                0,
                skipped.generalQuadCount(),
                "LOD 2 P3 cards skipped cleanly when STATIC_GENERAL_QUAD >= 64%");

        // OffHeapPageDecodeScratch enforcement round-trip:
        VclodCodec.ReusableByteBuffer buf = new VclodCodec.ReusableByteBuffer(8192);
        int rawLen = VclodV5Codec.encodeRawPage(List.of(node), VclodCodec.IDENTITY_KEY_LOOKUP, buf);
        VclodV5Codec.OffHeapPageDecodeScratch scratch =
                new VclodV5Codec.OffHeapPageDecodeScratch(4096, 16384);
        scratch.setLod2P3AdmissionBudget(false, MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS);
        VclodV5Codec.decodeRawPageIntoOffHeap(
                ByteBuffer.wrap(buf.array(), 0, rawLen).order(ByteOrder.LITTLE_ENDIAN),
                0,
                rawLen,
                1,
                VclodCodec.IDENTITY_ID_RESOLVER,
                null,
                scratch,
                true);
        assertEquals(
                0,
                scratch.entryGeneralQuadCount(0),
                "OffHeapPageDecodeScratch must skip LOD 2 P3 cards when budget gate is closed");
        scratch.setLod2P3AdmissionBudget(true, MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS);
        VclodV5Codec.decodeRawPageIntoOffHeap(
                ByteBuffer.wrap(buf.array(), 0, rawLen).order(ByteOrder.LITTLE_ENDIAN),
                0,
                rawLen,
                1,
                VclodCodec.IDENTITY_ID_RESOLVER,
                null,
                scratch,
                true);
        assertEquals(
                lod2Count,
                scratch.entryGeneralQuadCount(0),
                "OffHeapPageDecodeScratch must admit filtered LOD 2 P3 cards when budget gate is open");
    }
}
