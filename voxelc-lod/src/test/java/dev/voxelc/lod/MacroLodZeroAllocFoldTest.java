package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.ThreadMXBean;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Phase 2 (S2) Task 2 tests verifying thread-local flat SoA {@link MacroCellAggregator} and {@code
 * ~8 KB} L1d {@code LOD 1 (8^3) -> LOD 2 (4^3)} {@code 2x2x2} fold invariants: preserves {@code
 * min(topDrop4)} ({@code 0.000m} sea level) and {@code max(exposedWaterTopSky)} with {@code 0 B}
 * steady-state heap allocation.
 */
final class MacroLodZeroAllocFoldTest {

    private static final int STATE_AIR = 0;
    private static final int STATE_STONE = 1;
    private static final int STATE_WATER = 2;

    private static BlockStateDescriptorTable testDescriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(4);
        b.set(
                STATE_AIR,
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
                STATE_STONE,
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
                STATE_WATER,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                20,
                20,
                0,
                0xBCAAAAAA,
                1.0f,
                0.0f);
        return b.build();
    }

    private static VoxelSectionSnapshot oceanAndSlopeSnapshot() {
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);

        // West half (x in 0..7): ocean seabed stone y=0..7, water y=8..15 (sea level at top y=15,
        // sky=15).
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 8; x++) {
                for (int y = 0; y <= 7; y++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = STATE_STONE;
                }
                for (int y = 8; y <= 15; y++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = STATE_WATER;
                }
            }
        }
        // East half (x in 8..15): solid stone up to y=14 (1-block drop from top y=15 -> topDrop=1
        // in LOD 1 & LOD 2).
        for (int z = 0; z < 16; z++) {
            for (int x = 8; x < 16; x++) {
                for (int y = 0; y <= 14; y++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = STATE_STONE;
                }
            }
        }
        return new VoxelSectionSnapshot(0, 3, 0, 1L, 1L, false, 0x3F, true, states, light, biomes);
    }

    @Test
    void lod1ToLod2FoldPreservesSeaLevelMinTopDropAndMaxExposedWaterTopSky() {
        BlockStateDescriptorTable desc = testDescriptors();
        VoxelSectionSnapshot snap = oceanAndSlopeSnapshot();

        MacroVoxelDownsampler.Lod1WithLod2Fold folded =
                MacroVoxelDownsampler.downsampleLod1WithLod2Fold(
                        snap,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null,
                        true);

        MacroVoxelDownsampler.DownsampledSection lod1 = folded.lod1();
        MacroVoxelDownsampler.DownsampledSection lod2 = folded.lod2();
        assertEquals(1, lod1.lodLevel());
        assertEquals(2, lod2.lodLevel());
        assertTrue(
                lod1.generalQuads().isEmpty(),
                "Unified LOD 1 ocean must emit pure Stream-0 water matching LOD 2");
        assertTrue(
                lod2.generalQuads().isEmpty(),
                "Folded LOD 2 ocean must be pure Stream-0 for .vclod archive");
        assertTrue(lod1.quadCount() > 0 && lod2.quadCount() > 0);
        assertEquals(
                15,
                (lod1.uniformLight() >>> 4) & 0xF,
                "Unified LOD 1 ocean must preserve max(exposedWaterTopSky) == 15");
        assertEquals(
                15,
                (lod2.uniformLight() >>> 4) & 0xF,
                "Unified LOD 2 ocean must preserve max(exposedWaterTopSky) == 15");

        // Single monotonic builder parity: foldLod1ToLod2IntoScratch must be physically deleted,
        // and downsampleLod1WithLod2Fold().lod2() must match downsampleSectionSnapshot(..., 2)
        // bit-for-bit!
        assertTrue(
                Arrays.stream(MacroCellAggregator.class.getDeclaredMethods())
                        .noneMatch(m -> "foldLod1ToLod2IntoScratch".equals(m.getName())),
                "Dual-builder foldLod1ToLod2IntoScratch must be physically deleted");
        MacroVoxelDownsampler.DownsampledSection directLod2 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap,
                        2,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null);
        assertEquals(
                directLod2.quadCount(),
                lod2.quadCount(),
                "LOD 2 from downsampleLod1WithLod2Fold must match direct LOD 2 builder bit-for-bit");
        assertTrue(Arrays.equals(directLod2.packedVoxelQuads(), lod2.packedVoxelQuads()));

        // Verify cell-level SoA build directly: sea-level cell (0,3,0) has topDrop=0 &
        // fluidInset=true;
        // east slope cell (2,3,0) has topDrop=1 & fluidInset=false.
        MacroCellAggregator.MacroCellGridSoa lod2Grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        2,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);

        int oceanTopIdx = lod2Grid.index(0, 3, 0);
        assertTrue(lod2Grid.isSolid(oceanTopIdx));
        assertTrue(lod2Grid.isFluid(oceanTopIdx));
        assertEquals(
                0,
                lod2Grid.topDrop4(oceanTopIdx),
                "Sea-level water surface must preserve 0.000m block min(topDrop4)");
        assertTrue(
                lod2Grid.isFluidInset(oceanTopIdx),
                "Sea-level water surface must preserve fluidInset bit");
        assertEquals(
                15,
                lod2Grid.exposedWaterTopSky(oceanTopIdx),
                "Exposed ocean surface cell must preserve max(exposedWaterTopSky) == 15");

        int slopeTopIdx = lod2Grid.index(2, 3, 0);
        assertTrue(lod2Grid.isSolid(slopeTopIdx));
        assertEquals(
                QuadData.packScaledTopDrop4(1, 4),
                lod2Grid.topDrop4(slopeTopIdx),
                "Solid slope must preserve exact scaled min(topDrop4) for 1m drop");
    }

    @Test
    @Tag("integration")
    void threadLocalSoaLod1BuildAndLod2FoldAllocatesZeroBytesInSteadyState() {
        BlockStateDescriptorTable desc = testDescriptors();
        VoxelSectionSnapshot snap = oceanAndSlopeSnapshot();
        ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().threadId();

        // Warmup thread-local SoA scratchpads and JIT.
        for (int i = 0; i < 200; i++) {
            MacroCellAggregator.buildGridSoaIntoScratch(
                    snap,
                    1,
                    desc,
                    0xFF79C05A,
                    0xFF59AE30,
                    MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
            MacroCellAggregator.buildGridSoaIntoScratch(
                    snap,
                    2,
                    desc,
                    0xFF79C05A,
                    0xFF59AE30,
                    MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        }

        long before = mx.getThreadAllocatedBytes(tid);
        int sink = 0;
        for (int i = 0; i < 100; i++) {
            MacroCellAggregator.MacroCellGridSoa lod1 =
                    MacroCellAggregator.buildGridSoaIntoScratch(
                            snap,
                            1,
                            desc,
                            0xFF79C05A,
                            0xFF59AE30,
                            MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
            MacroCellAggregator.MacroCellGridSoa lod2 =
                    MacroCellAggregator.buildGridSoaIntoScratch(
                            snap,
                            2,
                            desc,
                            0xFF79C05A,
                            0xFF59AE30,
                            MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
            sink += lod1.topDrop4(0) + lod2.topDrop4(lod2.index(0, 3, 0));
        }
        long after = mx.getThreadAllocatedBytes(tid);
        assertTrue(sink >= 0);
        assertEquals(
                0L,
                after - before,
                "Steady-state thread-local SoA LOD 1 + LOD 2 build must allocate 0 bytes");
    }
}
