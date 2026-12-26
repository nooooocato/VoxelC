package dev.voxelc.lod;

import dev.voxelc.lod.deco.DecoRoutingPolicy;
import dev.voxelc.lod.deco.LinearChainMerger;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.streaming.VoxelSectionView;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.schema.world.DecoArchetype;
import java.util.Arrays;

/**
 * {@code LOD 1..2} sparse hybrid {@link MacroCard16} Stream-1 proxy extractor anchored strictly to
 * the resolved {@link MacroCellAggregator.MacroCellGridSoa} hull (Track {@code U3} {@code FR-2b}):
 *
 * <ul>
 *   <li>{@code P0} Clear/stained glass, panes, ice, portals: outward single-sided translucent
 *       shells ({@code doubleSided} only for 1-thin panes/portals, {@code LOD 2} {@code 4 m}
 *       interior partition cull, {@code LOD 3..4} Stream-0 handoff).
 *   <li>{@code P1} Grates/roots/bars/chains/scaffolding &amp; {@code 1.0 m} {@code K3a}-mipped
 *       wooden fence panels (connected runs only, {@code isGeneralStructuralLattice = false} on
 *       {@code LOD >= 1}, unified physics {@code d_max = f_y * H_card * clamp(0.72 * opaqueRatio,
 *       0.18, 0.38)}). {@code P0/P1} are strictly exempt from the {@code < 4}-card dust cull.
 *   <li>{@code P2} Bamboo, sugarcane, hanging vines ({@code +1/16 m} hull outset; tall bamboo
 *       {@code H >= 4 m} persists into {@code LOD 2}).
 *   <li>{@code P3} Staggered {@code 2 m / 4 m} pitch crop/flower/tall-grass ribbons ({@code odd
 *       ~380 m}, {@code even ~650 m}, {@code +0.01 m} lift above resolved Stream-0 hull; {@code <
 *       4}-card dust cull restricted solely to {@code P3}).
 * </ul>
 *
 * <p>Enforces per-node caps ({@code <= 256} for {@code n=1 / LOD 1}, {@code <= 192} for {@code n=2
 * / LOD 2}), trimming strictly in {@code P3 -> P2 -> P1 -> P0} priority order with Stream-0
 * fallback tracking.
 */
public final class MacroStream1ProxyExtractor {

    /** Maximum {@code MacroCard16} proxies per {@code LOD 1} ({@code n=1}) node. */
    public static final int CAP_LOD1_NODE = 256;

    /** Maximum {@code MacroCard16} proxies per {@code LOD 2} ({@code n=2}) node. */
    public static final int CAP_LOD2_NODE = 192;

    /**
     * Minimum {@code P3} card count below which isolated clutter specks are dust-culled ({@code
     * P0/P1} exempt; 2 cards per crossed plant -> < 3 plants).
     */
    public static final int P3_DUST_CULL_MIN_CARDS = 6;

    /** Survival distance for odd-pitch {@code P3} crop/flower ribbons ({@code ~380 m}). */
    public static final float P3_ODD_SURVIVAL_METERS = 380.0f;

    /** Survival distance for even-pitch {@code P3} crop/flower ribbons ({@code ~650 m}). */
    public static final float P3_EVEN_SURVIVAL_METERS = 650.0f;

    /** Survival distance for {@code P2} tall bamboo/vine proxies ({@code ~520 m}). */
    public static final float P2_SURVIVAL_METERS = 520.0f;

    private static final int[] DIR_DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DIR_DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DIR_DZ = {0, 0, 0, 0, 1, -1};
    private static final ThreadLocal<CardCollector> THREAD_COLLECTOR =
            ThreadLocal.withInitial(() -> new CardCollector(512));

    /**
     * Extracted {@code MacroCard16} batch plus per-priority trim &amp; Stream-0 fallback telemetry.
     */
    public record ExtractionResult(
            int[] cards4,
            int cardCount,
            int p0Count,
            int p1Count,
            int p2Count,
            int p3Count,
            int trimmedCount,
            int p0Stream0FallbackCount) {
        public static final ExtractionResult EMPTY =
                new ExtractionResult(new int[0], 0, 0, 0, 0, 0, 0, 0);

        public Stream1QuadList toStream1QuadList() {
            return toStream1QuadList(null);
        }

        public Stream1QuadList toStream1QuadList(MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
            return MacroCard16.expandToStream1QuadList(cards4, cardCount, id -> id, uvLookup);
        }
    }

    private MacroStream1ProxyExtractor() {}

    /**
     * Returns the hard per-node {@code MacroCard16} cap for {@code lodLevel} ({@code 0} for {@code
     * LOD >= 3}).
     */
    public static int maxCardsForLod(int lodLevel) {
        return switch (lodLevel) {
            case 1 -> CAP_LOD1_NODE;
            case 2 -> CAP_LOD2_NODE;
            default -> 0;
        };
    }

    /**
     * Extracts {@code LOD 1..2} {@link MacroCard16} proxies anchored to {@code resolvedHull}.
     * Returns {@link ExtractionResult#EMPTY} for {@code LOD >= 3} ({@code 100% Stream 0}).
     */
    public static ExtractionResult extract(
            int lodLevel,
            VoxelSectionView snapshot,
            MacroCellAggregator.MacroCellGridSoa resolvedHull,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb) {
        return extract(
                lodLevel,
                snapshot,
                resolvedHull,
                descriptors,
                grassTintArgb,
                foliageTintArgb,
                MacroCard16.DEFAULT_FOCAL_LENGTH_Y_1440P);
    }

