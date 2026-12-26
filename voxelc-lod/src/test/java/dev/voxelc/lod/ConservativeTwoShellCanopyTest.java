package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.testutil.AllocationAssertions;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L0/L2 verification for Track U2 Phase 4b conservative 2-shell {@code 18^3} SWAR canopy erosion,
 * {@code 32^3} 8-section mega-canopy seam invariants ({@code FalseS0 == 0}, {@code VoidHoles ==
 * 0}), {@link DynamicModelTopologyCache} content-hash LRU, and {@link
 * TopologicalQuadClassifier#floodFillExteriorAir}.
 */
final class ConservativeTwoShellCanopyTest {

    @Test
    void
            megaCanopy32CubedAcrossEightSectionsGuaranteesZeroFalseShell0ZeroVoidHolesAndHighInteriorCull() {
        // 30x30x30 canopy occupying world [1..30]^3 across 2x2x2 sections [0..31]^3 (1-voxel
        // exterior air border).
        boolean[][][] canopy = new boolean[32][32][32];
        for (int y = 1; y <= 30; y++) {
            for (int z = 1; z <= 30; z++) {
                for (int x = 1; x <= 30; x++) {
                    canopy[x][y][z] = true;
                }
            }
        }

        int[][][] depthGrid = new int[32][32][32];
        Stream1SectionScratch scratch = new Stream1SectionScratch();
        int totalCanopy = 0;
        int totalShell0 = 0;
        int totalShell1 = 0;
        int totalInteriorCulled = 0;
        int totalInputQuads = 0;
        int totalEmittedQuads = 0;

        for (int sy = 0; sy < 2; sy++) {
            for (int sz = 0; sz < 2; sz++) {
                for (int sx = 0; sx < 2; sx++) {
                    scratch.clear();
                    int baseX = sx * 16;
                    int baseY = sy * 16;
                    int baseZ = sz * 16;
                    for (int ly = -1; ly <= 16; ly++) {
                        for (int lz = -1; lz <= 16; lz++) {
                            for (int lx = -1; lx <= 16; lx++) {
                                int wx = baseX + lx;
                                int wy = baseY + ly;
                                int wz = baseZ + lz;
                                if (wx >= 0
                                        && wx < 32
                                        && wy >= 0
                                        && wy < 32
                                        && wz >= 0
                                        && wz < 32
                                        && canopy[wx][wy][wz]) {
                                    scratch.setVolumetricCanopy(lx, ly, lz, false);
                                }
                            }
                        }
                    }
                    TopologicalQuadClassifier.erodeCanopyTwoShells(scratch);

                    for (int ly = 0; ly < 16; ly++) {
                        for (int lz = 0; lz < 16; lz++) {
                            for (int lx = 0; lx < 16; lx++) {
                                int wx = baseX + lx;
                                int wy = baseY + ly;
                                int wz = baseZ + lz;
                                if (!canopy[wx][wy][wz]) {
                                    depthGrid[wx][wy][wz] = -1;
                                    continue;
                                }
                                int d =
                                        TopologicalQuadClassifier.isCanopyShell0(
                                                        scratch, lx, ly, lz)
                                                ? 0
                                                : (TopologicalQuadClassifier.isCanopyShell1(
                                                                scratch, lx, ly, lz)
                                                        ? 1
                                                        : 2);
                                depthGrid[wx][wy][wz] = d;
                                totalCanopy++;
                                totalInputQuads += 6;
                                if (d == 0) {
                                    totalShell0++;
                                    totalEmittedQuads += 6;
                                } else if (d == 1) {
                                    totalShell1++;
                                    for (QuadDirection dir : QuadDirection.values()) {
                                        int nx = lx + dir.normalX();
                                        int ny = ly + dir.normalY();
                                        int nz = lz + dir.normalZ();
                                        if (TopologicalQuadClassifier.isCanopyShell0(
                                                        scratch, nx, ny, nz)
                                                || TopologicalQuadClassifier.isRimCanopy(
                                                        scratch, nx, ny, nz)) {
                                            totalEmittedQuads++;
                                        }
                                    }
                                } else {
                                    totalInteriorCulled++;
                                }
                            }
                        }
                    }
                }
            }
        }

        // Verify FalseS0 == 0 and VoidHoles == 0 across all 8 sections including every
        // cross-section seam.
        int falseS0 = 0;
        int voidHoles = 0;
        for (int y = 1; y <= 30; y++) {
            for (int z = 1; z <= 30; z++) {
                for (int x = 1; x <= 30; x++) {
                    boolean trueAirAdj =
                            !canopy[x - 1][y][z]
                                    || !canopy[x + 1][y][z]
                                    || !canopy[x][y - 1][z]
                                    || !canopy[x][y + 1][z]
                                    || !canopy[x][y][z - 1]
                                    || !canopy[x][y][z + 1];
                    int d = depthGrid[x][y][z];
                    if (d == 0 && !trueAirAdj) {
                        falseS0++;
                    }
                    if (d == 0) {
                        for (QuadDirection dir : QuadDirection.values()) {
                            int nx = x + dir.normalX();
                            int ny = y + dir.normalY();
                            int nz = z + dir.normalZ();
                            if (canopy[nx][ny][nz] && depthGrid[nx][ny][nz] >= 2) {
                                voidHoles++;
                            }
                        }
                    }
                }
            }
        }

        assertEquals(
                0,
                falseS0,
                "Conservative rim seeding must produce FalseS0 == 0 on 32^3 cross-section seams");
        assertEquals(
                0,
                voidHoles,
                "Conservative rim seeding must produce VoidHoles == 0 behind Shell 0");

        double voxelCullRatio = (double) totalInteriorCulled / totalCanopy;
        double quadCullRatio = 1.0 - ((double) totalEmittedQuads / totalInputQuads);
        // Across 8 sections (15^3 canopy octants), 3 interior seam faces are conservatively seeded
        // as Shell 1
        // to guarantee VoidHoles == 0, yielding (12^3 * 8) / 30^3 = 51.2% voxel cull and > 72% quad
        // cull!
        assertTrue(
                voxelCullRatio >= 0.50,
                "Expected >= 50% interior voxel cull on 30^3 canopy across 8 sections, got "
                        + (voxelCullRatio * 100.0)
                        + "%");
        assertTrue(
                quadCullRatio >= 0.72,
                "Expected >= 72% interior quad cull with cardinal Shell-1 backplates, got "
                        + (quadCullRatio * 100.0)
                        + "%");
        assertTrue(totalShell0 > 0 && totalShell1 > 0);
    }

    @Test
    void dynamicModelTopologyCacheClassifiesDeduplicatesEvictsAndStream1LodConfigClampsBounds() {
        DynamicModelTopologyCache cache = new DynamicModelTopologyCache(32);

        // Diagonal cross flora (2 intersecting non-cardinal cutout planes)
        Stream1InputQuadBuffer crossBuf = new Stream1InputQuadBuffer(16);
        crossBuf.add(
                4.15f,
                4.0f,
                4.15f,
                4.85f,
                4.0f,
                4.85f,
                4.15f,
                4.9f,
                4.15f,
                GeneralQuadLayout.LAYER_CUTOUT,
                false,
                null,
                0xFFFFFFFF,
                1,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0xFFFFFFFF,
                0xF0F0F0F0,
                0);
        crossBuf.add(
                4.85f,
                4.0f,
                4.15f,
                4.15f,
                4.0f,
                4.85f,
                4.85f,
                4.9f,
                4.15f,
                GeneralQuadLayout.LAYER_CUTOUT,
                false,
                null,
                0xFFFFFFFF,
                1,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0xFFFFFFFF,
                0xF0F0F0F0,
                0);

        // Same geometry translated to another cell (10, 8, 2) must yield identical cell-local
        // content hash.
        Stream1InputQuadBuffer shiftedCrossBuf = new Stream1InputQuadBuffer(16);
        shiftedCrossBuf.add(
                10.15f,
                8.0f,
                2.15f,
                10.85f,
                8.0f,
                2.85f,
                10.15f,
                8.9f,
                2.15f,
                GeneralQuadLayout.LAYER_CUTOUT,
                false,
                null,
                0xFFFFFFFF,
                1,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0xFFFFFFFF,
                0xF0F0F0F0,
                0);
        shiftedCrossBuf.add(
                10.85f,
                8.0f,
                2.15f,
                10.15f,
                8.0f,
                2.85f,
                10.85f,
                8.9f,
                2.15f,
                GeneralQuadLayout.LAYER_CUTOUT,
                false,
                null,
                0xFFFFFFFF,
                1,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0xFFFFFFFF,
                0xF0F0F0F0,
                0);

        long h1 = DynamicModelTopologyCache.computeContentHash(crossBuf, 4, 4, 4);
        long h2 = DynamicModelTopologyCache.computeContentHash(shiftedCrossBuf, 10, 8, 2);
        assertEquals(h1, h2, "Cell-local content hash must be translation-invariant");

        DynamicModelTopologyCache.Entry e1 =
                cache.classifyOrGet(crossBuf, 4, 4, 4, false, Stream1LodConfig.DEFAULTS);
        assertEquals(ModelPrototype.CROSS, e1.prototype());
        assertEquals(1L, cache.misses());
        assertEquals(0L, cache.hits());

        DynamicModelTopologyCache.Entry e2 =
                cache.classifyOrGet(shiftedCrossBuf, 10, 8, 2, false, Stream1LodConfig.DEFAULTS);
        assertEquals(e1, e2);
        assertEquals(1L, cache.hits());

        // Strict glass candidate
        Stream1InputQuadBuffer glassBuf = new Stream1InputQuadBuffer(16);
        glassBuf.add(
                0f,
                0f,
                0f,
                1f,
                0f,
                0f,
                0f,
                1f,
                0f,
                GeneralQuadLayout.LAYER_TRANSLUCENT,
                false,
                QuadDirection.NORTH,
                0x80FFFFFF,
                0,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0xFFFFFFFF,
                0xF0F0F0F0,
                0);
        DynamicModelTopologyCache.Entry glassEntry =
                cache.classifyOrGet(glassBuf, 0, 0, 0, true, Stream1LodConfig.DEFAULTS);
        assertEquals(ModelPrototype.CUBE_GLASS, glassEntry.prototype());
        assertTrue(glassEntry.hasSolidAlphaTranslucent());
        assertNotEquals(h1, DynamicModelTopologyCache.computeContentHash(glassBuf, 0, 0, 0));

        // 4-plane non-diagonal crop grid vs flat sheet
        Stream1InputQuadBuffer cropBuf = new Stream1InputQuadBuffer(16);
        for (int p = 0; p < 4; p++) {
            float pos = 0.25f + (p & 1) * 0.5f;
            cropBuf.add(
                    pos,
                    0f,
                    0f,
                    pos,
                    0f,
                    1f,
                    pos,
                    1f,
                    0f,
                    GeneralQuadLayout.LAYER_CUTOUT,
                    false,
                    null,
                    0xFFFFFFFF,
                    1,
                    0f,
                    0f,
                    1f,
                    0f,
                    0f,
                    1f,
                    -1,
                    0xF0F0F0F0,
                    0);
        }
        assertEquals(
                ModelPrototype.CROP_GRID,
                cache.classifyOrGet(cropBuf, 0, 0, 0, false, Stream1LodConfig.DEFAULTS)
                        .prototype());

        Stream1InputQuadBuffer sheetBuf = new Stream1InputQuadBuffer(16);
        sheetBuf.add(
                0f,
                0f,
                0.0625f,
                1f,
                0f,
                0.0625f,
                0f,
                1f,
                0.0625f,
                GeneralQuadLayout.LAYER_CUTOUT,
                false,
                null,
                0xFFFFFFFF,
                1,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                -1,
                0xF0F0F0F0,
                0);
        assertEquals(
                ModelPrototype.FLAT_SHEET,
                cache.classifyOrGet(sheetBuf, 0, 0, 0, false, Stream1LodConfig.DEFAULTS)
                        .prototype());

        // Verify LRU respects bounded maxEntries capacity
        Stream1InputQuadBuffer probe = new Stream1InputQuadBuffer(16);
        for (int i = 0; i < 64; i++) {
            probe.clear();
            float offset = (i % 16) * 0.0625f;
            float height = 0.25f + ((i / 16) * 0.1875f);
            probe.add(
                    offset,
                    0f,
                    0f,
                    offset + 0.5f,
                    0f,
                    0f,
                    offset,
                    height,
                    0f,
                    GeneralQuadLayout.LAYER_OPAQUE,
                    false,
                    null,
                    0xFFFFFFFF,
                    0,
                    0f,
                    0f,
                    1f,
                    0f,
                    0f,
                    1f,
                    0xFFFFFFFF,
                    0xF0F0F0F0,
                    0);
            cache.classifyOrGet(probe, 0, 0, 0, false, Stream1LodConfig.DEFAULTS);
        }
        assertTrue(
                cache.size() <= 32,
                "LRU cache must stay bounded <= maxEntries (32), got " + cache.size());
        cache.clear();
        assertEquals(0, cache.size());

        // Exercise Stream1LodConfig builder validation & clamping
        Stream1LodConfig cfg =
                Stream1LodConfig.builder()
                        .vineRetractionMode(Stream1LodConfig.VineRetractionMode.V2_WHOLE_STRAND)
                        .vineChainMeters(110f)
                        .crossSecondaryMeters(48f)
                        .cropMeters(100f, 40f)
                        .fireOuterMeters(70f)
                        .distinctGlassInnerMeters(52f)
                        .solidifyFarMeters(160f)
                        .shell1BackplateMeters(120f) // clamped up to solidifyFarMeters (160f)
                        .frontierFractions(
                                0.86f, 0.90f, 0.88f) // clamped strictly below shell1CullFraction
                        .addDisabledBlock("mod:custom_block")
                        .addDisabledTag("mod:keep_tag")
                        .addDisableVolumetricTag("mod:custom_no_vol")
                        .putBlockSurvivalOverride("mod:lantern_post", 140f)
                        .putTagSurvivalOverride("mod:reeds", 90f)
                        .build();
        assertEquals(Stream1LodConfig.VineRetractionMode.V2_WHOLE_STRAND, cfg.vineRetractionMode());
        assertTrue(cfg.shell1BackplateMeters() >= cfg.solidifyFarMeters());
        assertTrue(cfg.holeFillStartFraction() < cfg.holeFillEndFraction());
        assertTrue(cfg.holeFillEndFraction() < cfg.shell1CullFraction());
        assertTrue(cfg.isDisabledBlock("mod:custom_block", Set.of()));
        assertTrue(cfg.isDisabledBlock("other", Set.of("#mod:keep_tag")));
        assertTrue(cfg.isVolumetricDisabled(Set.of("#mod:custom_no_vol")));
        assertEquals(140f, cfg.resolveSurvivalOverrideMeters("mod:lantern_post", Set.of()), 1e-4f);
        assertEquals(90f, cfg.resolveSurvivalOverrideMeters("other", Set.of("#mod:reeds")), 1e-4f);
        assertEquals(-1f, cfg.resolveSurvivalOverrideMeters("other", Set.of()), 1e-4f);
    }

    @Test
    @Tag("integration")
    void dynamicModelTopologyCacheFastHitAllocatesZeroBytes() {
        DynamicModelTopologyCache cache = new DynamicModelTopologyCache(32);
        Stream1InputQuadBuffer crossBuf = new Stream1InputQuadBuffer(16);
        crossBuf.add(
                4.15f,
                4.0f,
                4.15f,
                4.85f,
                4.0f,
                4.85f,
                4.15f,
                4.9f,
                4.15f,
                GeneralQuadLayout.LAYER_CUTOUT,
                false,
                null,
                0xFFFFFFFF,
                1,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0xFFFFFFFF,
                0xF0F0F0F0,
                0);
        crossBuf.add(
                4.85f,
                4.0f,
                4.15f,
                4.15f,
                4.0f,
                4.85f,
                4.85f,
                4.9f,
                4.15f,
                GeneralQuadLayout.LAYER_CUTOUT,
                false,
                null,
                0xFFFFFFFF,
                1,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0xFFFFFFFF,
                0xF0F0F0F0,
                0);
        cache.classifyOrGet(crossBuf, 4, 4, 4, false, Stream1LodConfig.DEFAULTS);
        AllocationAssertions.assertZeroAllocations(
                500,
                2_000,
                () -> cache.classifyOrGet(crossBuf, 4, 4, 4, false, Stream1LodConfig.DEFAULTS),
                "DynamicModelTopologyCache.fastHit");
    }

    @Test
    void floodFillExteriorAirPreservesCourtyardsPipesStairsAndHoppersWithZeroFalseHoles() {
        Stream1SectionScratch scratch = new Stream1SectionScratch();
        scratch.clear();

        // Build two structures:
        // 1) Sealed 3x3x3 chamber at [1..3]^3 with interior (2,2,2) -> SEALED
        // 2) Open U-courtyard / pipe / stair-well at [7..11]x[4..8]x[7..11] open at top y=8 ->
        // EXTERIOR
        for (int y = 1; y <= 3; y++) {
            for (int z = 1; z <= 3; z++) {
                for (int x = 1; x <= 3; x++) {
                    if (x == 1 || x == 3 || y == 1 || y == 3 || z == 1 || z == 3) {
                        scratch.setSolid(x, y, z);
                    }
                }
            }
        }
        for (int y = 4; y <= 8; y++) {
            for (int z = 7; z <= 11; z++) {
                for (int x = 7; x <= 11; x++) {
                    boolean wall = x == 7 || x == 11 || z == 7 || z == 11 || y == 4;
                    if (wall) {
                        scratch.setSolid(x, y, z);
                    }
                }
            }
        }
        TopologicalQuadClassifier.floodFillExteriorAir(scratch);

        assertTrue(
                TopologicalQuadClassifier.isSealedCavityCell(scratch, 2, 2, 2),
                "Sealed chamber interior must be culled at 0m");
        for (int y = 5; y <= 8; y++) {
            for (int z = 8; z <= 10; z++) {
                for (int x = 8; x <= 10; x++) {
                    assertTrue(
                            TopologicalQuadClassifier.isExteriorReachable(scratch, x, y, z),
                            "Open courtyard/pipe interior cell must stay EXTERIOR with 0 false holes");
                    assertFalse(TopologicalQuadClassifier.isSealedCavityCell(scratch, x, y, z));
                }
            }
        }
    }
}
