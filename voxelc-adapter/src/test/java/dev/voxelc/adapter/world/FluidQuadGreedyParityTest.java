package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.voxelc.lod.Stream1SoaBuilder;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.testutil.AllocationAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L0 &amp; L2 parity and zero-allocation tests for {@link FluidQuadGreedyMerger} and {@link
 * Stream1AxialGreedyMerger} running on {@link Stream1SoaBuilder} + {@code PlanarGreedyMergeKernel}.
 */
final class FluidQuadGreedyParityTest {

    private static void addWaterTile(Stream1SoaBuilder soa, int x, int z) {
        int meta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        false,
                        false,
                        true,
                        true,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        false,
                        false,
                        42);
        soa.addQuad(
                x,
                0.875f,
                z,
                meta,
                1f,
                0f,
                0f,
                0xFFCC8844,
                0f,
                0f,
                1f,
                0,
                0f,
                0f,
                0.0625f,
                0f,
                0f,
                0.0625f,
                0,
                0);
    }

    @Test
    void flatFluidAndAxialSoaMergeProduceMergedQuadWithoutBoxedMapOrGridCell() {
        Stream1SoaBuilder soa = new Stream1SoaBuilder(32);
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                addWaterTile(soa, x, z);
            }
        }
        int eliminated = FluidQuadGreedyMerger.mergeSoa(soa);
        assertEquals(15, eliminated);
        assertEquals(1, soa.size());
        int[] qw = soa.quadWords();
        assertEquals(4.0f, Float.intBitsToFloat(qw[4]), 1e-5f);
        assertEquals(4.0f, Float.intBitsToFloat(qw[10]), 1e-5f);

        // Now verify axial cutout quads also merge cleanly via Stream1AxialGreedyMerger.mergeSoa
        soa.clear();
        int axialMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false,
                        false,
                        false,
                        false,
                        0,
                        false,
                        false,
                        99);
        for (int z = 0; z < 2; z++) {
            for (int y = 0; y < 3; y++) {
                soa.addQuad(
                        1f,
                        y,
                        z,
                        axialMeta,
                        0f,
                        0f,
                        1f,
                        0xFFFFFFFF,
                        0f,
                        1f,
                        0f,
                        0,
                        0f,
                        0f,
                        0.0625f,
                        0f,
                        0f,
                        0.0625f,
                        0,
                        0);
            }
        }
        Stream1AxialGreedyMerger.mergeSoa(soa);
        assertEquals(1, soa.size());
    }

    @Test
    @Tag("integration")
    void fluidAndAxialSoaMergeAllocateZeroWorkerHeapBytes() {
        Stream1SoaBuilder soa = new Stream1SoaBuilder(32);
        AllocationAssertions.assertZeroAllocations(
                2_000,
                500,
                () -> {
                    soa.clear();
                    for (int z = 0; z < 4; z++) {
                        for (int x = 0; x < 4; x++) {
                            addWaterTile(soa, x, z);
                        }
                    }
                    FluidQuadGreedyMerger.mergeSoa(soa);
                    Stream1AxialGreedyMerger.mergeSoa(soa);
                },
                "Fluid+Axial SoA GreedyMerge");
    }
}
