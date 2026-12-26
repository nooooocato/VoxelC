package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for:
 *
 * <ul>
 *   <li>Unified Bug A: {@link VclodV5Codec} sidecar hydration must never fabricate {@code skyVis =
 *       1.0f} ({@code sky = 15}) on underground solid cells (eliminating {@code L2}
 *       outer-wall/bedrock checkerboard and brightly sunlit underground deepslate walls), while
 *       preserving sunlit surface {@code sky = 15}.
 *   <li>Unified Bug B: {@link VclodV5Codec#foldSingleFine1mPageNodeTo2m} must preserve
 *       outer-boundary neighbor occlusion from the source {@code fine1m} quads instead of
 *       resurrecting un-culled underground chunk walls.
 *   <li>Geometry Epoch bump ({@code CURRENT_GEOMETRY_EPOCH == 6}) rejecting stale epoch-5 caches.
 * </ul>
 */
final class VclodSkyVisAndFoldRegressionTest {

    private static final int AIR = 0;
    private static final int DEEPSLATE = 1;
    private static final int GRASS = 2;
    private static final int WATER = 3;

    private static BlockStateDescriptorTable testDescriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(4);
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
                DEEPSLATE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0,
                0xFF4F4F54,
                1.0f,
                0.0f);
        b.set(
                GRASS,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                1.0f,
                20,
                21,
                0,
                0xFF79C05A,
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
                30,
                30,
                0,
                0xBC3F76E4,
                1.0f,
                0.0f);
        return b.build();
    }

    @Test
    void undergroundSidecarCellsRollUpWithZeroSkyLightMatchingFullOpaqueNeighbors() {
        // Adjacent underground bedrock/deepslate sections at sy = -4 (Y = -64..-49):
        // sx = 0 is 0xFF full-opaque (no sidecar); sx = 1 is non-0xFF (has a tiny internal air
        // pocket -> sidecar!).
        long[] solid8 = new long[8];
        Arrays.fill(solid8, ~0L);
        solid8[7] &= ~(1L << 63); // Leave (7,7,7) air so section is non-0xFF and emits sidecar
        byte[] sidecar8 =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                solid8, new long[0], 0L, 0L, new long[8], new int[0], false));

        int[] darkCaveQuads = {
            QuadData.packWord0Raw(6, 7, 7, 1, 1, QuadDirection.EAST.dir(), 0x00, false),
            QuadData.packWord1Raw(10, false, false, 0, 3, 0)
        };
        int[] pal = {0xFFFFFFFF};

        VclodV5Codec.PageNodeEntry fullOpaque =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, -4, 0),
                        (byte) 1,
                        (byte) 0xFF,
                        (byte) 0x00,
                        (short) 0,
                        (short) -64,
                        (short) -49,
                        new int[0],
                        new int[0],
                        pal,
                        new byte[0],
                        false);
        VclodV5Codec.PageNodeEntry sidecarNeighbor =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 1, -4, 0),
                        (byte) 1,
                        (byte) 0x7F,
                        (byte) 0x00,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) -64,
                        (short) -49,
                        darkCaveQuads,
                        new int[0],
                        pal,
                        sidecar8,
                        false);

        List<VclodV5Codec.PageNodeEntry> lod2Nodes =
                VclodV5Codec.rollupLodLevel(List.of(fullOpaque, sidecarNeighbor), 2);
        assertEquals(
                1,
                lod2Nodes.size(),
                "Both underground sections must roll up into one LOD 2 super-node");
        int[] vq = lod2Nodes.getFirst().packedVoxelQuads();
        assertTrue(
                vq.length >= 2,
                "Outer world boundary & bedrock bottom of LOD 2 super-node must emit quads");

        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int sky = QuadData.unpackMacroSky4(w0);
            assertEquals(
                    0,
                    sky,
                    "Underground LOD 2 quad must have sky == 0 (never fabricated sky=15 from sidecar): "
                            + QuadData.unpack(w0, vq[q + 1]));
        }
    }

    @Test
    void sunlitSurfaceWithSidecarPreservesFullSkyLightOnLod2Rollup() {
        long[] solid8 = new long[8];
        Arrays.fill(solid8, 0, 4, ~0L); // Lower half solid terrain (y=0..3), upper half air
        byte[] sidecar8 =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                solid8, new long[0], 0L, 0L, new long[8], new int[0], false));

        int[] sunlitTopQuads = {
            QuadData.packWord0Raw(0, 3, 0, 8, 8, QuadDirection.UP.dir(), 0xF0, true),
            QuadData.packWord1Raw(20, false, false, 0, 3, 1)
        };
        int[] pal = {0xFFFFFFFF, 0xFF79C05A};

        VclodV5Codec.PageNodeEntry surface =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0x0F,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        sunlitTopQuads,
                        new int[0],
                        pal,
                        sidecar8,
                        false);

        List<VclodV5Codec.PageNodeEntry> lod2Nodes =
                VclodV5Codec.rollupLodLevel(List.of(surface), 2);
        assertEquals(1, lod2Nodes.size());
        int[] vq = lod2Nodes.getFirst().packedVoxelQuads();
        boolean sawSunlitUp = false;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            if (qd.direction() == QuadDirection.UP) {
                assertEquals(
                        15,
                        QuadData.unpackMacroSky4(vq[q]),
                        "Sunlit surface UP quad must retain sky == 15 across LOD 2 rollup");
                sawSunlitUp = true;
            }
        }
        assertTrue(sawSunlitUp, "Expected sunlit UP quad on rolled LOD 2 surface");
    }

    @Test
    void darkUndergroundWaterQuadOverridesEntrySkyFallbackOnSidecar() {
        // Mixed section: entry uniformLight = 0xF0 (has sky elsewhere), but an exposed underground
        // water pool
        // at y=0 has real quad sky=0; real quad must set skyVis=0 instead of staying pinned at
        // 1.0f.
        long[] solid8 = new long[8];
        long[] fluid8 = new long[8];
        long[] optMask = new long[8];
        solid8[0] = 0xFFFFL;
        fluid8[0] = 0xFFFFL;
        optMask[0] = 0xFFFFL;
        int[] optWords = new int[16];
        Arrays.fill(
                optWords,
                VolumetricSidecar.packCellOpticalWord4B(
                        15, 15, 15, 15, 0, 0, VolumetricSidecar.ROLE_FLUID));
        byte[] sidecar8 =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                solid8, fluid8, 0xFFFFL, 0L, optMask, optWords, false));

        int[] darkWaterQuads = {
            QuadData.packWord0Raw(0, 0, 0, 8, 2, QuadDirection.UP.dir(), 0x00, true),
            QuadData.packWord1Raw(30, true, false, 1, 0, 1)
        };
        VclodV5Codec.PageNodeEntry mixed =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 0, 0),
                        (byte) 1,
                        (byte) 0x00,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 0,
                        (short) 15,
                        darkWaterQuads,
                        new int[0],
                        new int[] {0xFFFFFFFF, 0xBC3F76E4},
                        sidecar8,
                        false);

        List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(List.of(mixed), 2);
        assertEquals(1, lod2.size());
        int[] vq = lod2.getFirst().packedVoxelQuads();
        boolean sawWaterUp = false;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            if (qd.direction() == QuadDirection.UP && qd.materialId() == 30) {
                assertEquals(
                        0,
                        QuadData.unpackMacroSky4(vq[q]),
                        "Dark cave water quad (sky=0) must override entrySky=15 sidecar fallback");
                sawWaterUp = true;
            }
        }
        assertTrue(sawWaterUp, "Expected water UP quad in rolled LOD 2 node");
    }

    @Test
    void undergroundExactGrid16SidecarHydrationDoesNotFabricateDaylight() {
        // Roll L1 -> L2 (emits RAM FLAG_EXACT_GRID16 sidecar) -> L3 (exercises
        // stampExactGrid16IntoGrid!)
        long[] solid8 = new long[8];
        Arrays.fill(solid8, ~0L);
        solid8[7] &= ~(1L << 63);
        byte[] sidecar8 =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                solid8, new long[0], 0L, 0L, new long[8], new int[0], false));
        int[] darkCaveQuads = {
            QuadData.packWord0Raw(6, 7, 7, 1, 1, QuadDirection.EAST.dir(), 0x00, false),
            QuadData.packWord1Raw(10, false, false, 0, 3, 0)
        };
        VclodV5Codec.PageNodeEntry l1 =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, -4, 0),
                        (byte) 1,
                        (byte) 0x7F,
                        (byte) 0x00,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) -64,
                        (short) -49,
                        darkCaveQuads,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        sidecar8,
                        false);
        List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(List.of(l1), 2);
        assertEquals(1, lod2.size());
        byte[] l2Sidecar = lod2.getFirst().volumetricSidecar();
        assertTrue(
                l2Sidecar.length > 0 && (l2Sidecar[0] & VolumetricSidecar.FLAG_EXACT_GRID16) != 0,
                "L2 non-0xFF rolled node must carry FLAG_EXACT_GRID16 RAM sidecar for L2->L3 rollup");

        List<VclodV5Codec.PageNodeEntry> lod3 = VclodV5Codec.rollupLodLevel(lod2, 3);
        assertEquals(1, lod3.size());
        int[] l3q = lod3.getFirst().packedVoxelQuads();
        assertTrue(l3q.length >= 2, "Rolled underground L3 node must emit outer boundary quads");
        for (int q = 0; q + 1 < l3q.length; q += 2) {
            assertEquals(
                    0,
                    QuadData.unpackMacroSky4(l3q[q]),
                    "L3 quad hydrated through stampExactGrid16IntoGrid must have sky == 0 (never sky=15)");
        }
    }

    @Test
    void foldSingleFine1mPageNodeTo2mPreservesOuterBoundaryOcclusionWithoutPhantomChunkWalls() {
        BlockStateDescriptorTable desc = testDescriptors();
        // Build a buried underground section at sy = -3 (Y = -48..-33) surrounded on ALL 6 sides by
        // solid deepslate
        // with an internal dark cave cavity in octant 7 (x,y,z in 9..14) so octants 0..6 are
        // full-opaque (0x7F).
        int[] halo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(halo, DEEPSLATE);
        Arrays.fill(light, (byte) 0x00);
        for (int y = 9; y <= 14; y++) {
            for (int z = 9; z <= 14; z++) {
                for (int x = 9; x <= 14; x++) {
                    halo[VoxelSectionSnapshot.index(x, y, z)] = AIR;
                }
            }
        }
        VoxelSectionSnapshot buriedSnap =
                new VoxelSectionSnapshot(
                        0,
                        -3,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        halo,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);

        MacroVoxelDownsampler.DownsampledSection fineMeshed =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        buriedSnap,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null,
                        -3,
                        true);
        byte[] sidecar = fineMeshed.volumetricSidecar();
        assertTrue(fineMeshed.quadCount() > 0, "Internal cave must emit fine1m quads");
        assertTrue(sidecar.length > 0, "Non-0xFF cave section must emit sidecar");

        // Sanity-check: source fine1m section has 0 outer-boundary quads.
        int[] srcQuads = fineMeshed.packedVoxelQuads();
        for (int q = 0; q + 1 < srcQuads.length; q += 2) {
            QuadData qd = QuadData.unpack(srcQuads[q], srcQuads[q + 1]);
            assertFalse(
                    isOuterBoundaryQuad(qd, 16),
                    "Source buried fine1m section must have 0 outer boundary quads, found " + qd);
        }

        // Octants 0..6 are 100% solid deepslate (nodeFullOpaque8 = 0x7F), matching real baker
        // output.
        VclodV5Codec.PageNodeEntry fineEntry =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, -3, 0),
                        (byte) 1,
                        (byte) 0x7F,
                        fineMeshed.uniformLight(),
                        fineMeshed.visibilityMask(),
                        (short) -48,
                        (short) -33,
                        srcQuads,
                        new int[0],
                        Arrays.copyOf(fineMeshed.biomePalette(), fineMeshed.biomePaletteCount()),
                        sidecar,
                        true);

        VclodV5Codec.PageNodeEntry folded = VclodV5Codec.foldSingleFine1mPageNodeTo2m(fineEntry);
        assertFalse(folded.fine1m());
        int[] fq = folded.packedVoxelQuads();
        assertTrue(fq.length >= 2, "Folded buried cave must retain internal cave quads");

        for (int q = 0; q + 1 < fq.length; q += 2) {
            QuadData qd = QuadData.unpack(fq[q], fq[q + 1]);
            assertFalse(
                    isOuterBoundaryQuad(qd, 8),
                    "foldSingleFine1mPageNodeTo2m must NOT resurrect phantom outer chunk-boundary walls, found "
                            + qd);
            assertEquals(
                    0,
                    QuadData.unpackMacroSky4(fq[q]),
                    "Folded underground cave quad must remain pitch dark (sky == 0), found " + qd);
        }
    }

    @Test
    void foldSingleFine1mPageNodeTo2mPreservesGenuinelyExposedOuterFaces() {
        BlockStateDescriptorTable desc = testDescriptors();
        // Surface cliff section: solid stone in x in 0..14, y in 0..15, z in 0..15 (x=15 is AIR!),
        // top halo y=16 is AIR (sunlit sky=15), east halo x=16 is AIR (sunlit sky=15),
        // while WEST (x=-1), DOWN (y=-1), NORTH (z=-1), SOUTH (z=16) halos are solid DEEPSLATE!
        int[] halo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(halo, DEEPSLATE);
        Arrays.fill(light, (byte) 0x00);
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    boolean aboveRoof = y == 16;
                    boolean eastAir = x >= 15 && y >= 0 && z >= 0 && z <= 15;
                    if (aboveRoof || eastAir) {
                        halo[VoxelSectionSnapshot.index(x, y, z)] = AIR;
                        light[VoxelSectionSnapshot.index(x, y, z)] = (byte) 0xF0;
                    }
                }
            }
        }
        VoxelSectionSnapshot cliffSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        halo,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);

        MacroVoxelDownsampler.DownsampledSection fineMeshed =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        cliffSnap,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null,
                        4,
                        true);
        byte[] exactSidecar = fineMeshed.volumetricSidecar();

        VclodV5Codec.PageNodeEntry fineEntry =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0x00,
                        fineMeshed.uniformLight(),
                        fineMeshed.visibilityMask(),
                        (short) 64,
                        (short) 79,
                        fineMeshed.packedVoxelQuads(),
                        new int[0],
                        Arrays.copyOf(fineMeshed.biomePalette(), fineMeshed.biomePaletteCount()),
                        exactSidecar,
                        true);

        VclodV5Codec.PageNodeEntry folded = VclodV5Codec.foldSingleFine1mPageNodeTo2m(fineEntry);
        int[] fq = folded.packedVoxelQuads();
        boolean sawExposedUp = false;
        boolean sawExposedEast = false;
        for (int q = 0; q + 1 < fq.length; q += 2) {
            QuadData qd = QuadData.unpack(fq[q], fq[q + 1]);
            if (qd.direction() == QuadDirection.UP && qd.y() == 7) {
                sawExposedUp = true;
                assertEquals(
                        15,
                        QuadData.unpackMacroSky4(fq[q]),
                        "Exposed sunlit cliff top must retain sky == 15");
            } else if (qd.direction() == QuadDirection.EAST && qd.x() == 7) {
                sawExposedEast = true;
                assertEquals(
                        15,
                        QuadData.unpackMacroSky4(fq[q]),
                        "Exposed sunlit east cliff face must retain sky == 15");
            } else if (isOuterBoundaryQuad(qd, 8)) {
                assertFalse(
                        true,
                        "Occluded outer face (W/D/N/S) must remain culled after fold, found " + qd);
            }
        }
        assertTrue(sawExposedUp, "Genuinely exposed UP outer surface must be preserved after fold");
        assertTrue(
                sawExposedEast,
                "Genuinely exposed EAST outer cliff (at x=14 inside outer 2m slice) must be preserved after fold");
    }

    @Test
    void geometryEpochBumpedToTenAndRejectsEpochNinePages() {
        assertEquals(13, VclodV5Codec.CURRENT_GEOMETRY_EPOCH);
        ByteBuffer hdr =
                ByteBuffer.allocate(VclodV5Codec.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5Codec.writeHeader(hdr, 0, 9, 0L, 1, 64, 0);
        VclodV5Codec.PageHeader parsed9 =
                VclodV5Codec.parseAndValidateHeader(
                        hdr, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L);
        assertEquals(VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH, parsed9.status());
    }

    private static boolean isOuterBoundaryQuad(QuadData qd, int dim) {
        return switch (qd.direction()) {
            case EAST -> qd.x() == dim - 1;
            case WEST -> qd.x() == 0;
            case UP -> qd.y() == dim - 1 && qd.topDrop4() == 0;
            case DOWN -> qd.y() == 0;
            case SOUTH -> qd.z() == dim - 1;
            case NORTH -> qd.z() == 0;
        };
    }
}
