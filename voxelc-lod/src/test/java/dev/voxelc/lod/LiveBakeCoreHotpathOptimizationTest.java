package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.ThreadMXBean;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.streaming.VoxelSectionView;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * TDD contract tests for Track U3 live-bake core hotpath optimizations:
 *
 * <ul>
 *   <li>Lossless buried-solid fast-path while preserving 100% of open underground caverns ({@code
 *       sky == 0});
 *   <li>Bit-exact {@link MacroVoxelDownsampler#downsampleLod1ForArchive} with zero Stream-1 {@code
 *       GeneralQuad} expansion;
 *   <li>Exact {@code presentProxyMask} skipping absent {@code P0..P3} passes with zero output
 *       drift;
 *   <li>Near-zero-allocation {@code ThreadLocal} scratch reuse inside {@link
 *       VclodV5Codec#rollupLodLevel}.
 * </ul>
 */
final class LiveBakeCoreHotpathOptimizationTest {

    private static final int AIR = 0;
    private static final int STONE = 1;
    private static final int GLASS = 2;
    private static final int FENCE = 3;
    private static final int BAMBOO = 4;
    private static final int SHORT_GRASS = 5;
    private static final int GLOWSTONE = 6;
    private static final int WATER = 7;
    private static final int DEEPSLATE = 8;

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
                DEEPSLATE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                11,
                11,
                0,
                0xFF4A4A52,
                1.0f,
                0.0f);
        b.set(
                GLASS,
                BlockStateFlagBit.GLASS_SHELL.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask(),
                0,
                0,
                0.30f,
                20,
                20,
                0,
                0x99DDEEFF,
                1.0f,
                0.0f);
        b.set(
                FENCE,
                BlockStateFlagBit.WOODEN_FENCE.mask() | BlockStateFlagBit.BLOCKS_MOTION.mask(),
                0,
                0,
                0.55f,
                30,
                30,
                0,
                0xFF9C7B4B,
                1.0f,
                0.0f);
        b.set(
                BAMBOO,
                BlockStateFlagBit.VERTICAL_COLUMN.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.35f,
                40,
                40,
                0,
                0xFF5FA832,
                1.0f,
                0.0f);
        b.set(
                SHORT_GRASS,
                BlockStateFlagBit.SURFACE_FLORA.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask()
                        | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.25f,
                50,
                50,
                0,
                0xFF888888,
                0.7f,
                0.5f);
        b.set(
                GLOWSTONE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                15,
                0,
                1.0f,
                60,
                60,
                0,
                0xFFFFD88A,
                1.0f,
                0.0f);
        b.set(
                WATER,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                70,
                70,
                0,
                0xBC3F76E4,
                1.0f,
                0.0f);
        return b.build();
    }

    private static VoxelSectionSnapshot buriedSolidStoneSnapshot() {
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(states, STONE);
        return new VoxelSectionSnapshot(0, -2, 0, 1L, 1L, false, 0x3F, true, states, light, biomes);
    }

    private static VoxelSectionSnapshot openUndergroundCavernSnapshot() {
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(states, STONE);
        // Hollow 8x8x8 open cavern at sky=0 (epic underground terrain must NEVER be blindly
        // culled!)
        for (int y = 4; y < 12; y++) {
            for (int z = 4; z < 12; z++) {
                for (int x = 4; x < 12; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = AIR;
                    light[VoxelSectionSnapshot.index(x, y, z)] =
                            (byte) 0x0C; // block light 12, sky 0
                }
            }
        }
        states[VoxelSectionSnapshot.index(8, 12, 8)] = GLOWSTONE;
        return new VoxelSectionSnapshot(0, -2, 0, 1L, 1L, false, 0x3F, true, states, light, biomes);
    }

    private static VoxelSectionSnapshot mixedProxiesSurfaceSnapshot() {
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        // Solid stone floor y=0..5
        for (int y = -1; y <= 5; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        // Water pool on east side y=4..5
        for (int y = 4; y <= 5; y++) {
            for (int z = 10; z <= 15; z++) {
                for (int x = 10; x <= 15; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = WATER;
                }
            }
        }
        // P0 glass window, P1 connected wooden fence run, P2 tall bamboo stalk, P3 dense meadow
        // grass
        for (int y = 6; y <= 9; y++) {
            for (int x = 2; x <= 5; x++) {
                states[VoxelSectionSnapshot.index(x, y, 2)] = GLASS;
            }
        }
        for (int x = 2; x <= 7; x++) {
            states[VoxelSectionSnapshot.index(x, 6, 5)] = FENCE;
        }
        for (int y = 6; y <= 11; y++) {
            states[VoxelSectionSnapshot.index(8, y, 3)] = BAMBOO;
        }
        for (int z = 7; z <= 12; z++) {
            for (int x = 2; x <= 7; x++) {
                states[VoxelSectionSnapshot.index(x, 6, z)] = SHORT_GRASS;
            }
        }
        return new VoxelSectionSnapshot(0, 4, 0, 1L, 1L, false, 0x3F, true, states, light, biomes);
    }

    @Test
    void buriedSolidSectionEmitsZeroQuadsWhileOpenUndergroundCavernIsFullyPreserved() {
        BlockStateDescriptorTable desc = descriptors();
        MacroVoxelDownsampler.MaterialUvLookup uv =
                (id, out) -> {
                    out[0] = 0f;
                    out[1] = 0f;
                    out[2] = 1f;
                    out[3] = 1f;
                    return id > 0;
                };

        // 1. 100% solid buried underground stone section: 0 quads, 0 cards, visibilityMask == 0.
        VoxelSectionSnapshot buried = buriedSolidStoneSnapshot();
        MacroVoxelDownsampler.DownsampledSection buriedFull =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        buried,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        uv);
        MacroVoxelDownsampler.DownsampledSection buriedArch =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        buried,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertEquals(
                0, buriedFull.quadCount(), "Buried solid stone section must emit 0 LOD 1 quads");
        assertEquals(
                0,
                buriedArch.quadCount(),
                "Archive fast-path buried solid stone must emit 0 quads");
        assertEquals(0, buriedArch.macroCards16().length);
        assertEquals((short) 0, buriedArch.visibilityMask());

        // 2. Open underground cavern (sky == 0!): MUST keep 100% of cavern walls/floor/ceiling
        // geometry!
        VoxelSectionSnapshot cavern = openUndergroundCavernSnapshot();
        MacroVoxelDownsampler.DownsampledSection cavernFull =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        cavern,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        uv);
        MacroVoxelDownsampler.DownsampledSection cavernArch =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        cavern,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertTrue(
                cavernFull.quadCount() > 0, "Open underground cavern (sky=0) must NOT be culled!");
        assertEquals(cavernFull.quadCount(), cavernArch.quadCount());
        assertArrayEquals(cavernFull.packedVoxelQuads(), cavernArch.packedVoxelQuads());
        assertEquals(cavernFull.uniformLight(), cavernArch.uniformLight());
        assertEquals(cavernFull.visibilityMask(), cavernArch.visibilityMask());

        // 3. Mixed surface with P0+P1+P2+P3 proxies: archive skips GeneralQuad expansion but keeps
        // exact MacroCard16!
        VoxelSectionSnapshot surface = mixedProxiesSurfaceSnapshot();
        MacroVoxelDownsampler.DownsampledSection surfFull =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        surface,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        uv);
        MacroVoxelDownsampler.DownsampledSection surfArch =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        surface,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertTrue(
                surfFull.macroCards16().length > 0,
                "Mixed surface must emit P0..P3 MacroCard16 proxies");
        assertTrue(
                !surfFull.generalQuads().isEmpty(),
                "Live downsampleSectionSnapshot expands Stream-1 GeneralQuads");
        assertTrue(
                surfArch.generalQuads().isEmpty(),
                "downsampleLod1ForArchive must NOT allocate wasted Stream-1 GeneralQuads");
        assertEquals(surfFull.quadCount(), surfArch.quadCount());
        assertArrayEquals(surfFull.packedVoxelQuads(), surfArch.packedVoxelQuads());
        assertArrayEquals(surfFull.macroCards16(), surfArch.macroCards16());
        assertArrayEquals(
                Arrays.copyOf(surfFull.biomePalette(), surfFull.biomePaletteCount()),
                Arrays.copyOf(surfArch.biomePalette(), surfArch.biomePaletteCount()));
        assertEquals(surfFull.uniformLight(), surfArch.uniformLight());
        assertEquals(surfFull.visibilityMask(), surfArch.visibilityMask());
    }

    @Test
    void singlePassHaloCopyAndProxyMaskSlashBlockStateIdLookupsOnNoProxyCavern() {
        BlockStateDescriptorTable desc = descriptors();
        VoxelSectionSnapshot cavern = openUndergroundCavernSnapshot();
        AtomicInteger lookupCount = new AtomicInteger();

        // Counting view that does NOT override copyCoreAndCardinalBlockStateIds -> uses default
        // 5,632-voxel copy ONCE.
        VoxelSectionView countingView =
                new VoxelSectionView() {
                    @Override
                    public int blockStateId(int lx, int ly, int lz) {
                        lookupCount.incrementAndGet();
                        return cavern.blockStateId(lx, ly, lz);
                    }

                    @Override
                    public int packedLight(int lx, int ly, int lz) {
                        return cavern.packedLight(lx, ly, lz);
                    }

                    @Override
                    public int residentCardinalMask() {
                        return cavern.residentCardinalMask();
                    }

                    @Override
                    public boolean hasAuthoritativeSkyLight() {
                        return cavern.hasAuthoritativeSkyLight();
                    }

                    @Override
                    public int maxSkyLightWithTopHalo() {
                        return cavern.maxSkyLightWithTopHalo();
                    }
                };

        MacroVoxelDownsampler.DownsampledSection direct =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        cavern,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroVoxelDownsampler.DownsampledSection counted =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        countingView,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);

        assertArrayEquals(direct.packedVoxelQuads(), counted.packedVoxelQuads());
        assertEquals(direct.uniformLight(), counted.uniformLight());
        // Previously ~44,000+ lookups/section; with single-pass halo copy + presentProxyMask == 0,
        // strictly <= 5,632!
        assertTrue(
                lookupCount.get() <= 5_632,
                "Expected <= 5,632 single-pass core+cardinal blockStateId lookups, got "
                        + lookupCount.get());
    }

    @Test
    void v5RollupReusesThreadLocalGridScratchAndKeepsBitExactOutput() {
        BlockStateDescriptorTable desc = descriptors();
        VoxelSectionSnapshot surface = mixedProxiesSurfaceSnapshot();
        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        surface,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        int[] pal = Arrays.copyOf(lod1.biomePalette(), lod1.biomePaletteCount());

        // Build 16 child shift=0 nodes covering a 4x1x4 section patch (produces 4 shift=1 nodes ->
        // 1 LOD 2 super-node).
        List<VclodV5Codec.PageNodeEntry> children = new ArrayList<>();
        for (int cz = 0; cz < 4; cz++) {
            for (int cx = 0; cx < 4; cx++) {
                long nk = PackedNodeKey.fromSection(0, cx, 4, cz);
                children.add(
                        new VclodV5Codec.PageNodeEntry(
                                nk,
                                (byte) 1,
                                (byte) 0,
                                lod1.uniformLight(),
                                lod1.visibilityMask(),
                                (short) 64,
                                (short) 79,
                                lod1.packedVoxelQuads(),
                                lod1.macroCards16(),
                                pal));
            }
        }

        List<VclodV5Codec.PageNodeEntry> baseline = VclodV5Codec.rollupLodLevel(children, 2);
        assertEquals(1, baseline.size());
        assertTrue(baseline.getFirst().packedVoxelQuads().length > 0);

        // Warmup ThreadLocal scratch & JIT
        for (int i = 0; i < 60; i++) {
            VclodV5Codec.rollupLodLevel(children, 2);
        }

        ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().threadId();
        long before = mx.getThreadAllocatedBytes(tid);
        List<VclodV5Codec.PageNodeEntry> afterRollup = null;
        int iters = 40;
        for (int i = 0; i < iters; i++) {
            afterRollup = VclodV5Codec.rollupLodLevel(children, 2);
        }
        long bytesPerCall = (mx.getThreadAllocatedBytes(tid) - before) / iters;

        assertEquals(baseline.size(), afterRollup.size());
        assertArrayEquals(
                baseline.getFirst().packedVoxelQuads(), afterRollup.getFirst().packedVoxelQuads());
        assertArrayEquals(
                baseline.getFirst().macroCards16(), afterRollup.getFirst().macroCards16());
        // Previously each call folded 4 shift=1 + 1 shift=2 = 5 calls * 272 KB = ~1,360 KB/call!
        // With ThreadLocal scratch reuse, steady-state allocation must stay well below 128 KB/call.
        assertTrue(
                bytesPerCall < 128 * 1024L,
                "Expected < 128 KiB/rollup call with ThreadLocal scratch reuse, got "
                        + (bytesPerCall / 1024)
                        + " KiB");
    }

    @Test
    void solidCaveCeilingMixedRockCellNeverDropsTopUnderBuriedUpperLayer() {
        BlockStateDescriptorTable desc = descriptors();
        // Build a solid rock section with an open cavern at y=0..5, a mixed
        // DEEPSLATE(y=6)+STONE(y=7)
        // ceiling cell (cell my=3: y=6 exposed to cave below, y=7 buried under STONE at y=8..16).
        // Previously writeSolidCell picked acc.solid.maxY (0) over acc.maxSolidY (1), assigning
        // topDrop4=1
        // to a 100%-filled 2x2x2 solid cell and punching phantom internal UP/DOWN rock seams.
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(states, STONE);
        for (int y = 2; y <= 5; y++) {
            for (int z = 2; z <= 13; z++) {
                for (int x = 2; x <= 13; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = AIR;
                    light[VoxelSectionSnapshot.index(x, y, z)] = (byte) 0x0A;
                }
            }
        }
        for (int z = 2; z <= 13; z++) {
            for (int x = 2; x <= 13; x++) {
                states[VoxelSectionSnapshot.index(x, 6, z)] = DEEPSLATE;
            }
        }
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        0, -2, 0, 1L, 1L, false, 0x3F, true, states, light, biomes);

        MacroCellAggregator.MacroCellGridSoa grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        for (int mz = 2; mz <= 5; mz++) {
            for (int mx = 2; mx <= 5; mx++) {
                int idx = grid.index(mx, 3, mz);
                assertEquals(
                        0,
                        grid.topDrop4(idx),
                        "Full 2x2x2 mixed cave-ceiling cell ("
                                + mx
                                + ",3,"
                                + mz
                                + ") buried under stone at y=8 must keep topDrop4 == 0");
            }
        }

        MacroVoxelDownsampler.DownsampledSection sec =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        int[] quads = sec.packedVoxelQuads();
        for (int q = 0; q < sec.quadCount(); q++) {
            QuadData qd = QuadData.unpack(quads[q * 2], quads[q * 2 + 1]);
            if (qd.direction() == QuadDirection.UP) {
                assertTrue(
                        qd.y() < 3,
                        "Must NOT emit phantom UP face inside solid rock ceiling at cell y="
                                + qd.y());
            }
        }
    }

    @Test
    void buriedAllOpaqueFastExitAndFine1mSimpleOpaqueFastPathMatchExpectedOutputs() {
        BlockStateDescriptorTable desc = descriptors();
        // 1. Completely buried solid STONE+DEEPSLATE section hits tryFastBuriedAllOpaqueSection ->
        // 0 quads, vis=0.
        int[] buriedStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] buriedLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(buriedStates, STONE);
        for (int y = 0; y < 8; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    buriedStates[VoxelSectionSnapshot.index(x, y, z)] = DEEPSLATE;
                }
            }
        }
        VoxelSectionSnapshot buriedSnap =
                new VoxelSectionSnapshot(
                        0, -3, 0, 1L, 1L, false, 0x3F, true, buriedStates, buriedLight, biomes);
        MacroCellAggregator.MacroCellGridSoa buriedGrid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        buriedSnap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null,
                        -3,
                        true);
        assertTrue(
                buriedGrid.allOpaqueBuried,
                "Buried solid stone/deepslate section must take early buried exit");
        assertEquals(0, buriedGrid.visibilityMask);
        MacroVoxelDownsampler.DownsampledSection buriedSec =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        buriedSnap,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null,
                        -3,
                        true);
        assertEquals(0, buriedSec.quadCount());

        // 2. Exposing one outer face MUST bail out of buried early exit and emit visible face
        // quads.
        int[] exposedStates = buriedStates.clone();
        exposedStates[VoxelSectionSnapshot.index(8, 16, 8)] = AIR;
        buriedLight[VoxelSectionSnapshot.index(8, 16, 8)] = (byte) 0xF0;
        VoxelSectionSnapshot exposedSnap =
                new VoxelSectionSnapshot(
                        0, -3, 0, 1L, 1L, false, 0x3F, true, exposedStates, buriedLight, biomes);
        MacroVoxelDownsampler.DownsampledSection exposedSec =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        exposedSnap,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null,
                        -3,
                        true);
        assertTrue(
                exposedSec.quadCount() > 0,
                "Exposed outer face must bail out of buried early exit");

        // 3. Fine-1m (cellDim=1) mixed stone+air section exercises both air-skip and
        // tryWriteSimpleOpaque1x1x1.
        int[] fineStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] fineLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(fineLight, (byte) 0xF0);
        for (int y = -1; y <= 7; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    fineStates[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        VoxelSectionSnapshot fineSnap =
                new VoxelSectionSnapshot(
                        0, 4, 0, 1L, 1L, false, 0x3F, true, fineStates, fineLight, biomes);
        MacroCellAggregator.MacroCellGridSoa fineGrid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        fineSnap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null,
                        4,
                        true);
        assertEquals(16, fineGrid.cellsPerAxis);
        assertTrue(
                fineGrid.isSolid(fineGrid.index(4, 3, 4)),
                "Buried fine1m stone voxel must be solid via fast path");
        assertTrue(
                !fineGrid.isSolid(fineGrid.index(4, 10, 4)),
                "Fine1m air voxel must stay empty via air-skip path");
        MacroVoxelDownsampler.DownsampledSection fineSec =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        fineSnap,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null,
                        4,
                        true);
        assertTrue(fineSec.quadCount() > 0, "Fine1m stone slab top surface must emit UP quads");
    }
}
