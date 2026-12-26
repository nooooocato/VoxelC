package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * L0 tests for Track {@code U3} {@code FR-2b} {@link MacroStream1ProxyExtractor} and {@link
 * MacroCard16}: verifies {@code P0..P3} proxy extraction anchored to resolved {@link
 * MacroCellAggregator.MacroCellGridSoa}, {@code P0/P1} exemption from {@code < 4}-card dust cull,
 * {@code isGeneralStructuralLattice = false} on {@code LOD >= 1}, {@code LOD 3..4} Stream-0
 * handoff, exact integer coplanar span stitching, and per-node caps ({@code 256} {@code LOD 1} /
 * {@code 192} {@code LOD 2}) trimmed strictly {@code P3 -> P2 -> P1 -> P0}.
 */
final class MacroStream1ProxyExtractorTest {

    private static final int STONE = 1;
    private static final int GLASS_CUBE = 2;
    private static final int GLASS_PANE = 3;
    private static final int PORTAL = 4;
    private static final int WOOD_FENCE = 5;
    private static final int IRON_BARS = 6;
    private static final int BAMBOO = 7;
    private static final int VINE = 8;
    private static final int WHEAT = 9;

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        b.set(
                STONE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                0,
                0xFF808080,
                0f,
                0f);
        b.set(
                GLASS_CUBE,
                BlockStateFlagBit.GLASS_SHELL.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask(),
                0,
                0,
                0.30f,
                20,
                0,
                0xFF99CCFF,
                0f,
                0f);
        b.set(
                GLASS_PANE,
                BlockStateFlagBit.GLASS_SHELL.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.STRUCTURAL_LATTICE.mask(),
                0,
                0,
                0.30f,
                21,
                0,
                0xFF99CCFF,
                0f,
                0f);
        b.set(
                PORTAL,
                BlockStateFlagBit.PORTAL_EMISSIVE.mask() | BlockStateFlagBit.TRANSLUCENT.mask(),
                11,
                0,
                0.70f,
                22,
                0,
                0xFFAA33FF,
                0f,
                0f);
        b.set(
                WOOD_FENCE,
                BlockStateFlagBit.STRUCTURAL_LATTICE.mask()
                        | BlockStateFlagBit.WOODEN_FENCE.mask()
                        | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.53125f,
                30,
                31,
                0,
                0xFFA2824E,
                0f,
                0f);
        b.set(
                IRON_BARS,
                BlockStateFlagBit.STRUCTURAL_LATTICE.mask()
                        | BlockStateFlagBit.PERFORATED_SOLID.mask()
                        | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.28f,
                32,
                0,
                0xFF8A8E90,
                0f,
                0f);
        b.set(
                BAMBOO,
                BlockStateFlagBit.VERTICAL_COLUMN.mask()
                        | BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask()
                        | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.35f,
                40,
                0,
                0xFF5FA028,
                0f,
                0f);
        b.set(
                VINE,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                        | BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.45f,
                41,
                0,
                0xFF48A030,
                0f,
                0f);
        b.set(
                WHEAT,
                BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.45f,
                50,
                0,
                0xFFE6C83A,
                0.85f,
                0.8f);
        return b.build();
    }

    private static VoxelSectionSnapshot snapshotFrom(int[] centerBlocks) {
        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    blocks[VoxelSectionSnapshot.index(x, y, z)] =
                            centerBlocks[(y << 8) | (z << 4) | x];
                }
            }
        }
        return new VoxelSectionSnapshot(0, 4, 0, 1L, 1L, false, blocks, light, biomes);
    }

    @Test
    void p0GlassAndPortalsEmitSingleSidedOutwardShellsAndHandOffToStream0AtLod3() {
        BlockStateDescriptorTable desc = descriptors();
        int[] blocks = new int[4096];
        // 4x4x4 cube of glass at [4..7] plus a 2x4 Nether Portal pane at x=12, z=6, y=2..5.
        for (int y = 4; y < 8; y++) {
            for (int z = 4; z < 8; z++) {
                for (int x = 4; x < 8; x++) {
                    blocks[(y << 8) | (z << 4) | x] = GLASS_CUBE;
                }
            }
        }
        for (int y = 2; y < 6; y++) {
            blocks[(y << 8) | (6 << 4) | 12] = PORTAL;
            blocks[(y << 8) | (6 << 4) | 13] = PORTAL;
        }
        VoxelSectionSnapshot snap = snapshotFrom(blocks);

        MacroCellAggregator.MacroCellGridSoa hull1 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult r1 =
                MacroStream1ProxyExtractor.extract(1, snap, hull1, desc, 0xFF79C05A, 0xFF59AE30);
        assertTrue(r1.p0Count() > 0, "P0 glass/portal must emit MacroCard16 proxies at LOD 1");
        boolean sawSingleSidedGlass = false;
        boolean sawDoubleSidedPortal = false;
        for (int i = 0; i < r1.cardCount(); i++) {
            int base = i * MacroCard16.INT_STRIDE;
            int w1 = r1.cards4()[base + 1];
            int w3 = r1.cards4()[base + 3];
            assertEquals(GeneralQuadLayout.LAYER_TRANSLUCENT, MacroCard16.unpackLayer2(w1));
            assertFalse(
                    MacroCard16.unpackLattice(w3),
                    "LOD >= 1 cards must set isGeneralStructuralLattice = false");
            int mat = MacroCard16.unpackRegionMatIdx12(w1);
            if (mat == 20 && !MacroCard16.unpackDoubleSided(w1)) sawSingleSidedGlass = true;
            if (mat == 22 && MacroCard16.unpackDoubleSided(w1) && MacroCard16.unpackEmissive(w3))
                sawDoubleSidedPortal = true;
        }
        assertTrue(sawSingleSidedGlass, "Full-cube glass P0 outward shell must be single-sided");
        assertTrue(sawDoubleSidedPortal, "Portal P0 pane must be double-sided and emissive");

        // Verify LOD 3 hands off cleanly to Stream 0 (0 MacroCard16 emitted).
        MacroCellAggregator.MacroCellGridSoa hull3 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        3,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult r3 =
                MacroStream1ProxyExtractor.extract(3, snap, hull3, desc, 0xFF79C05A, 0xFF59AE30);
        assertEquals(
                0,
                r3.cardCount(),
                "LOD 3..4 must emit 0 MacroCard16 proxies (100% Stream 0 handoff)");
    }

    @Test
    void p1ExemptFromDustCullConnectedFenceOnlyP2BambooPersistsInLod2AndP3StaggersWithLift() {
        BlockStateDescriptorTable desc = descriptors();
        int[] blocks = new int[4096];
        // Ground stone at y=0..1 so resolved LOD 1 hull has solid floor at my=0 (y=0..1, top=1).
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                blocks[(0 << 8) | (z << 4) | x] = STONE;
                blocks[(1 << 8) | (z << 4) | x] = STONE;
            }
        }
        // Single isolated wood fence post at (2, 2, 2) -> skipped (connected runs only).
        blocks[(2 << 8) | (2 << 4) | 2] = WOOD_FENCE;
        // Connected 2-block wood fence run at (4, 2, 2) & (5, 2, 2) -> emitted as 1 stitched P1
        // card (exempt from <4 dust cull!).
        blocks[(2 << 8) | (2 << 4) | 4] = WOOD_FENCE;
        blocks[(2 << 8) | (2 << 4) | 5] = WOOD_FENCE;
        // Tall 6m bamboo stalk at (8, 2..7, 8) -> persists into LOD 2!
        for (int y = 2; y <= 7; y++) {
            blocks[(y << 8) | (8 << 4) | 8] = BAMBOO;
        }
        // Short 2m bamboo at (10, 2..3, 8) -> LOD 1 only, dropped at LOD 2!
        blocks[(2 << 8) | (8 << 4) | 10] = BAMBOO;
        blocks[(3 << 8) | (8 << 4) | 10] = BAMBOO;
        // Hanging vine sheet against a stone wall at x=0, y=4..7, z=12..13 -> +1/16m hull outset!
        for (int y = 4; y <= 7; y++) {
            blocks[(y << 8) | (12 << 4) | 0] = STONE;
            blocks[(y << 8) | (12 << 4) | 1] = STONE;
            blocks[(y << 8) | (12 << 4) | 2] = VINE;
        }
        // 6 wheat patches across even row (z=12 -> mz=6) and odd row (z=14 -> mz=7) for staggered
        // 2m/4m pitch.
        for (int mx = 0; mx < 6; mx++) {
            blocks[(2 << 8) | (12 << 4) | (mx * 2)] = WHEAT;
            blocks[(2 << 8) | (14 << 4) | (mx * 2)] = WHEAT;
        }

        VoxelSectionSnapshot snap = snapshotFrom(blocks);
        MacroCellAggregator.MacroCellGridSoa hull1 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult r1 =
                MacroStream1ProxyExtractor.extract(1, snap, hull1, desc, 0xFF79C05A, 0xFF59AE30);

        assertEquals(
                1,
                r1.p1Count(),
                "2-block connected wood fence must stitch to 1 P1 card and survive <4 dust cull");
        assertTrue(r1.p2Count() >= 2, "P2 must emit bamboo and vine cards at LOD 1");
        assertTrue(r1.p3Count() >= 4, "P3 staggered wheat ribbons must survive when >= 4 cards");

        boolean sawOdd380 = false, sawEven650 = false, sawCropLift = false, sawVineOutset = false;
        for (int i = 0; i < r1.cardCount(); i++) {
            int base = i * MacroCard16.INT_STRIDE;
            int w0 = r1.cards4()[base];
            int w1 = r1.cards4()[base + 1];
            int w2 = r1.cards4()[base + 2];
            int w3 = r1.cards4()[base + 3];
            int prio = MacroCard16.unpackPrio2(w3);
            if (prio == MacroCard16.PRIO_P1_FENCE_GRATE) {
                assertEquals(
                        31,
                        MacroCard16.unpackRegionMatIdx12(w1),
                        "Wood fence must bind #fence_lod1 side material");
                assertEquals(
                        8,
                        MacroCard16.unpackSpanUQ(w1),
                        "Connected 2m fence run must stitch to spanU = 2.0m (8q)");
            } else if (prio == MacroCard16.PRIO_P2_BAMBOO_VINE
                    && MacroCard16.unpackRegionMatIdx12(w1) == 41) {
                if (MacroCard16.unpackBiasMode2(w0) == MacroCard16.BIAS_HULL_OUTSET) {
                    sawVineOutset = true;
                }
            } else if (prio == MacroCard16.PRIO_P3_CROP_FLORA) {
                if (MacroCard16.unpackBiasMode2(w0) == MacroCard16.BIAS_CROP_LIFT) {
                    sawCropLift = true;
                }
                float d = MacroCard16.decodeSurvivalDistMeters(MacroCard16.unpackDSurv8(w2));
                if (d >= 350f && d <= 410f) sawOdd380 = true;
                if (d >= 610f && d <= 690f) sawEven650 = true;
            }
        }
        assertTrue(sawVineOutset, "Hanging vines must use BIAS_HULL_OUTSET (+1/16 m)");
        assertTrue(
                sawCropLift,
                "P3 crop ribbons must use BIAS_CROP_LIFT (+0.01 m above resolved hull)");
        assertTrue(
                sawOdd380 && sawEven650,
                "P3 ribbons must stagger odd (~380m) and even (~650m) survival distances");

        // Verify P3 < 4-card dust cull drops isolated 2-card wheat while preserving P1 iron bars.
        int[] dustBlocks = new int[4096];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                dustBlocks[(0 << 8) | (z << 4) | x] = STONE;
                dustBlocks[(1 << 8) | (z << 4) | x] = STONE;
            }
        }
        dustBlocks[(2 << 8) | (4 << 4) | 4] = IRON_BARS;
        dustBlocks[(2 << 8) | (10 << 4) | 2] = WHEAT;
        dustBlocks[(2 << 8) | (10 << 4) | 6] = WHEAT;
        VoxelSectionSnapshot dustSnap = snapshotFrom(dustBlocks);
        MacroCellAggregator.MacroCellGridSoa dustHull =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        dustSnap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult dustRes =
                MacroStream1ProxyExtractor.extract(
                        1, dustSnap, dustHull, desc, 0xFF79C05A, 0xFF59AE30);
        assertEquals(1, dustRes.p1Count(), "P1 iron bars must be exempt from <4-card dust cull");
        assertEquals(
                0, dustRes.p3Count(), "P3 isolated 2-card flora dust must be culled (< 4 cards)");

        // Verify LOD 2 keeps tall bamboo (H >= 4m) and drops short 2m bamboo!
        MacroCellAggregator.MacroCellGridSoa hull2 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        2,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult r2 =
                MacroStream1ProxyExtractor.extract(2, snap, hull2, desc, 0xFF79C05A, 0xFF59AE30);
        assertEquals(
                1,
                r2.p2Count(),
                "LOD 2 must keep only tall bamboo (H >= 4m) and drop short 2m bamboo");
    }

    @Test
    void perNodeCapEnforcesPriorityTrimOrderP3ThenP2ThenP1ThenP0AndExpandsTo80BGeneralQuads() {
        BlockStateDescriptorTable desc = descriptors();
        int[] blocks = new int[4096];
        // Pack dense alternating iron bars across almost the entire 16x16x16 section so raw cards >
        // 256!
        for (int y = 0; y < 8; y += 2) {
            for (int z = 0; z < 16; z += 2) {
                for (int x = 0; x < 16; x += 2) {
                    blocks[(y << 8) | (z << 4) | x] = IRON_BARS;
                }
            }
        }
        // Add 2x2x2 glass cube at top corner (P0) that must NEVER be trimmed while P1/P2/P3 exist.
        for (int y = 12; y < 14; y++) {
            for (int z = 12; z < 14; z++) {
                for (int x = 12; x < 14; x++) {
                    blocks[(y << 8) | (z << 4) | x] = GLASS_CUBE;
                }
            }
        }
        VoxelSectionSnapshot snap = snapshotFrom(blocks);
        MacroCellAggregator.MacroCellGridSoa hull1 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult r1 =
                MacroStream1ProxyExtractor.extract(1, snap, hull1, desc, 0xFF79C05A, 0xFF59AE30);

        assertEquals(
                MacroStream1ProxyExtractor.CAP_LOD1_NODE,
                r1.cardCount(),
                "LOD 1 node must cap strictly at <= 256 MacroCard16");
        assertTrue(r1.trimmedCount() > 0);
        assertTrue(
                r1.p0Count() > 0 && r1.p0Stream0FallbackCount() == 0,
                "Trimming must shed P3/P2/P1 before touching P0 glass shells");

        // Verify off-heap 16B -> 80B ByteBuffer expansion populates atlas UV sub-rect, tileSpan,
        // depthBias2,
        // and preserves full-range dSurv8 (> 512 m) without 512 m truncation!
        MacroVoxelDownsampler.MaterialUvLookup stubUvLookup =
                (matId, out4) -> {
                    out4[0] = 0.25f;
                    out4[1] = 0.50f;
                    out4[2] = 0.3125f;
                    out4[3] = 0.5625f;
                    return true;
                };
        ByteBuffer dst =
                ByteBuffer.allocateDirect(r1.cardCount() * GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        float[] uvScratch = new float[4];
        for (int i = 0; i < r1.cardCount(); i++) {
            int base = i * MacroCard16.INT_STRIDE;
            MacroCard16.expandCardToGeneralQuadBuffer(
                    r1.cards4()[base],
                    r1.cards4()[base + 1],
                    r1.cards4()[base + 2],
                    r1.cards4()[base + 3],
                    MacroCard16.unpackRegionMatIdx12(r1.cards4()[base + 1]),
                    stubUvLookup,
                    uvScratch,
                    dst);
        }
        assertEquals(r1.cardCount() * GeneralQuadLayout.BYTE_SIZE, dst.position());
        dst.flip();
        GeneralQuadLayout.GeneralQuad q0 = MacroCard16.readGeneralQuad(dst, 0);
        assertFalse(
                (q0.packedMeta() & GeneralQuadLayout.META_STRUCTURAL_LATTICE) != 0,
                "Expanded LOD >= 1 GeneralQuad must keep META_STRUCTURAL_LATTICE = 0");
        assertEquals(
                0.25f, q0.uvOriginU(), 1e-6f, "Expanded GeneralQuad must preserve sprite atlas u0");
        assertEquals(
                0.0625f,
                q0.uvAxisUU(),
                1e-6f,
                "Expanded GeneralQuad must preserve sprite atlas (u1-u0)");
        assertTrue(
                (q0.bakedShadeOrAux() & 0xFFFF) != 0,
                "Expanded GeneralQuad must populate u8x8 tileSpan so hasGeneralTileRepeat is true");
        assertEquals(
                1,
                (q0.auxFlags() >>> 24) & 0xF,
                "P0 card depthBias2=1 must populate auxFlags[27:24]");

        // Verify 650 m P3 even survival distance survives 16B -> 80B expansion without 512 m
        // clamping.
        int evenCode =
                MacroCard16.encodeSurvivalDistMeters(
                        MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS);
        int w0 = MacroCard16.packW0(0, 8, 0, 4, MacroCard16.BIAS_CROP_LIFT);
        int w1 = MacroCard16.packW1(8, 4, 50, GeneralQuadLayout.LAYER_CUTOUT, true, true);
        int w2 = MacroCard16.packW2(0xE6C83A, evenCode);
        int w3 =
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
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5);
        ByteBuffer p3Buf =
                ByteBuffer.allocateDirect(GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        MacroCard16.expandCardToGeneralQuadBuffer(
                w0, w1, w2, w3, 50, stubUvLookup, uvScratch, p3Buf);
        p3Buf.flip();
        GeneralQuadLayout.GeneralQuad p3Quad = MacroCard16.readGeneralQuad(p3Buf, 0);
        int unpackedKey = BskSurvivalCodec.unpackKey(p3Quad);
        float decodedDist = MacroCard16.decodeSurvivalDistMeters(unpackedKey);
        assertTrue(
                decodedDist >= 620.0f && decodedDist <= 680.0f,
                "P3 even 650 m survival distance must not clamp at 512 m, got " + decodedDist);
        // Verify vertical V-flip (uvOriginV=v1, uvAxisVV=v0-v1) and block/sky light packing
        // (sky=15, blk=0).
        assertEquals(
                0.5625f,
                p3Quad.uvOriginV(),
                1e-6f,
                "Vertical MacroCard16 must anchor bottom to v1");
        assertEquals(
                -0.0625f,
                p3Quad.uvAxisVV(),
                1e-6f,
                "Vertical MacroCard16 must sweep V upward from v1 to v0");
        assertEquals(
                0,
                p3Quad.packedLight() & 0xFF,
                "Daylight MacroCard16 must not bleed skyLight into blockLight");
        assertEquals(
                15,
                (p3Quad.packedLight() >>> 8) & 0xFF,
                "Daylight skyLight=15 must pack as raw 15 in [15:8] matching general_shading.slang lightCoordsToLightmapUv");
    }

    @Test
    void p3EmitsCrossed1mPairsFull2mTallGrassAndSectionFloorY0MeadowsWithPureTint() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        int stone = 1, shortGrass = 2, tallLower = 3, tallUpper = 4;
        b.set(
                stone,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                0,
                0xFF808080,
                0f,
                0f);
        b.set(
                shortGrass,
                BlockStateFlagBit.SURFACE_FLORA.mask()
                        | BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.35f,
                60,
                0,
                0xFF334433,
                0.7f,
                0.5f);
        b.set(
                tallLower,
                BlockStateFlagBit.SURFACE_FLORA.mask()
                        | BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask()
                        | BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.45f,
                61,
                0,
                0xFF334433,
                1.0f,
                0.5f);
        b.set(
                tallUpper,
                BlockStateFlagBit.SURFACE_FLORA.mask()
                        | BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask()
                        | BlockStateFlagBit.DOUBLE_PLANT_UPPER.mask()
                        | BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.35f,
                62,
                0,
                0xFF334433,
                1.0f,
                0.5f);
        BlockStateDescriptorTable desc = b.build();

        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        // Solid ground at y = -1 (section below, e.g. Y = 63) so flora sits at section floor y = 0
        // (Y = 64)!
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                blocks[VoxelSectionSnapshot.index(x, -1, z)] = stone;
            }
        }
        // Place 2-block tall grass at (2, 0..1, 2) and short grass across (4,0,2), (6,0,2),
        // (8,0,2).
        blocks[VoxelSectionSnapshot.index(2, 0, 2)] = tallLower;
        blocks[VoxelSectionSnapshot.index(2, 1, 2)] = tallUpper;
        blocks[VoxelSectionSnapshot.index(4, 0, 2)] = shortGrass;
        blocks[VoxelSectionSnapshot.index(6, 0, 2)] = shortGrass;
        blocks[VoxelSectionSnapshot.index(8, 0, 2)] = shortGrass;
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(0, 4, 0, 1L, 1L, false, blocks, light, biomes);

        MacroCellAggregator.MacroCellGridSoa hull1 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult r1 =
                MacroStream1ProxyExtractor.extract(1, snap, hull1, desc, 0xFF79C05A, 0xFF59AE30);

        boolean sawDiagA = false, sawDiagB = false, sawTallLower = false, sawTallUpperAtY1 = false;
        for (int i = 0; i < r1.cardCount(); i++) {
            int base = i * MacroCard16.INT_STRIDE;
            int w0 = r1.cards4()[base];
            int w1 = r1.cards4()[base + 1];
            int w2 = r1.cards4()[base + 2];
            int orient = MacroCard16.unpackOrient3(w0);
            int mat = MacroCard16.unpackRegionMatIdx12(w1);
            assertEquals(
                    MacroCard16.UNITS_PER_METER,
                    MacroCard16.unpackSpanUQ(w1),
                    "P3 flora must be 1.0 m wide");
            assertEquals(
                    0x79C05A,
                    MacroCard16.unpackTintRgb24(w2),
                    "Biome-tinted flora must use pure grassTint (no proxyArgb double-mul)");
            if (orient == MacroCard16.ORIENT_DIAGONAL_A) sawDiagA = true;
            if (orient == MacroCard16.ORIENT_DIAGONAL_B) sawDiagB = true;
            if (mat == 61 && MacroCard16.unpackOyQ(w0) == 0) sawTallLower = true;
            if (mat == 62 && MacroCard16.unpackOyQ(w0) == 4) sawTallUpperAtY1 = true;
        }
        assertTrue(sawDiagA && sawDiagB, "P3 flora must emit authentic crossed diagonal A+B pairs");
        assertTrue(
                sawTallLower && sawTallUpperAtY1,
                "2-block tall grass on section floor y=0 must emit both lower (y=0) and upper (y=1) sprites");

        // Cross-section-boundary 2-block tall grass: lower half at y=15 (halo y=-1) and upper half
        // at y=0 (e.g. Y=63->64).
        int[] crossBlocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int mx = 0; mx < 4; mx++) {
            int x = mx * 2;
            crossBlocks[VoxelSectionSnapshot.index(x, -1, 4)] = tallLower;
            crossBlocks[VoxelSectionSnapshot.index(x, 0, 4)] = tallUpper;
        }
        VoxelSectionSnapshot crossSnap =
                new VoxelSectionSnapshot(0, 4, 0, 1L, 1L, false, crossBlocks, light, biomes);
        MacroCellAggregator.MacroCellGridSoa crossHull =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        crossSnap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult crossRes =
                MacroStream1ProxyExtractor.extract(
                        1, crossSnap, crossHull, desc, 0xFF79C05A, 0xFF59AE30);
        int upperCardsAtY0 = 0;
        for (int i = 0; i < crossRes.cardCount(); i++) {
            int base = i * MacroCard16.INT_STRIDE;
            int w0 = crossRes.cards4()[base];
            int w1 = crossRes.cards4()[base + 1];
            assertEquals(
                    0,
                    MacroCard16.unpackOyQ(w0),
                    "Cross-boundary upper half must stay strictly at y=0 inside upper section");
            assertEquals(
                    62,
                    MacroCard16.unpackRegionMatIdx12(w1),
                    "Cross-boundary upper half must bind upper sprite material");
            upperCardsAtY0++;
        }
        assertEquals(
                8,
                upperCardsAtY0,
                "4 cross-boundary double plants at y=15->0 must emit 4 crossed A+B pairs (8 cards) at y=0");
    }

    @Test
    void zeroMaterialIdNeverEmitsMissingnoCardsAcrossAllPrioritiesAndSugarCaneUsesSideMaterial() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        int stone = 1, glassZero = 2, barsZero = 3, caneZero = 4, wheatZero = 5, caneReal = 6;
        b.set(
                stone,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                0,
                0xFF808080,
                0f,
                0f);
        b.set(
                glassZero,
                BlockStateFlagBit.GLASS_SHELL.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask(),
                0,
                0,
                0.30f,
                0,
                0,
                0xFF99CCFF,
                0f,
                0f);
        b.set(
                barsZero,
                BlockStateFlagBit.STRUCTURAL_LATTICE.mask()
                        | BlockStateFlagBit.PERFORATED_SOLID.mask()
                        | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.28f,
                0,
                0,
                0xFF8A8E90,
                0f,
                0f);
        b.set(
                caneZero,
                BlockStateFlagBit.VERTICAL_COLUMN.mask()
                        | BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask()
                        | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.35f,
                0,
                0,
                0xCC94C064,
                0f,
                0f);
        b.set(
                wheatZero,
                BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.45f,
                0,
                0,
                0xFFE6C83A,
                0.85f,
                0.8f);
        b.set(
                caneReal,
                BlockStateFlagBit.VERTICAL_COLUMN.mask()
                        | BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask()
                        | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.35f,
                42,
                43,
                0,
                0xCC94C064,
                0f,
                0f);
        BlockStateDescriptorTable desc = b.build();

        int[] zeroBlocks = new int[4096];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                zeroBlocks[(0 << 8) | (z << 4) | x] = stone;
                zeroBlocks[(1 << 8) | (z << 4) | x] = stone;
            }
        }
        for (int y = 4; y < 8; y++) {
            for (int z = 4; z < 8; z++) {
                for (int x = 4; x < 8; x++) {
                    zeroBlocks[(y << 8) | (z << 4) | x] = glassZero;
                }
            }
        }
        zeroBlocks[(2 << 8) | (2 << 4) | 2] = barsZero;
        for (int y = 2; y <= 6; y++) {
            zeroBlocks[(y << 8) | (10 << 4) | 10] = caneZero;
        }
        for (int mx = 0; mx < 6; mx++) {
            zeroBlocks[(2 << 8) | (14 << 4) | (mx * 2)] = wheatZero;
        }
        VoxelSectionSnapshot zeroSnap = snapshotFrom(zeroBlocks);
        for (int lod : new int[] {1, 2}) {
            MacroCellAggregator.MacroCellGridSoa hull =
                    MacroCellAggregator.buildGridSoaIntoScratch(
                            zeroSnap,
                            lod,
                            desc,
                            0xFF79C05A,
                            0xFF59AE30,
                            MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
            MacroStream1ProxyExtractor.ExtractionResult res =
                    MacroStream1ProxyExtractor.extract(
                            lod, zeroSnap, hull, desc, 0xFF79C05A, 0xFF59AE30);
            assertEquals(
                    0,
                    res.cardCount(),
                    "matId == 0 must NEVER emit missingno MacroCard16 at LOD " + lod);
        }

        // Real 5m sugar_cane resolves sideProxyMaterialId (43) cleanly in both LOD 1 and LOD 2.
        int[] caneBlocks = new int[4096];
        for (int y = 2; y <= 6; y++) {
            caneBlocks[(y << 8) | (8 << 4) | 8] = caneReal;
        }
        VoxelSectionSnapshot caneSnap = snapshotFrom(caneBlocks);
        for (int lod : new int[] {1, 2}) {
            MacroCellAggregator.MacroCellGridSoa hull =
                    MacroCellAggregator.buildGridSoaIntoScratch(
                            caneSnap,
                            lod,
                            desc,
                            0xFF79C05A,
                            0xFF59AE30,
                            MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
            MacroStream1ProxyExtractor.ExtractionResult res =
                    MacroStream1ProxyExtractor.extract(
                            lod, caneSnap, hull, desc, 0xFF79C05A, 0xFF59AE30);
            assertEquals(1, res.p2Count(), "5m sugar cane must emit 1 P2 card at LOD " + lod);
            assertEquals(
                    43,
                    MacroCard16.unpackRegionMatIdx12(res.cards4()[1]),
                    "Vertical stalk P2 card must bind sideProxyMaterialId when present");
        }
    }
}
