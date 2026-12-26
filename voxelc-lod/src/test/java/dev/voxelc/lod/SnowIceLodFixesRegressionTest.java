package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.schema.world.DecoArchetype;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Red-first L0 regression tests for 3 LOD mesher / card / aggregator bugs:
 *
 * <ol>
 *   <li>Fig 1A: Crisp white {@code THIN_OVERLAY} snow layers on {@code L1..L4} mountains (directly
 *       promoting {@code UP} material without muddy {@code FLAG_FLORA_SPLATTED} dilution, while
 *       leaving {@code SURFACE_FLORA} short grass unchanged).
 *   <li>Fig 2B: Front-facing cardinal winding in {@link MacroCard16#expandCardToGeneralQuadBuffer}
 *       for all 6 cardinal directions ({@code EAST, WEST, UP, DOWN, SOUTH, NORTH}) matching {@code
 *       quad_clip_homography.slang:367} ({@code det > 0}) and {@link Stream1QuadEncoder}.
 *   <li>Fig 2C: Tight {@code [minY, maxY]} vertical bounds, flush horizontal {@code BIAS_NONE}, and
 *       unloaded horizontal border culling in {@link MacroStream1ProxyExtractor}.
 * </ol>
 */
final class SnowIceLodFixesRegressionTest {

    private static final int GRASS_BLOCK = 1;
    private static final int GRASS_BLOCK_SNOWY = 2;
    private static final int SNOW_LAYER_1 = 3;
    private static final int SHORT_GRASS = 4;
    private static final int ICE = 5;
    private static final int WATER = 6;
    private static final int STONE = 7;

    private static final int MAT_GRASS_TOP = 10;
    private static final int MAT_GRASS_SIDE = 11;
    private static final int MAT_GRASS_SNOW_SIDE = 12;
    private static final int MAT_DIRT = 13;
    private static final int MAT_SNOW = 14;
    private static final int MAT_SHORT_GRASS = 15;
    private static final int MAT_ICE = 16;
    private static final int MAT_WATER = 17;
    private static final int MAT_STONE = 18;

    private static final int COLD_TAIGA_GRASS_TINT = 0xFF80B497;
    private static final int FOLIAGE_TINT = 0xFF59AE30;
    private static final int WATER_TINT = 0xFF3F76E4;
    private static final int SNOW_ARGB = 0xFFF9FEFE;

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        long solid =
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.SOIL_SUPPORT.mask();
        b.set(
                GRASS_BLOCK,
                solid
                        | BlockStateFlagBit.BIOME_TINTED.mask()
                        | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask(),
                0,
                0,
                1.0f,
                new int[] {
                    MAT_GRASS_SIDE,
                    MAT_GRASS_SIDE,
                    MAT_GRASS_TOP,
                    MAT_DIRT,
                    MAT_GRASS_SIDE,
                    MAT_GRASS_SIDE
                },
                1 << QuadDirection.UP.dir(),
                0,
                0xFF79C05A,
                0f,
                0f,
                -1L);
        b.set(
                GRASS_BLOCK_SNOWY,
                solid | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                1.0f,
                new int[] {
                    MAT_GRASS_SNOW_SIDE,
                    MAT_GRASS_SNOW_SIDE,
                    MAT_GRASS_TOP,
                    MAT_DIRT,
                    MAT_GRASS_SNOW_SIDE,
                    MAT_GRASS_SNOW_SIDE
                },
                1 << QuadDirection.UP.dir(),
                0,
                0xFF79C05A,
                0f,
                0f,
                -1L);
        b.set(
                SNOW_LAYER_1,
                DecoArchetype.packIntoFlags(
                        BlockStateFlagBit.THIN_OVERLAY.mask(), DecoArchetype.SURFACE_COVER),
                0,
                0,
                0.90f,
                new int[] {MAT_SNOW, MAT_SNOW, MAT_SNOW, MAT_SNOW, MAT_SNOW, MAT_SNOW},
                0,
                0,
                SNOW_ARGB,
                0.125f,
                1.0f,
                -1L);
        b.set(
                SHORT_GRASS,
                BlockStateFlagBit.SURFACE_FLORA.mask()
                        | BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.35f,
                new int[] {
                    MAT_SHORT_GRASS,
                    MAT_SHORT_GRASS,
                    MAT_SHORT_GRASS,
                    MAT_SHORT_GRASS,
                    MAT_SHORT_GRASS,
                    MAT_SHORT_GRASS
                },
                0x3F,
                0,
                0xFF909090,
                0.55f,
                0.70f,
                -1L);
        b.set(
                ICE,
                BlockStateFlagBit.GLASS_SHELL.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask(),
                0,
                0,
                1.0f,
                new int[] {MAT_ICE, MAT_ICE, MAT_ICE, MAT_ICE, MAT_ICE, MAT_ICE},
                0,
                0,
                0xFF91B7FD,
                0f,
                0f,
                -1L);
        b.set(
                WATER,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                new int[] {MAT_WATER, MAT_WATER, MAT_WATER, MAT_WATER, MAT_WATER, MAT_WATER},
                0x3F,
                0,
                0xFFB8B8B8,
                0f,
                0f,
                -1L);
        b.set(
                STONE,
                solid,
                0,
                0,
                1.0f,
                new int[] {MAT_STONE, MAT_STONE, MAT_STONE, MAT_STONE, MAT_STONE, MAT_STONE},
                0,
                0,
                0xFF808080,
                0f,
                0f,
                -1L);
        return b.build();
    }

    // -------------------------------------------------------------------------
    // 1. Fig 1A: Crisp white snow layers on L1..L4 mountains
    // -------------------------------------------------------------------------

    @Test
    void fig1aSnowLayerPromotesUpFaceToCrispUntintedSnowWithoutFloraSplatInCellAndAboveLayer() {
        BlockStateDescriptorTable desc = descriptors();

        // Case A: 2x2x2 L1 cell with grass_block[snowy=true] at y=0 and snow[layers=1] at y=1
        // (inside cell).
        int[] insideStates = new int[8];
        for (int z = 0; z < 2; z++) {
            for (int x = 0; x < 2; x++) {
                insideStates[0 * 4 + z * 2 + x] = GRASS_BLOCK_SNOWY;
                insideStates[1 * 4 + z * 2 + x] = SNOW_LAYER_1;
            }
        }
        MacroVoxelDownsampler.MacroCell insideCell =
                MacroCellAggregator.downsampleCell(
                        insideStates,
                        new int[4],
                        2,
                        1,
                        desc,
                        COLD_TAIGA_GRASS_TINT,
                        FOLIAGE_TINT,
                        WATER_TINT);
        assertTrue(insideCell.solid());
        assertEquals(
                MAT_SNOW,
                insideCell.materialId(),
                "Snow[layers=1] inside 2x2x2 cell must promote UP face directly to MAT_SNOW");
        assertFalse(
                insideCell.topBiomeTinted(), "Untinted snow UP face must have biomeTint == false");
        assertFalse(
                insideCell.floraSplatted(), "Snow thin overlay must NOT mark FLAG_FLORA_SPLATTED");
        assertEquals(
                0xFFFFFFFF,
                insideCell.topArgb(),
                "Untinted snow UP face must keep topColor == 0xFFFFFFFF (not muddy 0x2D96C1A9)");

        // Case B: 2x2x2 L1 cell filled with grass_block[snowy=true] at y=0..1, snow[layers=1] in
        // aboveStateIds.
        int[] fullGrass = new int[8];
        Arrays.fill(fullGrass, GRASS_BLOCK_SNOWY);
        int[] snowAbove = new int[] {SNOW_LAYER_1, SNOW_LAYER_1, SNOW_LAYER_1, SNOW_LAYER_1};
        MacroVoxelDownsampler.MacroCell aboveCell =
                MacroCellAggregator.downsampleCell(
                        fullGrass,
                        snowAbove,
                        2,
                        1,
                        desc,
                        COLD_TAIGA_GRASS_TINT,
                        FOLIAGE_TINT,
                        WATER_TINT);
        assertTrue(aboveCell.solid());
        assertEquals(
                MAT_SNOW,
                aboveCell.materialId(),
                "Snow[layers=1] in aboveStateIds must promote UP face directly to MAT_SNOW");
        assertFalse(
                aboveCell.topBiomeTinted(),
                "Untinted snow UP face from aboveStateIds must have biomeTint == false");
        assertFalse(
                aboveCell.floraSplatted(),
                "Snow thin overlay from aboveStateIds must NOT mark FLAG_FLORA_SPLATTED");
        assertEquals(
                0xFFFFFFFF,
                aboveCell.topArgb(),
                "Untinted snow UP face from aboveStateIds must keep topColor == 0xFFFFFFFF");

        // Case C: Full section L1 downsample + L2 rollup -> 0 Stream-1 cards, crisp snow UP at L1 &
        // L2.
        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                blocks[VoxelSectionSnapshot.index(x, 0, z)] = GRASS_BLOCK_SNOWY;
                blocks[VoxelSectionSnapshot.index(x, 1, z)] = SNOW_LAYER_1;
            }
        }
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        blocks,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection l1Sec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap, 1, desc, COLD_TAIGA_GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        assertEquals(
                0,
                l1Sec.macroCards16().length,
                "Snow thin overlay must keep 0 Stream-1 cards (L-2 FR-3)");
        boolean sawL1SnowUp = false;
        for (int i = 0; i < l1Sec.quadCount(); i++) {
            int w0 = l1Sec.packedVoxelQuads()[i * 2];
            int w1 = l1Sec.packedVoxelQuads()[i * 2 + 1];
            QuadData q = QuadData.unpack(w0, w1);
            if (q.direction() == QuadDirection.UP) {
                sawL1SnowUp = true;
                assertEquals(MAT_SNOW, q.materialId(), "L1 mountain UP quad must use MAT_SNOW");
                assertFalse(q.biomeTint(), "L1 snow UP quad must be untinted");
                assertEquals(
                        0,
                        w1 & QuadData.FLAG_FLORA_SPLAT,
                        "L1 snow UP quad must NOT have FLAG_FLORA_SPLAT");
                assertEquals(
                        0xFFFFFFFF,
                        l1Sec.biomePalette()[q.biomeColorIdx()],
                        "L1 snow UP palette entry must be 0xFFFFFFFF");
            }
        }
        assertTrue(sawL1SnowUp, "Expected L1 UP snow quad");

        // Rollup L1 -> L2 must stay crisp snow-white too!
        MacroCellAggregator.MacroCellGridSoa l1Grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap, 1, desc, COLD_TAIGA_GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        MacroCellAggregator.MacroCellGridSoa l2Grid =
                PorterDuffPyramidRollup.rollup2x2x2(l1Grid, 2);
        int l2Cell = l2Grid.index(0, 0, 0);
        assertEquals(
                MAT_SNOW,
                l2Grid.faceMat(l2Cell, QuadDirection.UP.dir()),
                "L2 rolled snow mountain cell must keep MAT_SNOW on UP");
        assertFalse(
                l2Grid.isFaceTinted(l2Cell, QuadDirection.UP.dir()),
                "L2 rolled snow mountain UP face must remain untinted");
        assertFalse(
                l2Grid.isFloraSplatted(l2Cell),
                "L2 rolled snow mountain cell must not be flora-splatted");
        assertEquals(0xFFFFFFFF, l2Grid.topArgb[l2Cell]);
    }

    @Test
    void fig1aSlopedSnowMountainStepPromotesToSnowWhileNormalShortGrassKeepsFloraSplat() {
        BlockStateDescriptorTable desc = descriptors();

        // Sloped mountain step: half snow-covered grass (x=0, z=0..1), half air (x=1, z=0..1).
        int[] slopeStates = new int[8];
        slopeStates[0 * 4 + 0 * 2 + 0] = GRASS_BLOCK_SNOWY;
        slopeStates[0 * 4 + 1 * 2 + 0] = GRASS_BLOCK_SNOWY;
        slopeStates[1 * 4 + 0 * 2 + 0] = SNOW_LAYER_1;
        slopeStates[1 * 4 + 1 * 2 + 0] = SNOW_LAYER_1;
        MacroVoxelDownsampler.MacroCell slopeCell =
                MacroCellAggregator.downsampleCell(
                        slopeStates,
                        new int[4],
                        2,
                        1,
                        desc,
                        COLD_TAIGA_GRASS_TINT,
                        FOLIAGE_TINT,
                        WATER_TINT);
        assertTrue(slopeCell.solid());
        assertEquals(
                MAT_SNOW,
                slopeCell.materialId(),
                "Sloped mountain step (2 snow-covered grass cols + 2 air cols) must promote UP to MAT_SNOW");
        assertFalse(slopeCell.topBiomeTinted());
        assertFalse(slopeCell.floraSplatted());
        assertEquals(0xFFFFFFFF, slopeCell.topArgb());

        // Mountain peak corner: 1 snow-covered grass col + 3 air cols (overlayCols=1,
        // exposedTopSolidCols=1).
        int[] peakStates = new int[8];
        peakStates[0 * 4 + 0 * 2 + 0] = GRASS_BLOCK_SNOWY;
        peakStates[1 * 4 + 0 * 2 + 0] = SNOW_LAYER_1;
        MacroVoxelDownsampler.MacroCell peakCell =
                MacroCellAggregator.downsampleCell(
                        peakStates,
                        new int[4],
                        2,
                        1,
                        desc,
                        COLD_TAIGA_GRASS_TINT,
                        FOLIAGE_TINT,
                        WATER_TINT);
        assertTrue(peakCell.solid());
        assertEquals(
                MAT_SNOW,
                peakCell.materialId(),
                "Mountain peak corner (1 snow-covered grass col + 3 air cols) must promote UP to MAT_SNOW");
        assertFalse(peakCell.topBiomeTinted());
        assertFalse(peakCell.floraSplatted());

        // Control: normal grass_block + short_grass (SURFACE_FLORA, NOT THIN_OVERLAY) MUST keep
        // FLAG_FLORA_SPLATTED!
        int[] meadowStates = new int[8];
        for (int z = 0; z < 2; z++) {
            for (int x = 0; x < 2; x++) {
                meadowStates[0 * 4 + z * 2 + x] = GRASS_BLOCK;
                meadowStates[1 * 4 + z * 2 + x] = SHORT_GRASS;
            }
        }
        MacroVoxelDownsampler.MacroCell meadowCell =
                MacroCellAggregator.downsampleCell(
                        meadowStates,
                        new int[4],
                        2,
                        1,
                        desc,
                        COLD_TAIGA_GRASS_TINT,
                        FOLIAGE_TINT,
                        WATER_TINT);
        assertTrue(meadowCell.solid());
        assertEquals(
                MAT_GRASS_TOP,
                meadowCell.materialId(),
                "Normal grass_block + short_grass must keep MAT_GRASS_TOP (not promoted)");
        assertTrue(
                meadowCell.floraSplatted(),
                "Normal grass_block + short_grass (SURFACE_FLORA) must keep FLAG_FLORA_SPLATTED");
    }

    // -------------------------------------------------------------------------
    // 2. Fig 2B: MacroCard16 front-facing winding across all 6 cardinal orientations
    // -------------------------------------------------------------------------

    @Test
    void
            fig2bAllSixCardinalMacroCardOrientationsCoverExactAabbAndProducePositiveFrontFacingWinding() {
        MacroVoxelDownsampler.MaterialUvLookup uvLookup =
                (matId, out4) -> {
                    out4[0] = 0.25f;
                    out4[1] = 0.50f;
                    out4[2] = 0.3125f;
                    out4[3] = 0.5625f;
                    return true;
                };
        float[] uvScratch = new float[4];
        ByteBuffer buf =
                ByteBuffer.allocateDirect(GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);

        int oxQ = 4; // 1.0 m
        int oyQ = 8; // 2.0 m
        int ozQ = 12; // 3.0 m
        int spanUQ = 12; // 3.0 m
        int spanVQ = 8; // 2.0 m
        float ox = oxQ * MacroCard16.QUARTER_METER;
        float oy = oyQ * MacroCard16.QUARTER_METER;
        float oz = ozQ * MacroCard16.QUARTER_METER;
        float spanU = spanUQ * MacroCard16.QUARTER_METER;
        float spanV = spanVQ * MacroCard16.QUARTER_METER;

        for (int dir = 0; dir < 6; dir++) {
            QuadDirection qd = QuadDirection.fromDir(dir);
            int w0 = MacroCard16.packW0(oxQ, oyQ, ozQ, dir, MacroCard16.BIAS_NONE);
            int w1 =
                    MacroCard16.packW1(
                            spanUQ,
                            spanVQ,
                            MAT_ICE,
                            GeneralQuadLayout.LAYER_TRANSLUCENT,
                            false,
                            false);
            int w2 = MacroCard16.packW2(0xFFFFFF, 0);
            int w3 =
                    MacroCard16.packW3(
                            15,
                            0,
                            0,
                            0,
                            0,
                            MacroCard16.PRIO_P0_GLASS_PORTAL,
                            1,
                            false,
                            false,
                            GeneralQuadLayout.ALPHA_CUTOFF_NONE);

            buf.clear();
            MacroCard16.expandCardToGeneralQuadBuffer(
                    w0, w1, w2, w3, MAT_ICE, uvLookup, uvScratch, buf);
            buf.flip();
            GeneralQuadLayout.GeneralQuad q = MacroCard16.readGeneralQuad(buf, 0);

            // 1. Exact world-space AABB coverage across all 4 corners (p00, p10, p01, p11).
            float[] xs = {
                q.originX(),
                q.originX() + q.edgeUX(),
                q.originX() + q.edgeVX(),
                q.originX() + q.edgeUX() + q.edgeVX()
            };
            float[] ys = {
                q.originY(),
                q.originY() + q.edgeUY(),
                q.originY() + q.edgeVY(),
                q.originY() + q.edgeUY() + q.edgeVY()
            };
            float[] zs = {
                q.originZ(),
                q.originZ() + q.edgeUZ(),
                q.originZ() + q.edgeVZ(),
                q.originZ() + q.edgeUZ() + q.edgeVZ()
            };
            float minX = min4(xs), maxX = max4(xs);
            float minY = min4(ys), maxY = max4(ys);
            float minZ = min4(zs), maxZ = max4(zs);

            float expMaxX = (dir == 0 || dir == 1) ? ox : (ox + spanU);
            float expMaxY = (dir == 2 || dir == 3) ? oy : (oy + spanV);
            float expMaxZ =
                    (dir == 0 || dir == 1)
                            ? (oz + spanU)
                            : ((dir == 2 || dir == 3) ? (oz + spanV) : oz);

            assertEquals(ox, minX, 1e-6f, qd + " minX mismatch");
            assertEquals(expMaxX, maxX, 1e-6f, qd + " maxX mismatch");
            assertEquals(oy, minY, 1e-6f, qd + " minY mismatch");
            assertEquals(expMaxY, maxY, 1e-6f, qd + " maxY mismatch");
            assertEquals(oz, minZ, 1e-6f, qd + " minZ mismatch");
            assertEquals(expMaxZ, maxZ, 1e-6f, qd + " maxZ mismatch");

            // 2. Exact front-facing winding matching Stream1QuadEncoder &
            // quad_clip_homography.slang:367!
            float cx = q.edgeUY() * q.edgeVZ() - q.edgeUZ() * q.edgeVY();
            float cy = q.edgeUZ() * q.edgeVX() - q.edgeUX() * q.edgeVZ();
            float cz = q.edgeUX() * q.edgeVY() - q.edgeUY() * q.edgeVX();
            float dotN = cx * qd.normalX() + cy * qd.normalY() + cz * qd.normalZ();
            assertEquals(
                    spanU * spanV,
                    dotN,
                    1e-4f,
                    qd
                            + " must satisfy dot(cross(edgeU, edgeV), outwardNormal) == +(spanU * spanV) so det > 0");

            // 3. Direct homography determinant check matching quad_clip_homography.slang:348-367
            //    with camera positioned 10m directly in front of the face center looking along
            // -normal.
            float det = computeFrontViewHomographyDet(q, qd);
            assertTrue(
                    det > 0.0f,
                    qd + " screen homography det must be > 0 (not backface-culled), got " + det);

            // 4. Atlas UVs stay un-mirrored along U and properly oriented along V.
            assertEquals(0.25f, q.uvOriginU(), 1e-6f, qd + " uvOriginU");
            assertEquals(0.0625f, q.uvAxisUU(), 1e-6f, qd + " uvAxisUU");
            assertEquals(0.5625f, q.uvOriginV(), 1e-6f, qd + " uvOriginV");
            assertEquals(-0.0625f, q.uvAxisVV(), 1e-6f, qd + " uvAxisVV");
        }
    }

    /**
     * Computes exact {@code quad_clip_homography.slang:348-365} {@code det} from a front-facing
     * camera.
     */
    private static float computeFrontViewHomographyDet(
            GeneralQuadLayout.GeneralQuad q, QuadDirection qd) {
        // Place camera at face center + 10 * normal looking toward face center (-normal).
        float midX = q.originX() + 0.5f * (q.edgeUX() + q.edgeVX());
        float midY = q.originY() + 0.5f * (q.edgeUY() + q.edgeVY());
        float midZ = q.originZ() + 0.5f * (q.edgeUZ() + q.edgeVZ());
        float camX = midX + 10.0f * qd.normalX();
        float camY = midY + 10.0f * qd.normalY();
        float camZ = midZ + 10.0f * qd.normalZ();

        // Right-handed camera basis: forward = -normal, upRef = (0,1,0) or (0,0,-1) for UP/DOWN.
        float fx = -qd.normalX(), fy = -qd.normalY(), fz = -qd.normalZ();
        float upRefX = 0f,
                upRefY = (qd.normalY() == 0) ? 1f : 0f,
                upRefZ = (qd.normalY() == 0) ? 0f : -qd.normalY();
        // right = normalize(cross(forward, upRef))
        float rx = fy * upRefZ - fz * upRefY;
        float ry = fz * upRefX - fx * upRefZ;
        float rz = fx * upRefY - fy * upRefX;
        float rLen = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
        rx /= rLen;
        ry /= rLen;
        rz /= rLen;
        // trueUp = cross(right, forward)
        float ux = ry * fz - rz * fy;
        float uy = rz * fx - rx * fz;
        float uz = rx * fy - ry * fx;

        // Project (origin - cam), edgeU, edgeV with OpenGL/MC perspective (m00=1, m11=1,
        // w=-z_view).
        float oxRel = q.originX() - camX, oyRel = q.originY() - camY, ozRel = q.originZ() - camZ;
        float c0x = oxRel * rx + oyRel * ry + ozRel * rz;
        float c0y = oxRel * ux + oyRel * uy + ozRel * uz;
        float c0w = oxRel * fx + oyRel * fy + ozRel * fz;

        float dux = q.edgeUX() * rx + q.edgeUY() * ry + q.edgeUZ() * rz;
        float duy = q.edgeUX() * ux + q.edgeUY() * uy + q.edgeUZ() * uz;
        float duw = q.edgeUX() * fx + q.edgeUY() * fy + q.edgeUZ() * fz;

        float dvx = q.edgeVX() * rx + q.edgeVY() * ry + q.edgeVZ() * rz;
        float dvy = q.edgeVX() * ux + q.edgeVY() * uy + q.edgeVZ() * uz;
        float dvw = q.edgeVX() * fx + q.edgeVY() * fy + q.edgeVZ() * fz;

        float fw = 1280.0f, fh = 720.0f;
        float hx0 = (dux + duw) * 0.5f * fw,
                hx1 = (dvx + dvw) * 0.5f * fw,
                hx2 = (c0x + c0w) * 0.5f * fw;
        float hy0 = (duy + duw) * 0.5f * fh,
                hy1 = (dvy + dvw) * 0.5f * fh,
                hy2 = (c0y + c0w) * 0.5f * fh;
        float hw0 = duw, hw1 = dvw, hw2 = c0w;

        float cof0x = hy1 * hw2 - hy2 * hw1;
        float cof0y = hy2 * hw0 - hy0 * hw2;
        float cof0z = hy0 * hw1 - hy1 * hw0;
        return hx0 * cof0x + hx1 * cof0y + hx2 * cof0z;
    }

    // -------------------------------------------------------------------------
    // 3. Fig 2C: Tight [minY, maxY] P0 ice sheet height & unloaded ocean border cull
    // -------------------------------------------------------------------------

    @Test
    void fig2cOneBlockIceSheetAtY14EmitsExactY15UpCardWithNo2mProtrudingWalls() {
        BlockStateDescriptorTable desc = descriptors();
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);

        // Full frozen ocean: water at y=0..13, 1-block-thick ice sheet at y=14, air at y=15.
        // All 4 horizontal neighbors are resident frozen ocean (ice at y=14 in halo).
        int[] oceanBlocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = -1; z <= 16; z++) {
            for (int x = -1; x <= 16; x++) {
                for (int y = 0; y <= 13; y++) {
                    oceanBlocks[VoxelSectionSnapshot.index(x, y, z)] = WATER;
                }
                oceanBlocks[VoxelSectionSnapshot.index(x, 14, z)] = ICE;
            }
        }
        VoxelSectionSnapshot oceanSnap =
                new VoxelSectionSnapshot(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        oceanBlocks,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroCellAggregator.MacroCellGridSoa oceanHull =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        oceanSnap, 1, desc, COLD_TAIGA_GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        MacroStream1ProxyExtractor.ExtractionResult oceanRes =
                MacroStream1ProxyExtractor.extract(
                        1, oceanSnap, oceanHull, desc, COLD_TAIGA_GRASS_TINT, FOLIAGE_TINT);

        assertTrue(oceanRes.p0Count() > 0, "1-block ice sheet must emit P0 cards");
        boolean sawExactUp = false;
        ByteBuffer tmp =
                ByteBuffer.allocateDirect(GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < oceanRes.cardCount(); i++) {
            int b = i * MacroCard16.INT_STRIDE;
            int w0 = oceanRes.cards4()[b];
            int w1 = oceanRes.cards4()[b + 1];
            int w2 = oceanRes.cards4()[b + 2];
            int w3 = oceanRes.cards4()[b + 3];
            int orient = MacroCard16.unpackOrient3(w0);
            assertTrue(
                    orient == QuadDirection.UP.dir() || orient == QuadDirection.DOWN.dir(),
                    "Flat frozen ocean surrounded by resident ice must emit 0 vertical side walls, got orient="
                            + orient);
            if (orient == QuadDirection.UP.dir()) {
                sawExactUp = true;
                assertEquals(
                        15 * MacroCard16.UNITS_PER_METER,
                        MacroCard16.unpackOyQ(w0),
                        "1-block ice sheet at y=14 must emit UP card at oy=15.0 (Y=63.0), NOT 16.0 (Y=64.0)");
                assertEquals(
                        MacroCard16.BIAS_NONE,
                        MacroCard16.unpackBiasMode2(w0),
                        "Horizontal ice UP card must use BIAS_NONE (exact flush with L0 ice at Y=63.0)");
                tmp.clear();
                MacroCard16.expandCardToGeneralQuadBuffer(w0, w1, w2, w3, MAT_ICE, tmp);
                tmp.flip();
                GeneralQuadLayout.GeneralQuad q = MacroCard16.readGeneralQuad(tmp, 0);
                assertEquals(
                        15.0f,
                        q.originY(),
                        1e-6f,
                        "Expanded UP ice quad must sit at exact oy=15.0");
                float crossY = q.edgeUZ() * q.edgeVX() - q.edgeUX() * q.edgeVZ();
                assertTrue(crossY > 0.0f, "Expanded UP ice quad must have front-facing +Y winding");
            }
        }
        assertTrue(sawExactUp, "Expected UP P0 card on 1-block ice sheet at y=14");

        // Isolated 4x1x4 ice patch at y=14 surrounded by air: vertical side walls must be 1.0m tall
        // (y=14..15), NOT 2.0m!
        int[] patchBlocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 4; z < 8; z++) {
            for (int x = 4; x < 8; x++) {
                patchBlocks[VoxelSectionSnapshot.index(x, 14, z)] = ICE;
            }
        }
        VoxelSectionSnapshot patchSnap =
                new VoxelSectionSnapshot(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        patchBlocks,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroCellAggregator.MacroCellGridSoa patchHull =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        patchSnap, 1, desc, COLD_TAIGA_GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        MacroStream1ProxyExtractor.ExtractionResult patchRes =
                MacroStream1ProxyExtractor.extract(
                        1, patchSnap, patchHull, desc, COLD_TAIGA_GRASS_TINT, FOLIAGE_TINT);

        int sideWallCount = 0;
        for (int i = 0; i < patchRes.cardCount(); i++) {
            int b = i * MacroCard16.INT_STRIDE;
            int w0 = patchRes.cards4()[b];
            int w1 = patchRes.cards4()[b + 1];
            int orient = MacroCard16.unpackOrient3(w0);
            if (orient == QuadDirection.EAST.dir()
                    || orient == QuadDirection.WEST.dir()
                    || orient == QuadDirection.SOUTH.dir()
                    || orient == QuadDirection.NORTH.dir()) {
                sideWallCount++;
                assertEquals(
                        14 * MacroCard16.UNITS_PER_METER,
                        MacroCard16.unpackOyQ(w0),
                        "1-block ice patch side wall must start at oy=14.0");
                assertEquals(
                        MacroCard16.UNITS_PER_METER,
                        MacroCard16.unpackSpanVQ(w1),
                        "1-block ice patch side wall must have tight 1.0m height (4q), NOT 2.0m (8q)");
            }
        }
        assertEquals(
                4,
                sideWallCount,
                "4x1x4 isolated ice patch must stitch into 4 tight 1.0m side walls");
    }

    @Test
    void
            fig2cUnloadedHorizontalOceanIceBorderEmitsZeroBorderWallsWhileResidentAirBorderKeepsSideFace() {
        BlockStateDescriptorTable desc = descriptors();
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);

        // Frozen ocean ice sheet across full section at y=14 (water below at y=0..13):
        // - EAST (+X, dir=0): UNLOADED (residentCardinalMask bit 0 == 0, halo == 0) -> MUST emit 0
        // EAST walls!
        // - WEST (-X, dir=1): RESIDENT AIR (residentCardinalMask bit 1 == 1, halo == 0) -> MUST
        // emit WEST side face!
        // - SOUTH/NORTH (dir=4,5): RESIDENT ICE (halo == ICE) -> MUST emit 0 SOUTH/NORTH walls!
        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y <= 13; y++) {
                    blocks[VoxelSectionSnapshot.index(x, y, z)] = WATER;
                }
                blocks[VoxelSectionSnapshot.index(x, 14, z)] = ICE;
            }
        }
        for (int x = 0; x < 16; x++) {
            blocks[VoxelSectionSnapshot.index(x, 14, -1)] = ICE;
            blocks[VoxelSectionSnapshot.index(x, 14, 16)] = ICE;
        }
        int residentMask = 0x3F & ~(1 << QuadDirection.EAST.dir());
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        residentMask,
                        true,
                        blocks,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroCellAggregator.MacroCellGridSoa hull =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap, 1, desc, COLD_TAIGA_GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        MacroStream1ProxyExtractor.ExtractionResult res =
                MacroStream1ProxyExtractor.extract(
                        1, snap, hull, desc, COLD_TAIGA_GRASS_TINT, FOLIAGE_TINT);

        int eastWalls = 0;
        int westWalls = 0;
        int northSouthWalls = 0;
        for (int i = 0; i < res.cardCount(); i++) {
            int b = i * MacroCard16.INT_STRIDE;
            int w0 = res.cards4()[b];
            int w1 = res.cards4()[b + 1];
            int orient = MacroCard16.unpackOrient3(w0);
            if (orient == QuadDirection.EAST.dir()) {
                eastWalls++;
            } else if (orient == QuadDirection.WEST.dir()) {
                westWalls++;
                assertEquals(
                        MacroCard16.UNITS_PER_METER,
                        MacroCard16.unpackSpanVQ(w1),
                        "Resident air WEST ice face must have tight 1.0m height");
            } else if (orient == QuadDirection.SOUTH.dir() || orient == QuadDirection.NORTH.dir()) {
                northSouthWalls++;
            }
        }
        assertEquals(
                0,
                eastWalls,
                "Unloaded EAST ocean-ice chunk border (residentCardinalMask bit 0 == 0) must emit 0 border walls");
        assertEquals(
                0,
                northSouthWalls,
                "Resident ICE NORTH/SOUTH borders must emit 0 internal seam walls");
        assertTrue(
                westWalls > 0,
                "Resident AIR WEST ice border (residentCardinalMask bit 1 == 1) must keep its side face");
    }

    private static float min4(float[] a) {
        return Math.min(Math.min(a[0], a[1]), Math.min(a[2], a[3]));
    }

    private static float max4(float[] a) {
        return Math.max(Math.max(a[0], a[1]), Math.max(a[2], a[3]));
    }
}