    /**
     * Overload allowing explicit focal length {@code focalLengthY} for deterministic physics
     * verification.
     */
    public static ExtractionResult extract(
            int lodLevel,
            VoxelSectionView snapshot,
            MacroCellAggregator.MacroCellGridSoa resolvedHull,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            float focalLengthY) {
        int cap = maxCardsForLod(lodLevel);
        if (cap <= 0 || snapshot == null || resolvedHull == null || descriptors == null) {
            return ExtractionResult.EMPTY;
        }
        int presentMask = resolvedHull.presentProxyMask;
        if (presentMask == 0) {
            return ExtractionResult.EMPTY;
        }
        CardCollector col = THREAD_COLLECTOR.get();
        col.count = 0;
        int[] halo = resolvedHull.haloStates;
        if ((presentMask & MacroCellAggregator.PROXY_P0) != 0) {
            extractP0GlassAndPortals(lodLevel, snapshot, halo, resolvedHull, descriptors, col);
        }
        if ((presentMask & MacroCellAggregator.PROXY_P1) != 0) {
            extractP1FencesBarsAndGrates(
                    lodLevel, snapshot, halo, resolvedHull, descriptors, focalLengthY, col);
            if (lodLevel == 1) {
                extractG1LinearInfrastructure(snapshot, halo, resolvedHull, descriptors, col);
            }
        }
        if ((presentMask & MacroCellAggregator.PROXY_P2) != 0) {
            extractP2BambooSugarcaneAndVines(
                    lodLevel, snapshot, halo, resolvedHull, descriptors, foliageTintArgb, col);
        }
        if (lodLevel == 1 && (presentMask & MacroCellAggregator.PROXY_P3) != 0) {
            extractP3StaggeredFloraRibbons(
                    snapshot, halo, resolvedHull, descriptors, grassTintArgb, col);
        }
        if (col.count == 0) {
            return ExtractionResult.EMPTY;
        }

        // Stitch coplanar cards strictly inside each priority class before enforcing P3 dust cull &
        // node cap.
        int stitched = MacroCard16.stitchCoplanarCards(col.data, col.count);
        col.count = stitched;
        applyP3DustCullOnly(col);
        if (col.count == 0) {
            return ExtractionResult.EMPTY;
        }
        return enforceCapWithPriorityTrim(col, cap);
    }

    private static int stateAt(VoxelSectionView snapshot, int[] halo, int x, int y, int z) {
        if (halo != null) {
            return halo[
                    (y + 1) * VoxelSectionSnapshot.HALO_SLICE
                            + (z + 1) * VoxelSectionSnapshot.HALO_DIM
                            + (x + 1)];
        }
        return snapshot.blockStateId(x, y, z);
    }

