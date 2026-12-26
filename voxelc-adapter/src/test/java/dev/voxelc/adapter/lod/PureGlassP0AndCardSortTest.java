package dev.voxelc.adapter.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.*;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * TDD contract tests for Track U3.1 FR-4.3: pure-glass {@code P0} see-through ({@code
 * solidFillCount == 0}), watertight mixed wall+window {@code 2m/4m} cells ({@code +1/16m} {@code
 * BIAS_HULL_OUTSET} {@code P0}), {@code (gpuSurvKey DESC, prio2 ASC)} sort order, and Stream-0
 * {@code MAT_CLASS_GLASS} synthesis.
 */
final class PureGlassP0AndCardSortTest {

    private static final int AIR = 0;
    private static final int STONE = 1;
    private static final int GLASS = 2;
    private static final int PORTAL = 3;
    private static final int FENCE = 4;
    private static final int BAMBOO = 5;
    private static final int WHEAT = 6;

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(10);
        b.set(
                AIR,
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
                STONE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.STRUCTURE.mask(),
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
                GLASS,
                BlockStateFlagBit.GLASS_SHELL.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask(),
                0,
                0,
                0.25f,
                20,
                20,
                0,
                0x80DDEEFF,
                1.0f,
                0.0f);
        b.set(
                PORTAL,
                BlockStateFlagBit.PORTAL_EMISSIVE.mask() | BlockStateFlagBit.TRANSLUCENT.mask(),
                0,
                11,
                0.85f,
                30,
                30,
                0,
                0xD0A020F0,
                1.0f,
                0.0f);
        b.set(
                FENCE,
                BlockStateFlagBit.WOODEN_FENCE.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.35f,
                40,
                40,
                0,
                0xFF8B6239,
                0.8f,
                0.1f);
        b.set(
                BAMBOO,
                BlockStateFlagBit.VERTICAL_COLUMN.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.30f,
                50,
                50,
                0,
                0xFF55AA33,
                0.8f,
                0.1f);
        b.set(
                WHEAT,
                BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.25f,
                60,
                60,
                0,
                0xFFD9B64E,
                0.7f,
                0.1f);
        return b.build();
    }

    @Test
    void pureGlassHollowTowerAndPortalOffloadToSeeThroughP0AndMixedCellIsWatertight() {
        BlockStateDescriptorTable desc = descriptors();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);

        // Pure 2m glass wall shell around an air core (x=4..5, y=4..7, z=4..9 -> 0 solidFillCount).
        for (int y = 4; y <= 7; y++) {
            for (int z = 4; z <= 9; z++) {
                for (int x = 4; x <= 5; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = GLASS;
                }
            }
        }
        VoxelSectionSnapshot pureGlassSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection ds =
                MacroVoxelDownsampler.downsampleSectionSnapshot(pureGlassSnap, 1, desc, 0xFF79C05A);
        assertEquals(
                0,
                ds.quadCount(),
                "Pure-glass hollow tower (solidFillCount == 0) must emit 0 Stream-0 quads while unstripped");
        assertTrue(
                ds.macroCards16().length > 0 && ds.generalQuads().size() > 0,
                "Pure-glass hollow tower must emit P0 Stream-1 see-through cards");

        // Mixed wall + window 2m cell: x=8,y=8,z=8 = STONE and x=9,y=8,z=8 = GLASS (same 2m cell
        // [8..9]).
        int[] mixedStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        mixedStates[VoxelSectionSnapshot.index(8, 8, 8)] = STONE;
        mixedStates[VoxelSectionSnapshot.index(9, 8, 8)] = GLASS;
        VoxelSectionSnapshot mixedSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        mixedStates,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection mixedDs =
                MacroVoxelDownsampler.downsampleSectionSnapshot(mixedSnap, 1, desc, 0xFF79C05A);
        assertTrue(
                mixedDs.quadCount() > 0,
                "Mixed wall+window cell must emit watertight masonry Stream-0 quads");
        assertTrue(
                mixedDs.macroCards16().length >= MacroCard16.INT_STRIDE,
                "Mixed wall+window cell must also emit P0 Stream-1 card");
        assertEquals(
                MacroCard16.BIAS_HULL_OUTSET,
                MacroCard16.unpackBiasMode2(mixedDs.macroCards16()[0]),
                "Mixed window P0 card must carry +1/16 m BIAS_HULL_OUTSET");

        // Pure Nether portal cell with solidFillCount == 0 must also offload to P0 Stream-1
        // cleanly.
        int[] portalStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = 4; y <= 7; y++) {
            for (int x = 4; x <= 7; x++) {
                portalStates[VoxelSectionSnapshot.index(x, y, 4)] = PORTAL;
            }
        }
        VoxelSectionSnapshot portalSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        portalStates,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection portalDs =
                MacroVoxelDownsampler.downsampleSectionSnapshot(portalSnap, 1, desc, 0xFF79C05A);
        assertEquals(
                0,
                portalDs.quadCount(),
                "Pure portal cell must offload cleanly to see-through P0 Stream-1");
        assertTrue(portalDs.macroCards16().length >= MacroCard16.INT_STRIDE);

        // Stream-0 MAT_CLASS_GLASS synthesis fallback produces >= 1 Stream-0 quad at matching LOD
        // coordinates.
        int[] fallbackQuads =
                MacroCard16.synthesizeStream0GlassQuadsFromP0Cards(
                        ds.macroCards16(), 1, new int[0]);
        assertTrue(
                fallbackQuads.length >= 2,
                "P0 cards must synthesize Stream-0 glass quads for >=85% fallback");
    }

    @Test
    void sortsCardsByGpuSurvKeyDescThenPrioAscWithP0ContiguousAheadOfAllOtherPriorities() {
        int[] cards = new int[5 * MacroCard16.INT_STRIDE];
        // 0: P3 odd (~380m)
        putCard(
                cards,
                0,
                0x404040,
                MacroCard16.encodeSurvivalDistMeters(380.0f),
                MacroCard16.PRIO_P3_CROP_FLORA);
        // 1: P1 fence (0xFF -> dSurv8=0)
        putCard(cards, 1, 0xFFFFFF, 0, MacroCard16.PRIO_P1_FENCE_GRATE);
        // 2: P3 even (~650m)
        putCard(
                cards,
                2,
                0x606060,
                MacroCard16.encodeSurvivalDistMeters(650.0f),
                MacroCard16.PRIO_P3_CROP_FLORA);
        // 3: P2 bamboo (~520m)
        putCard(
                cards,
                3,
                0x505050,
                MacroCard16.encodeSurvivalDistMeters(520.0f),
                MacroCard16.PRIO_P2_BAMBOO_VINE);
        // 4: P0 glass (0xFF -> dSurv8=0)
        putCard(cards, 4, 0xFFFFFF, 0, MacroCard16.PRIO_P0_GLASS_PORTAL);

        int p0Count = MacroCard16.sortCardsBySurvivalAndPrio(cards, 5);
        assertEquals(1, p0Count);
        assertEquals(
                MacroCard16.PRIO_P0_GLASS_PORTAL,
                MacroCard16.unpackPrio2(cards[3]),
                "P0 (0xFF, prio 0) must sort strictly before 0xFF P1 fixture");
        assertEquals(
                MacroCard16.PRIO_P1_FENCE_GRATE,
                MacroCard16.unpackPrio2(cards[MacroCard16.INT_STRIDE + 3]),
                "0xFF P1 must come second ahead of finite dSurv cards");
        int thirdKey = MacroCard16.gpuSurvKey(cards[2 * MacroCard16.INT_STRIDE + 2]);
        int fourthKey = MacroCard16.gpuSurvKey(cards[3 * MacroCard16.INT_STRIDE + 2]);
        int fifthKey = MacroCard16.gpuSurvKey(cards[4 * MacroCard16.INT_STRIDE + 2]);
        assertTrue(
                thirdKey >= fourthKey && fourthKey >= fifthKey,
                "Remaining cards must sort monotonically descending by gpuSurvKey");

        // PackedSectionPayload + SectionUploadPayload carry p0GeneralQuadCount cleanly.
        VclodCodec.RegionEntry entry =
                new VclodCodec.RegionEntry(
                        0L,
                        (byte) 1,
                        (short) 0x7FFF,
                        (byte) 0xF0,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        cards);
        PackedSectionPayload packed = SectionPayloadPacker.packVclodEntry(entry, null, true);
        assertEquals(1, packed.p0GeneralQuadCount());
    }

    private static void putCard(int[] cards, int idx, int tint, int dSurv8, int prio2) {
        int b = idx * MacroCard16.INT_STRIDE;
        cards[b] = MacroCard16.packW0(idx * 4, 4, 4, 0, 0);
        cards[b + 1] = MacroCard16.packW1(8, 8, 1, 0, false, false);
        cards[b + 2] = MacroCard16.packW2(tint, dSurv8);
        cards[b + 3] = MacroCard16.packW3(15, 0, 0, 0, 0, prio2, 0, false, false, 1);
    }
}