    private static void extractP0GlassAndPortals(
            int lodLevel,
            VoxelSectionView snapshot,
            int[] halo,
            MacroCellAggregator.MacroCellGridSoa hull,
            BlockStateDescriptorTable desc,
            CardCollector out) {
        int step = lodLevel == 1 ? 2 : 4;
        for (int y = 0; y < 16; y += step) {
            for (int z = 0; z < 16; z += step) {
                for (int x = 0; x < 16; x += step) {
                    long bounds = findP0SubcellBounds(snapshot, halo, x, y, z, step, desc);
                    if (bounds == 0L) {
                        continue;
                    }
                    int repSid = (int) (bounds >>> 16);
                    int minY = (int) ((bounds >>> 8) & 0xFF);
                    int maxY = (int) (bounds & 0xFF);
                    int spanY = maxY - minY + 1;
                    long flags = desc.flags(repSid);
                    boolean isPortal = BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags);
                    int hIdx = hull.index(x / hull.cellDim, y / hull.cellDim, z / hull.cellDim);
                    boolean mixedNonGlassOverlap = false;
                    if (!isPortal && hull.isSolid(hIdx) && !hull.isGlass(hIdx)) {
                        int hullDropBlocks = (hull.topDrop4(hIdx) * hull.cellDim) >>> 4;
                        mixedNonGlassOverlap = (y + hull.cellDim - hullDropBlocks) > minY;
                    }
                    boolean isThinPane =
                            isPortal
                                    || !BlockStateFlagBit.BLOCKS_MOTION.isSet(flags)
                                    || BlockStateFlagBit.STRUCTURAL_LATTICE.isSet(flags);
                    int matId = desc.lodProxyMaterialId(repSid);
                    if (matId <= 0) {
                        continue;
                    }
                    // Texture already carries glass/portal color; never double-multiply proxyArgb.
                    int tint = 0xFFFFFF;
                    int selfEmit = desc.lightEmission(repSid);
                    int emit1 = isPortal || selfEmit >= 8 ? 1 : 0;

                    for (int d = 0; d < 6; d++) {
                        boolean isHorizontalFace = (d == 2 || d == 3);
                        // Mixed non-glass cells already emit a Stream-0 solid/fluid face at the
                        // same Y;
                        // skip coplanar BIAS_NONE horizontal P0 faces to eliminate top/bottom
                        // Z-fighting
                        // while preserving BIAS_HULL_OUTSET vertical window facades (+1/16 m).
                        if (mixedNonGlassOverlap && isHorizontalFace) {
                            continue;
                        }
                        if (isP0FaceOccluded(
                                snapshot, halo, hull, x, y, minY, maxY, z, step, d, isPortal,
                                desc)) {
                            continue;
                        }
                        // LOD 2 4m interior partition cull: skip interior thin panes flanked on
                        // both opposite sides by air/glass inside a wall cavity.
                        if (lodLevel == 2
                                && isThinPane
                                && !isPortal
                                && isInteriorPartitionAtLod2(snapshot, halo, x, y, z, d, desc)) {
                            continue;
                        }
                        int faceLight =
                                sampleP0FaceLight(
                                        snapshot, halo, x, minY, maxY, z, step, d, desc, selfEmit);
                        int sky = (faceLight >>> 4) & 0xF;
                        int blk = faceLight & 0xF;
                        int oxQ = (x + (d == 0 ? step : 0)) * MacroCard16.UNITS_PER_METER;
                        int oyQ = (d == 2 ? (maxY + 1) : minY) * MacroCard16.UNITS_PER_METER;
                        int ozQ = (z + (d == 4 ? step : 0)) * MacroCard16.UNITS_PER_METER;
                        int spanUQ = step * MacroCard16.UNITS_PER_METER;
                        int spanVQ =
                                (isHorizontalFace ? step : spanY) * MacroCard16.UNITS_PER_METER;
                        int biasMode =
                                isHorizontalFace
                                        ? MacroCard16.BIAS_NONE
                                        : MacroCard16.BIAS_HULL_OUTSET;
                        int w0 = MacroCard16.packW0(oxQ, oyQ, ozQ, d, biasMode);
                        int w1 =
                                MacroCard16.packW1(
                                        spanUQ,
                                        spanVQ,
                                        matId,
                                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                                        isThinPane,
                                        isPortal);
                        int w2 =
                                MacroCard16.packW2(
                                        tint,
                                        0); // P0 survives across LOD 1..2, hands off to Stream 0 at
                        // LOD 3
                        int w3 =
                                MacroCard16.packRuntimeMatHi4(
                                        MacroCard16.packW3(
                                                sky,
                                                blk,
                                                0,
                                                0,
                                                0,
                                                MacroCard16.PRIO_P0_GLASS_PORTAL,
                                                1,
                                                emit1 != 0,
                                                false,
                                                GeneralQuadLayout.ALPHA_CUTOFF_NONE),
                                        matId);
                        out.add(w0, w1, w2, w3);
                    }
                }
            }
        }
    }

    private static void extractP1FencesBarsAndGrates(
            int lodLevel,
            VoxelSectionView snapshot,
            int[] halo,
            MacroCellAggregator.MacroCellGridSoa hull,
            BlockStateDescriptorTable desc,
            float focalLengthY,
            CardCollector out) {
        if (lodLevel > 2) {
            return;
        }
        // Scan XZ connected runs for wooden fences (K3a #fence_lod1, connected runs >= 2 only)
        // and perforated grates / iron bars / chains / scaffolding.
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int sid = stateAt(snapshot, halo, x, y, z);
                    if (sid <= 0) {
                        continue;
                    }
                    long flags = desc.flags(sid);
                    if (DecoRoutingPolicy.isLinearInfrastructure(flags)
                            || DecoArchetype.fromFlags(flags) == DecoArchetype.MICRO_ABSORB
                            || DecoArchetype.fromFlags(flags) == DecoArchetype.SURFACE_COVER) {
                        continue;
                    }
                    boolean isWoodFence = BlockStateFlagBit.WOODEN_FENCE.isSet(flags);
                    boolean isLatticeOrGrate =
                            !isWoodFence
                                    && (BlockStateFlagBit.STRUCTURAL_LATTICE.isSet(flags)
                                            || (BlockStateFlagBit.PERFORATED_SOLID.isSet(flags)
                                                    && !BlockStateFlagBit.FOLIAGE_CANOPY.isSet(
                                                            flags)));
                    int fixtureEmit = desc.lightEmission(sid);
                    boolean isEmissiveFixture =
                            !BlockStateFlagBit.BEACON_EMITTER.isSet(flags)
                                    && !BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags)
                                    && BlockStateFlagBit.EMISSIVE_FIXTURE.isSet(flags)
                                    && fixtureEmit
                                            >= MacroVoxelDownsampler
                                                    .NIGHT_VILLAGE_EMISSION_THRESHOLD;
                    if (!isWoodFence && !isLatticeOrGrate && !isEmissiveFixture) {
                        continue;
                    }
                    if (isBuriedInsideResolvedSolidHull(hull, x, y, z)) {
                        continue;
                    }
                    boolean connX;
                    boolean connZ;
                    if (desc.hasBakedConnectionMask(sid)) {
                        int connMask = desc.connectionMask(sid);
                        connX = (connMask & 0b1100) != 0;
                        connZ = (connMask & 0b0011) != 0;
                    } else {
                        connX =
                                hasNeighborP1(snapshot, halo, x - 1, y, z, isWoodFence, desc)
                                        || hasNeighborP1(
                                                snapshot, halo, x + 1, y, z, isWoodFence, desc);
                        connZ =
                                hasNeighborP1(snapshot, halo, x, y, z - 1, isWoodFence, desc)
                                        || hasNeighborP1(
                                                snapshot, halo, x, y, z + 1, isWoodFence, desc);
                    }
                    if (isWoodFence && !connX && !connZ) {
                        continue; // Connected runs only for wooden fences!
                    }
                    float opRatio =
                            isWoodFence
                                    ? Math.max(0.50f, desc.opaqueRatio(sid))
                                    : Math.clamp(desc.opaqueRatio(sid), 0.20f, 0.48f);
                    float dMax =
                            isEmissiveFixture
                                    ? Math.max(
                                            128.0f,
                                            MacroCard16.computeFenceAntiShimmerDMax(
                                                    focalLengthY, 1.0f, opRatio))
                                    : MacroCard16.computeFenceAntiShimmerDMax(
                                            focalLengthY, 1.0f, opRatio);
                    int dSurv8 = MacroCard16.encodeSurvivalDistMeters(dMax);
                    int matId =
                            desc.sideProxyMaterialId(sid) != 0
                                    ? desc.sideProxyMaterialId(sid)
                                    : desc.lodProxyMaterialId(sid);
                    if (matId <= 0) {
                        continue;
                    }
                    // Texture already carries plank/grate/fixture color; never double-multiply
                    // proxyArgb.
                    int tint = 0xFFFFFF;
                    int packedL = snapshot.packedLight(x, y, z);
                    int sky = (packedL >>> 4) & 0xF;
                    int blk = Math.max(packedL & 0xF, isEmissiveFixture ? fixtureEmit : 0);
                    int orient =
                            isEmissiveFixture
                                    ? MacroCard16.ORIENT_DIAGONAL_A
                                    : (connZ && !connX
                                            ? QuadDirection.EAST.dir()
                                            : QuadDirection.SOUTH.dir());
                    int oxQ =
                            x * MacroCard16.UNITS_PER_METER
                                    + (!isEmissiveFixture && orient == QuadDirection.EAST.dir()
                                            ? 2
                                            : 0);
                    int oyQ = y * MacroCard16.UNITS_PER_METER;
                    int ozQ =
                            z * MacroCard16.UNITS_PER_METER
                                    + (!isEmissiveFixture && orient == QuadDirection.SOUTH.dir()
                                            ? 2
                                            : 0);
                    int w0 = MacroCard16.packW0(oxQ, oyQ, ozQ, orient, MacroCard16.BIAS_NONE);
                    int w1 =
                            MacroCard16.packW1(
                                    MacroCard16.UNITS_PER_METER,
                                    MacroCard16.UNITS_PER_METER,
                                    matId,
                                    GeneralQuadLayout.LAYER_CUTOUT,
                                    true,
                                    false);
                    int w2 = MacroCard16.packW2(tint, dSurv8);
                    // FR-2b hard rule: isGeneralStructuralLattice = false on LOD >= 1!
                    int w3 =
                            MacroCard16.packRuntimeMatHi4(
                                    MacroCard16.packW3(
                                            sky,
                                            blk,
                                            0,
                                            0,
                                            0,
                                            MacroCard16.PRIO_P1_FENCE_GRATE,
                                            0,
                                            isEmissiveFixture,
                                            false,
                                            GeneralQuadLayout.ALPHA_CUTOFF_0_5),
                                    matId);
                    out.add(w0, w1, w2, w3);
                }
            }
        }
    }

    private static void extractG1LinearInfrastructure(
            VoxelSectionView snapshot,
            int[] halo,
            MacroCellAggregator.MacroCellGridSoa hull,
            BlockStateDescriptorTable desc,
            CardCollector out) {
        int dSurv8 = MacroCard16.encodeSurvivalDistMeters(240.0f);
        LinearChainMerger.mergeOpenSkyChains(
                snapshot,
                halo,
                desc,
                (x, y, z, spanX, spanZ, sid, sky4, blk4) -> {
                    if (isBuriedInsideResolvedSolidHull(hull, x, y, z)) {
                        return;
                    }
                    int matId =
                            desc.lodProxyMaterialId(sid) != 0
                                    ? desc.lodProxyMaterialId(sid)
                                    : desc.sideProxyMaterialId(sid);
                    if (matId <= 0) {
                        return;
                    }
                    boolean isRedstone = DecoArchetype.isLinearRedstone(desc.flags(sid));
                    int rawProxy = desc.proxyArgb(sid) & 0x00FFFFFF;
                    int tint = (isRedstone && rawProxy != 0) ? rawProxy : 0xFFFFFF;
                    int oxQ = x * MacroCard16.UNITS_PER_METER;
                    int oyQ = y * MacroCard16.UNITS_PER_METER;
                    int ozQ = z * MacroCard16.UNITS_PER_METER;
                    int w0 =
                            MacroCard16.packW0(
                                    oxQ,
                                    oyQ,
                                    ozQ,
                                    QuadDirection.UP.dir(),
                                    MacroCard16.BIAS_CROP_LIFT);
                    int w1 =
                            MacroCard16.packW1(
                                    spanX * MacroCard16.UNITS_PER_METER,
                                    spanZ * MacroCard16.UNITS_PER_METER,
                                    matId,
                                    GeneralQuadLayout.LAYER_CUTOUT,
                                    false,
                                    true);
                    int w2 = MacroCard16.packW2(tint, dSurv8);
                    int w3 =
                            MacroCard16.packRuntimeMatHi4(
                                    MacroCard16.packW3(
                                            sky4,
                                            blk4,
                                            0,
                                            0,
                                            0,
                                            MacroCard16.PRIO_P1_FENCE_GRATE,
                                            0,
                                            false,
                                            false,
                                            GeneralQuadLayout.ALPHA_CUTOFF_0_5),
                                    matId);
                    out.add(w0, w1, w2, w3);
                });
    }

    private static void extractP2BambooSugarcaneAndVines(
            int lodLevel,
            VoxelSectionView snapshot,
            int[] halo,
            MacroCellAggregator.MacroCellGridSoa hull,
            BlockStateDescriptorTable desc,
            int foliageTintArgb,
            CardCollector out) {
        int dSurv8 = MacroCard16.encodeSurvivalDistMeters(P2_SURVIVAL_METERS);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int y = 0;
                while (y < 16) {
                    int sid = stateAt(snapshot, halo, x, y, z);
                    if (sid <= 0) {
                        y++;
                        continue;
                    }
                    long flags = desc.flags(sid);
                    boolean isStalk = BlockStateFlagBit.VERTICAL_COLUMN.isSet(flags);
                    boolean isVine =
                            !isStalk
                                    && BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)
                                    && BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(flags);
                    if (!isStalk && !isVine) {
                        y++;
                        continue;
                    }
                    int runStart = y;
                    while (y < 16) {
                        int s2 = stateAt(snapshot, halo, x, y, z);
                        if (s2 <= 0) {
                            break;
                        }
                        long f2 = desc.flags(s2);
                        boolean match =
                                isStalk
                                        ? BlockStateFlagBit.VERTICAL_COLUMN.isSet(f2)
                                        : (BlockStateFlagBit.FOLIAGE_CANOPY.isSet(f2)
                                                && BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(
                                                        f2));
                        if (!match) {
                            break;
                        }
                        y++;
                    }
                    int runH = y - runStart;
                    // FR-2b: tall bamboo (H >= 4 m) persists into LOD 2; shorter stalks/vines emit
                    // at LOD 1.
                    if (lodLevel == 2 && (!isStalk || runH < 4)) {
                        continue;
                    }
                    if (isBuriedInsideResolvedSolidHull(hull, x, runStart, z)) {
                        continue;
                    }
                    int matId =
                            desc.sideProxyMaterialId(sid) != 0
                                    ? desc.sideProxyMaterialId(sid)
                                    : desc.lodProxyMaterialId(sid);
                    if (matId <= 0) {
                        continue;
                    }
                    // Multiply only biome foliage tint for tinted stalks/vines; untinted sprites
                    // stay 0xFFFFFF.
                    int tint =
                            BlockStateFlagBit.BIOME_TINTED.isSet(flags)
                                    ? (foliageTintArgb & 0x00FFFFFF)
                                    : 0xFFFFFF;
                    if (tint == 0) {
                        tint = 0xFFFFFF;
                    }
                    int sky =
                            (snapshot.packedLight(x, Math.min(15, runStart + runH - 1), z) >>> 4)
                                    & 0xF;
                    int blk = snapshot.packedLight(x, runStart, z) & 0xF;
                    int orient =
                            isVine
                                    ? resolveVineOutwardOrient(hull, x, runStart, z)
                                    : MacroCard16.ORIENT_DIAGONAL_A;
                    int biasMode = isVine ? MacroCard16.BIAS_HULL_OUTSET : MacroCard16.BIAS_NONE;
                    int oxQ = x * MacroCard16.UNITS_PER_METER;
                    int oyQ = runStart * MacroCard16.UNITS_PER_METER;
                    int ozQ = z * MacroCard16.UNITS_PER_METER;
                    int w0 = MacroCard16.packW0(oxQ, oyQ, ozQ, orient, biasMode);
                    int w1 =
                            MacroCard16.packW1(
                                    MacroCard16.UNITS_PER_METER,
                                    runH * MacroCard16.UNITS_PER_METER,
                                    matId,
                                    GeneralQuadLayout.LAYER_CUTOUT,
                                    true,
                                    true);
                    int w2 = MacroCard16.packW2(tint, dSurv8);
                    int w3 =
                            MacroCard16.packRuntimeMatHi4(
                                    MacroCard16.packW3(
                                            sky,
                                            blk,
                                            0,
                                            0,
                                            0,
                                            MacroCard16.PRIO_P2_BAMBOO_VINE,
                                            0,
                                            false,
                                            false,
                                            GeneralQuadLayout.ALPHA_CUTOFF_0_5),
                                    matId);
                    out.add(w0, w1, w2, w3);
                }
            }
        }
    }

    private static void extractP3StaggeredFloraRibbons(
            VoxelSectionView snapshot,
            int[] halo,
            MacroCellAggregator.MacroCellGridSoa hull,
            BlockStateDescriptorTable desc,
            int grassTintArgb,
            CardCollector out) {
        int oddDSurv8 = MacroCard16.encodeSurvivalDistMeters(P3_ODD_SURVIVAL_METERS);
        int evenDSurv8 = MacroCard16.encodeSurvivalDistMeters(P3_EVEN_SURVIVAL_METERS);
        int dim = hull.cellsPerAxis; // 8 for LOD 1 (2 m cells)
        int cellDim = hull.cellDim; // 2 for LOD 1
        for (int mz = 0; mz < dim; mz++) {
            for (int mx = 0; mx < dim; mx++) {
                boolean evenPitch = ((mx & 1) == 0) && ((mz & 1) == 0);
                int dSurv8 = evenPitch ? evenDSurv8 : oddDSurv8;
                int bx = mx * cellDim;
                int bz = mz * cellDim;
                // Also inspect y = 0 (e.g., Y = 64 plains resting on Y = 63 ground in section
                // below).
                emitFloraCrossesAtLevel(
                        snapshot, halo, bx, 0, bz, cellDim, desc, grassTintArgb, dSurv8, true, out);
                for (int my = 0; my < dim; my++) {
                    int idx = hull.index(mx, my, mz);
                    if (!hull.isSolid(idx) || hull.isFluid(idx) || hull.isCanopy(idx)) {
                        continue;
                    }
                    int drop = (hull.topDrop4(idx) * cellDim) >>> 4;
                    int hullTopBlockY = my * cellDim + Math.max(0, cellDim - 1 - drop);
                    int floraY = hullTopBlockY + 1;
                    if (floraY >= 16) {
                        continue;
                    }
                    emitFloraCrossesAtLevel(
                            snapshot,
                            halo,
                            bx,
                            floraY,
                            bz,
                            cellDim,
                            desc,
                            grassTintArgb,
                            dSurv8,
                            false,
                            out);
                }
            }
        }
    }

    private static void emitFloraCrossesAtLevel(
            VoxelSectionView snapshot,
            int[] halo,
            int bx,
            int floraY,
            int bz,
            int cellDim,
            BlockStateDescriptorTable desc,
            int grassTintArgb,
            int dSurv8,
            boolean requireSolidBelow,
            CardCollector out) {
        int found = 0;
        int firstDx = 0, firstDz = 0, firstSid = 0;
        int secondDx = 0, secondDz = 0, secondSid = 0;
        for (int dz = 0; dz < cellDim; dz++) {
            for (int dx = 0; dx < cellDim; dx++) {
                int fx = bx + dx;
                int fz = bz + dz;
                int sid = stateAt(snapshot, halo, fx, floraY, fz);
                if (sid <= 0) {
                    continue;
                }
                long f = desc.flags(sid);
                if (!DecoRoutingPolicy.allowsP3Flora(f)) {
                    continue;
                }
                boolean isDoubleUpper = BlockStateFlagBit.DOUBLE_PLANT_UPPER.isSet(f);
                if (isDoubleUpper) {
                    // Upper half is emitted alongside its lower half within the same section; ONLY
                    // emit
                    // a standalone upper half at section floor y = 0 when its lower half sits at y
                    // = 15 below.
                    if (floraY != 0) {
                        continue;
                    }
                    int belowSid = stateAt(snapshot, halo, fx, -1, fz);
                    if (belowSid <= 0) {
                        continue;
                    }
                    long bf = desc.flags(belowSid);
                    if (!DecoRoutingPolicy.allowsP3Flora(bf)
                            || BlockStateFlagBit.DOUBLE_PLANT_UPPER.isSet(bf)) {
                        continue;
                    }
                } else if (requireSolidBelow) {
                    int belowSid = stateAt(snapshot, halo, fx, floraY - 1, fz);
                    if (belowSid <= 0) {
                        continue;
                    }
                    long bf = desc.flags(belowSid);
                    boolean solidFloor =
                            BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(bf)
                                    || BlockStateFlagBit.BLOCKS_MOTION.isSet(bf)
                                    || BlockStateFlagBit.SOIL_SUPPORT.isSet(bf);
                    if (!solidFloor || BlockStateFlagBit.FLUID.isSet(bf)) {
                        continue;
                    }
                }
                found++;
                if (found == 1) {
                    firstDx = dx;
                    firstDz = dz;
                    firstSid = sid;
                } else if (found == 3) {
                    // Dense 2x2 patch (>= 3 plants): emit a second representative cross so meadows
                    // stay lush.
                    secondDx = dx;
                    secondDz = dz;
                    secondSid = sid;
                }
            }
        }
        if (found >= 1) {
            emitSingleFloraCrossPlant(
                    snapshot,
                    halo,
                    bx + firstDx,
                    floraY,
                    bz + firstDz,
                    firstSid,
                    desc,
                    grassTintArgb,
                    dSurv8,
                    out);
        }
        if (found >= 3) {
            emitSingleFloraCrossPlant(
                    snapshot,
                    halo,
                    bx + secondDx,
                    floraY,
                    bz + secondDz,
                    secondSid,
                    desc,
                    grassTintArgb,
                    dSurv8,
                    out);
        }
    }

    private static void emitSingleFloraCrossPlant(
            VoxelSectionView snapshot,
            int[] halo,
            int fx,
            int floraY,
            int fz,
            int lowerSid,
            BlockStateDescriptorTable desc,
            int grassTintArgb,
            int dSurv8,
            CardCollector out) {
        emitCrossCardPair(snapshot, fx, floraY, fz, lowerSid, desc, grassTintArgb, dSurv8, out);
        if (BlockStateFlagBit.DOUBLE_PLANT_UPPER.isSet(desc.flags(lowerSid))) {
            return; // Standalone cross-boundary upper half at y = 0 already emitted.
        }
        // Preserve full 2-block Y height for tall_grass / large_fern / double flowers using the
        // real upper sprite.
        if (floraY + 1 < 16) {
            int upperSid = stateAt(snapshot, halo, fx, floraY + 1, fz);
            if (upperSid > 0) {
                long uf = desc.flags(upperSid);
                if (BlockStateFlagBit.DOUBLE_PLANT_UPPER.isSet(uf)
                        || (DecoRoutingPolicy.allowsP3Flora(uf)
                                && BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(uf))) {
                    emitCrossCardPair(
                            snapshot,
                            fx,
                            floraY + 1,
                            fz,
                            upperSid,
                            desc,
                            grassTintArgb,
                            dSurv8,
                            out);
                }
            }
        }
    }

    private static void emitCrossCardPair(
            VoxelSectionView snapshot,
            int fx,
            int fy,
            int fz,
            int sid,
            BlockStateDescriptorTable desc,
            int grassTintArgb,
            int dSurv8,
            CardCollector out) {
        long flags = desc.flags(sid);
        int matId = desc.lodProxyMaterialId(sid);
        if (matId <= 0) {
            return;
        }
        // Pure biome tint (or 0xFFFFFF for untinted flowers/crops) — never double-multiply
        // proxyArgb!
        int tint =
                BlockStateFlagBit.BIOME_TINTED.isSet(flags)
                        ? (grassTintArgb & 0x00FFFFFF)
                        : 0xFFFFFF;
        if (tint == 0) {
            tint = 0xFFFFFF;
        }
        int packedL = snapshot.packedLight(fx, fy, fz);
        int sky = (packedL >>> 4) & 0xF;
        int blk = packedL & 0xF;
        int oxQ = fx * MacroCard16.UNITS_PER_METER;
        int oyQ = fy * MacroCard16.UNITS_PER_METER;
        int ozQ = fz * MacroCard16.UNITS_PER_METER;
        int spanQ = MacroCard16.UNITS_PER_METER; // Authentic 1.0 m x 1.0 m cross per block!
        int w1 =
                MacroCard16.packW1(spanQ, spanQ, matId, GeneralQuadLayout.LAYER_CUTOUT, true, true);
        int w2 = MacroCard16.packW2(tint, dSurv8);
        int w3 =
                MacroCard16.packRuntimeMatHi4(
                        MacroCard16.packW3(
                                sky,
                                blk,
                                0,
                                0,
                                0,
                                MacroCard16.PRIO_P3_CROP_FLORA,
                                0,
                                false,
                                false,
                                GeneralQuadLayout.ALPHA_CUTOFF_0_5),
                        matId);
        // Diagonal A: (fx, fy, fz) -> (fx+1, fy+1, fz+1)
        out.add(
                MacroCard16.packW0(
                        oxQ, oyQ, ozQ, MacroCard16.ORIENT_DIAGONAL_A, MacroCard16.BIAS_CROP_LIFT),
                w1,
                w2,
                w3);
        // Diagonal B: (fx, fy, fz+1) -> (fx+1, fy+1, fz) — crosses Diagonal A at exact block
        // center!
        out.add(
                MacroCard16.packW0(
                        oxQ,
                        oyQ,
                        ozQ + spanQ,
                        MacroCard16.ORIENT_DIAGONAL_B,
                        MacroCard16.BIAS_CROP_LIFT),
                w1,
                w2,
                w3);
    }

    private static void applyP3DustCullOnly(CardCollector col) {
        int p3Count = 0;
        for (int i = 0; i < col.count; i++) {
            if (MacroCard16.unpackPrio2(col.data[i * MacroCard16.INT_STRIDE + 3])
                    == MacroCard16.PRIO_P3_CROP_FLORA) {
                p3Count++;
            }
        }
        if (p3Count == 0 || p3Count >= P3_DUST_CULL_MIN_CARDS) {
            return;
        }
        int out = 0;
        for (int i = 0; i < col.count; i++) {
            int base = i * MacroCard16.INT_STRIDE;
            if (MacroCard16.unpackPrio2(col.data[base + 3]) == MacroCard16.PRIO_P3_CROP_FLORA) {
                continue; // Dust cull applies strictly to P3 (< P3_DUST_CULL_MIN_CARDS cards);
                // P0/P1/P2 are preserved!
            }
            if (out != i) {
                System.arraycopy(
                        col.data,
                        base,
                        col.data,
                        out * MacroCard16.INT_STRIDE,
                        MacroCard16.INT_STRIDE);
            }
            out++;
        }
        col.count = out;
    }

    private static ExtractionResult enforceCapWithPriorityTrim(CardCollector col, int cap) {
        int[] byPrioCount = new int[4];
        for (int i = 0; i < col.count; i++) {
            byPrioCount[MacroCard16.unpackPrio2(col.data[i * MacroCard16.INT_STRIDE + 3])]++;
        }
        int total = col.count;
        int trimmed = 0;
        int p0Fallback = 0;
        int[] keepLimit = Arrays.copyOf(byPrioCount, 4);
        if (total > cap) {
            int excess = total - cap;
            for (int prio = 3; prio >= 0 && excess > 0; prio--) {
                int drop = Math.min(keepLimit[prio], excess);
                keepLimit[prio] -= drop;
                excess -= drop;
                trimmed += drop;
                if (prio == MacroCard16.PRIO_P0_GLASS_PORTAL) {
                    p0Fallback += drop;
                }
            }
        }
        int[] keptSoFar = new int[4];
        int[] out = new int[Math.min(total, cap) * MacroCard16.INT_STRIDE];
        int outIdx = 0;
        for (int prio = 0; prio < 4; prio++) {
            if (keepLimit[prio] <= 0) {
                continue;
            }
            if (prio == MacroCard16.PRIO_P3_CROP_FLORA && keepLimit[prio] < byPrioCount[prio]) {
                int added =
                        MacroCard16.selectStratifiedP3Cards(
                                col.data, col.count, keepLimit[prio], 0, out, outIdx);
                outIdx += added;
                keptSoFar[prio] += added;
                continue;
            }
            for (int i = 0; i < col.count && keptSoFar[prio] < keepLimit[prio]; i++) {
                int base = i * MacroCard16.INT_STRIDE;
                if (MacroCard16.unpackPrio2(col.data[base + 3]) == prio) {
                    System.arraycopy(
                            col.data,
                            base,
                            out,
                            outIdx * MacroCard16.INT_STRIDE,
                            MacroCard16.INT_STRIDE);
                    outIdx++;
                    keptSoFar[prio]++;
                }
            }
        }
        int p0Kept = MacroCard16.sortCardsBySurvivalAndPrio(out, outIdx);
        return new ExtractionResult(
                out, outIdx, p0Kept, keptSoFar[1], keptSoFar[2], keptSoFar[3], trimmed, p0Fallback);
    }

    private static int sampleP0FaceLight(
            VoxelSectionView snapshot,
            int[] halo,
            int x,
            int minY,
            int maxY,
            int z,
            int step,
            int dir,
            BlockStateDescriptorTable desc,
            int selfEmit) {
        int x0 = dir == 0 ? Math.min(16, x + step) : (dir == 1 ? Math.max(-1, x - 1) : x);
        int x1 = (dir == 0 || dir == 1) ? x0 : x + step - 1;
        int y0 = dir == 2 ? Math.min(16, maxY + 1) : (dir == 3 ? Math.max(-1, minY - 1) : minY);
        int y1 = (dir == 2 || dir == 3) ? y0 : maxY;
        int z0 = dir == 4 ? Math.min(16, z + step) : (dir == 5 ? Math.max(-1, z - 1) : z);
        int z1 = (dir == 4 || dir == 5) ? z0 : z + step - 1;
        boolean outsideUnloaded =
                ((dir == 0 && x0 > 15)
                                || (dir == 1 && x0 < 0)
                                || (dir == 4 && z0 > 15)
                                || (dir == 5 && z0 < 0))
                        && (snapshot.residentCardinalMask() & (1 << dir)) == 0;
        int sampled =
                outsideUnloaded
                        ? -1
                        : sampleNonOpaqueSliceLight(snapshot, halo, x0, x1, y0, y1, z0, z1, desc);
        if (sampled < 0) {
            sampled =
                    sampleNonOpaqueSliceLight(
                            snapshot, halo, x, x + step - 1, minY, maxY, z, z + step - 1, desc);
        }
        int packed = sampled >= 0 ? sampled : snapshot.packedLight(x, maxY, z);
        int sky = (packed >>> 4) & 0xF;
        int blk = Math.max(packed & 0xF, selfEmit);
        return (sky << 4) | blk;
    }

    private static int sampleNonOpaqueSliceLight(
            VoxelSectionView snapshot,
            int[] halo,
            int x0,
            int x1,
            int y0,
            int y1,
            int z0,
            int z1,
            BlockStateDescriptorTable desc) {
        int sSum = 0;
        int bSum = 0;
        int bMax = 0;
        int count = 0;
        for (int ly = y0; ly <= y1; ly++) {
            for (int lz = z0; lz <= z1; lz++) {
                for (int lx = x0; lx <= x1; lx++) {
                    int sid = stateAt(snapshot, halo, lx, ly, lz);
                    if (sid > 0 && BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(desc.flags(sid))) {
                        continue;
                    }
                    int packedL = snapshot.packedLight(lx, ly, lz);
                    sSum += (packedL >>> 4) & 0xF;
                    int blk = packedL & 0xF;
                    bSum += blk;
                    if (blk > bMax) {
                        bMax = blk;
                    }
                    count++;
                }
            }
        }
        if (count == 0) {
            return -1;
        }
        int sL = Math.clamp((sSum + (count >> 1)) / count, 0, 15);
        int bAvg = Math.clamp((bSum + (count >> 1)) / count, 0, 15);
        int bL = bMax > 2 ? Math.max(bAvg, bMax - 1) : bAvg;
        return (sL << 4) | bL;
    }

    private static boolean isP0State(long flags) {
        return BlockStateFlagBit.GLASS_SHELL.isSet(flags)
                || BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags);
    }

    private static boolean isMatchingP0OrOpaque(
            int sid, boolean isPortal, BlockStateDescriptorTable desc) {
        if (sid <= 0) {
            return false;
        }
        long f = desc.flags(sid);
        return BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(f)
                || (isPortal
                        ? BlockStateFlagBit.PORTAL_EMISSIVE.isSet(f)
                        : BlockStateFlagBit.GLASS_SHELL.isSet(f));
    }

    private static long findP0SubcellBounds(
            VoxelSectionView snapshot,
            int[] halo,
            int bx,
            int by,
            int bz,
            int step,
            BlockStateDescriptorTable desc) {
        int repSid = 0;
        int minY = 16;
        int maxY = -1;
        for (int dy = 0; dy < step; dy++) {
            int py = by + dy;
            for (int dz = 0; dz < step; dz++) {
                for (int dx = 0; dx < step; dx++) {
                    int sid = stateAt(snapshot, halo, bx + dx, py, bz + dz);
                    if (sid > 0 && isP0State(desc.flags(sid))) {
                        if (repSid == 0) {
                            repSid = sid;
                        }
                        if (py < minY) {
                            minY = py;
                        }
                        if (py > maxY) {
                            maxY = py;
                        }
                    }
                }
            }
        }
        return repSid == 0
                ? 0L
                : ((((long) repSid) << 16) | ((minY & 0xFFL) << 8) | (maxY & 0xFFL));
    }

    private static int findRepresentativeP0State(
            VoxelSectionView snapshot,
            int[] halo,
            int bx,
            int by,
            int bz,
            int step,
            BlockStateDescriptorTable desc) {
        return (int) (findP0SubcellBounds(snapshot, halo, bx, by, bz, step, desc) >>> 16);
    }

    private static boolean hasMatchingP0InRange(
            VoxelSectionView snapshot,
            int[] halo,
            int bx,
            int minY,
            int maxY,
            int bz,
            int step,
            boolean isPortal,
            BlockStateDescriptorTable desc) {
        for (int py = minY; py <= maxY; py++) {
            for (int dz = 0; dz < step; dz++) {
                for (int dx = 0; dx < step; dx++) {
                    int sid = stateAt(snapshot, halo, bx + dx, py, bz + dz);
                    if (sid > 0) {
                        long f = desc.flags(sid);
                        if (isPortal
                                ? BlockStateFlagBit.PORTAL_EMISSIVE.isSet(f)
                                : BlockStateFlagBit.GLASS_SHELL.isSet(f)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean isP0FaceOccluded(
            VoxelSectionView snapshot,
            int[] halo,
            MacroCellAggregator.MacroCellGridSoa hull,
            int x,
            int cellY,
            int minY,
            int maxY,
            int z,
            int step,
            int dir,
            boolean isPortal,
            BlockStateDescriptorTable desc) {
        if (dir == 2 || dir == 3) {
            return isVerticalP0FaceOccluded(
                    snapshot,
                    halo,
                    x,
                    dir == 2 ? maxY : minY,
                    dir == 2 ? (maxY + 1) : (minY - 1),
                    z,
                    step,
                    isPortal,
                    desc);
        }
        int nx = x + DIR_DX[dir] * step;
        int nz = z + DIR_DZ[dir] * step;
        if (nx < 0 || nx >= 16 || nz < 0 || nz >= 16) {
            if (!isPortal && (snapshot.residentCardinalMask() & (1 << dir)) == 0) {
                return true;
            }
            return isHorizontalSlabOccluded(
                    snapshot, halo, x, z, minY, maxY, step, dir, true, isPortal, desc);
        }
        if (hasMatchingP0InRange(snapshot, halo, nx, minY, maxY, nz, step, isPortal, desc)) {
            return true;
        }
        if (isHorizontalSlabOccluded(
                snapshot, halo, nx, nz, minY, maxY, step, dir, false, isPortal, desc)) {
            return true;
        }
        if (minY == cellY && maxY == cellY + step - 1) {
            int nIdx = hull.index(nx / hull.cellDim, cellY / hull.cellDim, nz / hull.cellDim);
            return hull.isSolid(nIdx)
                    && !hull.isGlass(nIdx)
                    && !hull.isFluid(nIdx)
                    && hull.opacity[nIdx] >= 0.99f;
        }
        return false;
    }

    private static boolean isVerticalP0FaceOccluded(
            VoxelSectionView snapshot,
            int[] halo,
            int x,
            int selfY,
            int nbY,
            int z,
            int step,
            boolean isPortal,
            BlockStateDescriptorTable desc) {
        for (int dz = 0; dz < step; dz++) {
            for (int dx = 0; dx < step; dx++) {
                int selfSid = stateAt(snapshot, halo, x + dx, selfY, z + dz);
                if (selfSid <= 0 || !isP0State(desc.flags(selfSid))) {
                    continue;
                }
                int nbSid = stateAt(snapshot, halo, x + dx, nbY, z + dz);
                if (!isMatchingP0OrOpaque(nbSid, isPortal, desc)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isHorizontalSlabOccluded(
            VoxelSectionView snapshot,
            int[] halo,
            int bx,
            int bz,
            int minY,
            int maxY,
            int step,
            int dir,
            boolean outerBorder,
            boolean isPortal,
            BlockStateDescriptorTable desc) {
        int faceX = outerBorder ? (dir == 0 ? 16 : -1) : (dir == 0 ? bx : (bx + step - 1));
        int faceZ = outerBorder ? (dir == 4 ? 16 : -1) : (dir == 4 ? bz : (bz + step - 1));
        boolean xAxis = (dir == 0 || dir == 1);
        for (int py = minY; py <= maxY; py++) {
            for (int t = 0; t < step; t++) {
                int sx = xAxis ? faceX : (bx + t);
                int sz = xAxis ? (bz + t) : faceZ;
                int nbSid = stateAt(snapshot, halo, sx, py, sz);
                if (!isMatchingP0OrOpaque(nbSid, isPortal, desc)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isInteriorPartitionAtLod2(
            VoxelSectionView snapshot,
            int[] halo,
            int x,
            int y,
            int z,
            int dir,
            BlockStateDescriptorTable desc) {
        int ox = x - DIR_DX[dir] * 4;
        int oy = y - DIR_DY[dir] * 4;
        int oz = z - DIR_DZ[dir] * 4;
        int fx = x + DIR_DX[dir] * 4;
        int fy = y + DIR_DY[dir] * 4;
        int fz = z + DIR_DZ[dir] * 4;
        if (ox < 0 || oy < 0 || oz < 0 || fx >= 16 || fy >= 16 || fz >= 16 || ox >= 16 || oy >= 16
                || oz >= 16 || fx < 0 || fy < 0 || fz < 0) {
            return false;
        }
        int back = findRepresentativeP0State(snapshot, halo, ox, oy, oz, 4, desc);
        int front = findRepresentativeP0State(snapshot, halo, fx, fy, fz, 4, desc);
        return back > 0 && front > 0;
    }

    private static boolean isBuriedInsideResolvedSolidHull(
            MacroCellAggregator.MacroCellGridSoa hull, int x, int y, int z) {
        int mx = Math.clamp(x / hull.cellDim, 0, hull.cellsPerAxis - 1);
        int my = Math.clamp(y / hull.cellDim, 0, hull.cellsPerAxis - 1);
        int mz = Math.clamp(z / hull.cellDim, 0, hull.cellsPerAxis - 1);
        int idx = hull.index(mx, my, mz);
        if (!hull.isSolid(idx)
                || !hull.isTerrainSolid(idx)
                || hull.isGlass(idx)
                || hull.opacity[idx] < 0.99f) {
            return false;
        }
        int drop = (hull.topDrop4(idx) * hull.cellDim) >>> 4;
        int cellTopY = my * hull.cellDim + Math.max(0, hull.cellDim - 1 - drop);
        return y <= cellTopY;
    }

    private static boolean hasNeighborP1(
            VoxelSectionView snapshot,
            int[] halo,
            int x,
            int y,
            int z,
            boolean woodFenceOnly,
            BlockStateDescriptorTable desc) {
        if (x < -1 || y < -1 || z < -1 || x > 16 || y > 16 || z > 16) {
            return false;
        }
        int sid = stateAt(snapshot, halo, x, y, z);
        if (sid <= 0) {
            return false;
        }
        long f = desc.flags(sid);
        return woodFenceOnly
                ? BlockStateFlagBit.WOODEN_FENCE.isSet(f)
                : (BlockStateFlagBit.STRUCTURAL_LATTICE.isSet(f)
                        || BlockStateFlagBit.PERFORATED_SOLID.isSet(f));
    }

    private static int resolveVineOutwardOrient(
            MacroCellAggregator.MacroCellGridSoa hull, int x, int y, int z) {
        int dim = hull.cellsPerAxis;
        int mx = Math.clamp(x / hull.cellDim, 0, dim - 1);
        int my = Math.clamp(y / hull.cellDim, 0, dim - 1);
        int mz = Math.clamp(z / hull.cellDim, 0, dim - 1);
        if (mx > 0 && hull.isSolid(hull.index(mx - 1, my, mz))) return QuadDirection.EAST.dir();
        if (mx + 1 < dim && hull.isSolid(hull.index(mx + 1, my, mz)))
            return QuadDirection.WEST.dir();
        if (mz > 0 && hull.isSolid(hull.index(mx, my, mz - 1))) return QuadDirection.SOUTH.dir();
        return QuadDirection.NORTH.dir();
    }

    private static final class CardCollector {
        int[] data;
        int count;

        CardCollector(int initialCards) {
            this.data = new int[initialCards * MacroCard16.INT_STRIDE];
        }

        void add(int w0, int w1, int w2, int w3) {
            int need = (count + 1) * MacroCard16.INT_STRIDE;
            if (need > data.length) {
                data = Arrays.copyOf(data, data.length * 2);
            }
            int base = count * MacroCard16.INT_STRIDE;
            data[base] = w0;
            data[base + 1] = w1;
            data[base + 2] = w2;
            data[base + 3] = w3;
            count++;
        }
    }
}
