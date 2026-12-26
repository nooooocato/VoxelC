package dev.voxelc.lod;

import dev.voxelc.lod.VclodV5Codec.PageNodeEntry;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;

/**
 * Pure stateless Single-Source-of-Truth policy preventing rotated-pillar / tree-trunk cross-section
 * end-cap textures ({@code *_log_top}) from leaking onto macro-scale ({@code L1 2 m .. L4 16 m})
 * horizontal sides, {@code L2..L4} whole cubes, or {@link VclodOctantHydrator} fallback materials.
 */
final class MacroPillarMaterialPolicy {

    private static final int MAX_CANDIDATE_BUCKETS = 8;

    private MacroPillarMaterialPolicy() {}

    /**
     * Returns {@code true} iff {@code dir} is one of the two horizontal cross-section end-cap faces
     * of a horizontal rotated pillar ({@code axis=x} or {@code axis=z} logs/stems/basalt/pillars),
     * whose {@code UP == DOWN == bark} and symmetric opposite sides isolate pillars with zero false
     * positives on directional front-facing blocks (furnaces, dispensers, observers).
     */
    static boolean isHorizontalPillarEndCapFace(
            BlockStateDescriptorTable descriptors, int sid, long flags, int dir) {
        if (dir == 2
                || dir == 3
                || !BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                || BlockStateFlagBit.VERTICAL_LOG.isSet(flags)
                || BlockStateFlagBit.FLUID.isSet(flags)
                || BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)
                || BlockStateFlagBit.GLASS_SHELL.isSet(flags)) {
            return false;
        }
        int up = descriptors.faceMat(sid, 2);
        if (up == 0 || descriptors.faceMat(sid, 3) != up) {
            return false;
        }
        int east = descriptors.faceMat(sid, 0);
        int west = descriptors.faceMat(sid, 1);
        int south = descriptors.faceMat(sid, 4);
        int north = descriptors.faceMat(sid, 5);
        if (east != west || south != north || east == south) {
            return false;
        }
        boolean isAxisX = south == up && east != up;
        boolean isAxisZ = east == up && south != up;
        return (isAxisX && (dir == 0 || dir == 1)) || (isAxisZ && (dir == 4 || dir == 5));
    }

    /**
     * Returns {@code true} iff {@code dir} is a vertical tree-trunk end-cap face ({@code DOWN} at
     * {@code cellDim >= 2} or {@code UP} at {@code lodLevel >= 2}) that should map to bark ({@code
     * dir=0}) so {@code *_log_top} never poisons {@code DOWN} substrates or inflates into {@code
     * 4..16 m} rings.
     */
    static boolean isVerticalLogEndCapFace(
            BlockStateDescriptorTable descriptors,
            int sid,
            long flags,
            int dir,
            int lodLevel,
            int cellDim) {
        if (!BlockStateFlagBit.VERTICAL_LOG.isSet(flags)
                || !BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)) {
            return false;
        }
        boolean targetFace = (dir == 3 && cellDim >= 2) || (dir == 2 && lodLevel >= 2);
        if (!targetFace) {
            return false;
        }
        int bark = descriptors.faceMat(sid, 0);
        return bark > 0 && bark != descriptors.faceMat(sid, dir);
    }

    /**
     * Resolves the effective material for face {@code dir} elected from child octant {@code bestCi}
     * during {@code 2×2×2} rollup, normalizing horizontal pillar end-caps ({@code parentCellDim >=
     * 2}) and vertical log/pillar caps ({@code DOWN} at {@code >= 2}, {@code UP} at {@code >= 4})
     * to bark even when neighboring octants in {@code idx8} are leaves, dirt, or air.
     */
    static int resolveRolledFaceMat(
            MacroCellAggregator.MacroCellGridSoa src,
            int[] idx8,
            int bestCi,
            int dir,
            int parentCellDim) {
        int rawMat = src.faceMat(bestCi, dir);
        if (rawMat <= 0 || parentCellDim < 2) {
            return rawMat;
        }
        if (dir != 2 && dir != 3) {
            int horizBark = resolveHorizontalPillarBarkOnCell(src, bestCi, dir, rawMat);
            return horizBark > 0 ? horizBark : rawMat;
        }
        if ((dir == 3 && parentCellDim >= 2) || (dir == 2 && parentCellDim >= 4)) {
            int vertBark = resolveVerticalPillarBarkOnCell(src, idx8, bestCi, dir, rawMat);
            return vertBark > 0 ? vertBark : rawMat;
        }
        return rawMat;
    }

    /**
     * Returns {@code true} iff {@link #resolveRolledFaceMat} replaced {@code dir} with an untinted
     * bark face.
     */
    static boolean resolveRolledFaceTinted(
            MacroCellAggregator.MacroCellGridSoa src,
            int[] idx8,
            int bestCi,
            int dir,
            int parentCellDim) {
        int rawMat = src.faceMat(bestCi, dir);
        int resolved = resolveRolledFaceMat(src, idx8, bestCi, dir, parentCellDim);
        if (resolved == rawMat) {
            return src.isFaceTinted(bestCi, dir);
        }
        return (dir != 2 && dir != 3) && src.isFaceTinted(bestCi, 2);
    }

    /**
     * Post-election macro-scale pillar normalization on rolled cell {@code out[dstIdx]}: guards
     * both horizontal rotated pillars ({@code parentCellDim >= 2}) and vertical logs/pillars
     * ({@code DOWN} at {@code >= 2}, {@code UP} at {@code >= 4}).
     */
    static void normalizePillarFacesAtMacroScale(
            MacroCellAggregator.MacroCellGridSoa out, int dstIdx, int parentCellDim) {
        if (parentCellDim < 2 || out.isFluid(dstIdx) || out.isGlass(dstIdx)) {
            return;
        }
        int up = out.faceMat(dstIdx, 2);
        int down = out.faceMat(dstIdx, 3);
        int east = out.faceMat(dstIdx, 0);
        int west = out.faceMat(dstIdx, 1);
        int south = out.faceMat(dstIdx, 4);
        int north = out.faceMat(dstIdx, 5);
        if (!out.isVerticalLog(dstIdx)
                && up > 0
                && down == up
                && !out.isFaceTinted(dstIdx, 2)
                && !out.isFaceTinted(dstIdx, 3)
                && east == west
                && south == north
                && east != south) {
            if (south == up && east != up && !out.isFaceTinted(dstIdx, 0)) {
                out.setFaceMat(dstIdx, 0, up);
                out.setFaceMat(dstIdx, 1, up);
                out.setFaceTinted(dstIdx, 0, false);
                out.setFaceTinted(dstIdx, 1, false);
                return;
            }
            if (east == up && south != up && !out.isFaceTinted(dstIdx, 4)) {
                out.setFaceMat(dstIdx, 4, up);
                out.setFaceMat(dstIdx, 5, up);
                out.setFaceTinted(dstIdx, 4, false);
                out.setFaceTinted(dstIdx, 5, false);
                return;
            }
        }
        boolean verticalPillar =
                out.isVerticalLog(dstIdx)
                        || (!out.isStructure(dstIdx)
                                && up > 0
                                && down == up
                                && !out.isFaceTinted(dstIdx, 2)
                                && !out.isFaceTinted(dstIdx, 3)
                                && east > 0
                                && east == west
                                && south == north
                                && east == south
                                && east != up
                                && !out.isFaceTinted(dstIdx, 0));
        if (!verticalPillar) {
            return;
        }
        int barkMat = findUntintedSideMatOnCell(out, dstIdx, 0);
        if (barkMat <= 0) {
            return;
        }
        if (down > 0 && down != barkMat && !out.isFaceTinted(dstIdx, 3)) {
            out.setFaceMat(dstIdx, 3, barkMat);
            out.setFaceTinted(dstIdx, 3, false);
        }
        if (parentCellDim >= 4 && up > 0 && up != barkMat && !out.isFaceTinted(dstIdx, 2)) {
            out.setFaceMat(dstIdx, 2, barkMat);
            out.setFaceTinted(dstIdx, 2, false);
        }
    }

    /**
     * Picks the best untinted solid fallback material for {@code child} by covered quad area,
     * rejecting vertical tree-trunk end-cap ({@code *_log_top}) {@code DOWN} quads and horizontal
     * pillar end-caps so upper forest canopy sections fall back to bark/substrate instead of
     * cross-section rings.
     */
    static int findCleanSolidMatInNode(
            PageNodeEntry child, VclodOctantHydrator.RollupScratch scratch) {
        if (child == null) {
            return 0;
        }
        int[] vq = child.packedVoxelQuads();
        if (vq.length < 2) {
            return 0;
        }
        boolean hasSidecar =
                scratch != null
                        && child.volumetricSidecar().length > 0
                        && VolumetricSidecar.decodeInto(
                                child.volumetricSidecar(),
                                scratch.scSolid,
                                scratch.scFluid,
                                scratch.scOptMask,
                                scratch.scOptWords);
        boolean fine = child.fine1m();
        int[] downMats = new int[MAX_CANDIDATE_BUCKETS];
        int[] downAreas = new int[MAX_CANDIDATE_BUCKETS];
        int[] cleanSideMats = new int[MAX_CANDIDATE_BUCKETS];
        int[] cleanSideAreas = new int[MAX_CANDIDATE_BUCKETS];
        int[] logBarkSideMats = new int[MAX_CANDIDATE_BUCKETS];
        int[] logBarkSideAreas = new int[MAX_CANDIDATE_BUCKETS];
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            if ((w0 & QuadData.FLAG_BIOME_TINT) != 0
                    || (w1 & (QuadData.FLAG_MACRO_FLUID_INSET | QuadData.FLAG_FLORA_SPLAT)) != 0) {
                continue;
            }
            int m = w1 & 0xFFFF;
            if (m <= 0) {
                continue;
            }
            int dir = (w0 >>> 20) & 0x7;
            if (dir >= 6 || dir == 2) {
                continue;
            }
            int area = (((w0 >>> 12) & 0xF) + 1) * (((w0 >>> 16) & 0xF) + 1);
            if (dir == 3) {
                if (!isVerticalLogCapQuad(vq, w0, 3, m, fine, hasSidecar, scratch)) {
                    addAreaVote(downMats, downAreas, m, area);
                }
            } else if (findHorizontalPillarBarkForEndCapQuad(vq, w0, dir, m) <= 0) {
                if (!overlapsContrastingUpQuad(vq, w0, dir, m)) {
                    addAreaVote(cleanSideMats, cleanSideAreas, m, area);
                } else if (isVerticalLogBarkSideQuad(vq, w0, dir, m, fine, hasSidecar, scratch)) {
                    addAreaVote(logBarkSideMats, logBarkSideAreas, m, area);
                }
            }
        }
        int bestDown = pickMaxAreaMat(downMats, downAreas);
        if (bestDown > 0) {
            return bestDown;
        }
        int bestCleanSide = pickMaxAreaMat(cleanSideMats, cleanSideAreas);
        if (bestCleanSide > 0) {
            return bestCleanSide;
        }
        return pickMaxAreaMat(logBarkSideMats, logBarkSideAreas);
    }

    /**
     * Normalizes exact {@code 1 m} {@code fine1m} log/pillar end-cap quads ({@code *_log_top ->
     * bark}) during direct {@code fine1m -> 8^3} downscaling for {@code LOD 2+} rollup before
     * {@code 2×2×2} cell collapsing can mix a trunk with adjacent leaves or dirt.
     */
    static int resolveFine1mDownscaleQuadMat(
            int[] vq,
            int w0,
            int dir,
            int matId,
            boolean biomeTint,
            boolean hasSidecar,
            VclodOctantHydrator.RollupScratch scratch) {
        if (biomeTint || matId <= 0 || dir >= 6) {
            return matId;
        }
        if (dir == 2 || dir == 3) {
            if (isVerticalLogCapQuad(vq, w0, dir, matId, true, hasSidecar, scratch)) {
                int bark = findContrastingUntintedSideForVerticalQuad(vq, w0, matId);
                if (bark > 0) {
                    return bark;
                }
            }
            return matId;
        }
        int horizBark = findHorizontalPillarBarkForEndCapQuad(vq, w0, dir, matId);
        return horizBark > 0 ? horizBark : matId;
    }

    private static int resolveHorizontalPillarBarkOnCell(
            MacroCellAggregator.MacroCellGridSoa src, int ci, int dir, int rawMat) {
        if (src.isFluid(ci)
                || src.isGlass(ci)
                || src.isVerticalLog(ci)
                || src.isFaceTinted(ci, dir)) {
            return 0;
        }
        boolean stampedAware = src.hasAnyFaceQuadStamped(ci);
        int up =
                (!stampedAware || src.isFaceQuadStamped(ci, 2)) && !src.isFaceTinted(ci, 2)
                        ? src.faceMat(ci, 2)
                        : 0;
        int down =
                (!stampedAware || src.isFaceQuadStamped(ci, 3)) && !src.isFaceTinted(ci, 3)
                        ? src.faceMat(ci, 3)
                        : 0;
        int bark =
                (up > 0 && down == up)
                        ? up
                        : (up > 0 && down == 0 ? up : (down > 0 && up == 0 ? down : 0));
        if (bark <= 0 || rawMat == bark) {
            return 0;
        }
        int oppDir = dir ^ 1;
        int oppMat =
                (!stampedAware || src.isFaceQuadStamped(ci, oppDir)) ? src.faceMat(ci, oppDir) : 0;
        if (oppMat != rawMat && oppMat != 0) {
            return 0;
        }
        int perpA = (dir < 2) ? 4 : 0;
        int perpB = perpA | 1;
        int matA =
                (!stampedAware || src.isFaceQuadStamped(ci, perpA)) && !src.isFaceTinted(ci, perpA)
                        ? src.faceMat(ci, perpA)
                        : 0;
        int matB =
                (!stampedAware || src.isFaceQuadStamped(ci, perpB)) && !src.isFaceTinted(ci, perpB)
                        ? src.faceMat(ci, perpB)
                        : 0;
        boolean perpMatchesBark =
                (matA == bark && (matB == bark || matB == 0)) || (matB == bark && matA == 0);
        return perpMatchesBark ? bark : 0;
    }

    private static int resolveVerticalPillarBarkOnCell(
            MacroCellAggregator.MacroCellGridSoa src, int[] idx8, int ci, int dir, int rawMat) {
        if (src.isFluid(ci) || src.isGlass(ci) || src.isFaceTinted(ci, dir)) {
            return 0;
        }
        boolean isVertLog = src.isVerticalLog(ci);
        if (!isVertLog) {
            if (src.isStructure(ci)) {
                return 0;
            }
            int oppMat = src.faceMat(ci, dir ^ 1);
            if (oppMat != rawMat || src.isFaceTinted(ci, dir ^ 1)) {
                return 0;
            }
            int sideBark = findUniformUntintedBarkDiffFrom(src, ci, rawMat);
            return sideBark > 0 ? sideBark : 0;
        }
        int bark = findUntintedSideMatOnCell(src, ci, rawMat);
        if (bark > 0) {
            return bark;
        }
        if (idx8 != null) {
            for (int oct = 0; oct < 8; oct++) {
                int sib = idx8[oct];
                if (src.isVerticalLog(sib)) {
                    int sibBark = findUntintedSideMatOnCell(src, sib, rawMat);
                    if (sibBark > 0) {
                        return sibBark;
                    }
                }
            }
        }
        return 0;
    }

    private static int findUniformUntintedBarkDiffFrom(
            MacroCellAggregator.MacroCellGridSoa grid, int idx, int capMat) {
        int bark = 0;
        int count = 0;
        for (int sd : new int[] {0, 1, 4, 5}) {
            int sm = grid.faceMat(idx, sd);
            if (sm <= 0) {
                continue;
            }
            if (sm == capMat || grid.isFaceTinted(idx, sd)) {
                return 0;
            }
            if (bark == 0) {
                bark = sm;
            } else if (sm != bark) {
                return 0;
            }
            count++;
        }
        return count >= 2 ? bark : 0;
    }

    private static int findUntintedSideMatOnCell(
            MacroCellAggregator.MacroCellGridSoa grid, int idx, int excludeMat) {
        int fallback = 0;
        for (int sd : new int[] {0, 1, 4, 5}) {
            int sm = grid.faceMat(idx, sd);
            if (sm <= 0 || sm == excludeMat || grid.isFaceTinted(idx, sd)) {
                continue;
            }
            if (grid.isFaceQuadStamped(idx, sd)) {
                return sm;
            }
            if (fallback == 0) {
                fallback = sm;
            }
        }
        return fallback;
    }

    private static boolean isVerticalLogCapQuad(
            int[] vq,
            int w0,
            int dir,
            int capMat,
            boolean fine,
            boolean hasSidecar,
            VclodOctantHydrator.RollupScratch scratch) {
        if (hasSidecar && scratch != null) {
            int cx = (w0 & 0xF) >>> (fine ? 1 : 0);
            int cy = ((w0 >>> 4) & 0xF) >>> (fine ? 1 : 0);
            int cz = ((w0 >>> 8) & 0xF) >>> (fine ? 1 : 0);
            if (cx < 8
                    && cy < 8
                    && cz < 8
                    && VclodOctantHydrator.sidecarRoleAt(scratch, cx, cy, cz)
                            == VolumetricSidecar.ROLE_VERTICAL_LOG) {
                return true;
            }
        }
        int cx0 = w0 & 0xF;
        int cy0 = (w0 >>> 4) & 0xF;
        int cz0 = (w0 >>> 8) & 0xF;
        int cx1 = cx0 + ((w0 >>> 12) & 0xF) + 1;
        int cz1 = cz0 + ((w0 >>> 16) & 0xF) + 1;
        int oppDir = dir ^ 1;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int sw0 = vq[q];
            int sw1 = vq[q + 1];
            int sdir = (sw0 >>> 20) & 0x7;
            if (sdir == 2 || sdir == 3 || sdir >= 6 || (sw0 & QuadData.FLAG_BIOME_TINT) != 0) {
                continue;
            }
            int sMat = sw1 & 0xFFFF;
            if (sMat <= 0 || sMat == capMat) {
                continue;
            }
            int sx0 = sw0 & 0xF;
            int sy0 = (sw0 >>> 4) & 0xF;
            int sz0 = (sw0 >>> 8) & 0xF;
            int sw = ((sw0 >>> 12) & 0xF) + 1;
            int sh = ((sw0 >>> 16) & 0xF) + 1;
            int sx1 = sx0 + ((sdir < 2) ? 1 : sw);
            int sy1 = sy0 + sh;
            int sz1 = sz0 + ((sdir < 2) ? sw : 1);
            if (cy0 < sy0 || cy0 >= sy1 || sx0 >= cx1 || cx0 >= sx1 || sz0 >= cz1 || cz0 >= sz1) {
                continue;
            }
            if (hasMatchingVerticalCapOnColumn(vq, oppDir, capMat, sx0, sy0, sy1, sz0, sx1, sz1)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasMatchingVerticalCapOnColumn(
            int[] vq,
            int targetDir,
            int capMat,
            int sx0,
            int sy0,
            int sy1,
            int sz0,
            int sx1,
            int sz1) {
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int uw0 = vq[q];
            if (((uw0 >>> 20) & 0x7) != targetDir || (uw0 & QuadData.FLAG_BIOME_TINT) != 0) {
                continue;
            }
            if ((vq[q + 1] & 0xFFFF) != capMat) {
                continue;
            }
            int uy = (uw0 >>> 4) & 0xF;
            if (uy < sy0 || uy >= sy1) {
                continue;
            }
            int ux0 = uw0 & 0xF;
            int uz0 = (uw0 >>> 8) & 0xF;
            int ux1 = ux0 + ((uw0 >>> 12) & 0xF) + 1;
            int uz1 = uz0 + ((uw0 >>> 16) & 0xF) + 1;
            if (sx0 < ux1 && ux0 < sx1 && sz0 < uz1 && uz0 < sz1) {
                return true;
            }
        }
        return false;
    }

    private static int findContrastingUntintedSideForVerticalQuad(int[] vq, int w0, int capMat) {
        int cx0 = w0 & 0xF;
        int cy0 = (w0 >>> 4) & 0xF;
        int cz0 = (w0 >>> 8) & 0xF;
        int cx1 = cx0 + ((w0 >>> 12) & 0xF) + 1;
        int cz1 = cz0 + ((w0 >>> 16) & 0xF) + 1;
        int bestMat = 0;
        int bestArea = 0;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int sw0 = vq[q];
            int sw1 = vq[q + 1];
            int sdir = (sw0 >>> 20) & 0x7;
            if (sdir == 2 || sdir == 3 || sdir >= 6 || (sw0 & QuadData.FLAG_BIOME_TINT) != 0) {
                continue;
            }
            int sMat = sw1 & 0xFFFF;
            if (sMat <= 0 || sMat == capMat) {
                continue;
            }
            int sx0 = sw0 & 0xF;
            int sy0 = (sw0 >>> 4) & 0xF;
            int sz0 = (sw0 >>> 8) & 0xF;
            int sw = ((sw0 >>> 12) & 0xF) + 1;
            int sh = ((sw0 >>> 16) & 0xF) + 1;
            int sx1 = sx0 + ((sdir < 2) ? 1 : sw);
            int sy1 = sy0 + sh;
            int sz1 = sz0 + ((sdir < 2) ? sw : 1);
            if (cy0 >= sy0 && cy0 < sy1 && sx0 < cx1 && cx0 < sx1 && sz0 < cz1 && cz0 < sz1) {
                int area = sw * sh;
                if (area > bestArea) {
                    bestArea = area;
                    bestMat = sMat;
                }
            }
        }
        return bestMat;
    }

    /**
     * Returns the untinted bark material if a horizontal side quad {@code sideW0} is a horizontal
     * rotated-pillar end-cap (shares cells with an untinted {@code UP}/{@code DOWN} face and an
     * untinted perpendicular horizontal face carrying the exact same {@code barkMat != sideMat}).
     */
    private static int findHorizontalPillarBarkForEndCapQuad(
            int[] vq, int sideW0, int dir, int sideMat) {
        int sx0 = sideW0 & 0xF;
        int sy0 = (sideW0 >>> 4) & 0xF;
        int sz0 = (sideW0 >>> 8) & 0xF;
        int w = ((sideW0 >>> 12) & 0xF) + 1;
        int h = ((sideW0 >>> 16) & 0xF) + 1;
        int sx1 = sx0 + ((dir < 2) ? 1 : w);
        int sy1 = sy0 + h;
        int sz1 = sz0 + ((dir < 2) ? w : 1);
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int vw0 = vq[q];
            int vdir = (vw0 >>> 20) & 0x7;
            if ((vdir != 2 && vdir != 3) || (vw0 & QuadData.FLAG_BIOME_TINT) != 0) {
                continue;
            }
            int bark = vq[q + 1] & 0xFFFF;
            if (bark <= 0 || bark == sideMat) {
                continue;
            }
            int vy = (vw0 >>> 4) & 0xF;
            if (vy < sy0 || vy >= sy1) {
                continue;
            }
            int vx0 = vw0 & 0xF;
            int vz0 = (vw0 >>> 8) & 0xF;
            int vx1 = vx0 + ((vw0 >>> 12) & 0xF) + 1;
            int vz1 = vz0 + ((vw0 >>> 16) & 0xF) + 1;
            if (sx0 >= vx1 || vx0 >= sx1 || sz0 >= vz1 || vz0 >= sz1) {
                continue;
            }
            if (hasOverlappingPerpSideWithMat(vq, dir, bark, sx0, sy0, sz0, sx1, sy1, sz1)) {
                return bark;
            }
        }
        return 0;
    }

    private static boolean hasOverlappingPerpSideWithMat(
            int[] vq,
            int dir,
            int targetMat,
            int sx0,
            int sy0,
            int sz0,
            int sx1,
            int sy1,
            int sz1) {
        int perpA = (dir < 2) ? 4 : 0;
        int perpB = perpA | 1;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int pw0 = vq[q];
            int pdir = (pw0 >>> 20) & 0x7;
            if ((pdir != perpA && pdir != perpB) || (pw0 & QuadData.FLAG_BIOME_TINT) != 0) {
                continue;
            }
            if ((vq[q + 1] & 0xFFFF) != targetMat) {
                continue;
            }
            int px0 = pw0 & 0xF;
            int py0 = (pw0 >>> 4) & 0xF;
            int pz0 = (pw0 >>> 8) & 0xF;
            int pw = ((pw0 >>> 12) & 0xF) + 1;
            int ph = ((pw0 >>> 16) & 0xF) + 1;
            int px1 = px0 + ((pdir < 2) ? 1 : pw);
            int py1 = py0 + ph;
            int pz1 = pz0 + ((pdir < 2) ? pw : 1);
            if (sx0 < px1 && px0 < sx1 && sy0 < py1 && py0 < sy1 && sz0 < pz1 && pz0 < sz1) {
                return true;
            }
        }
        return false;
    }

    private static boolean isVerticalLogBarkSideQuad(
            int[] vq,
            int sideW0,
            int dir,
            int sideMat,
            boolean fine,
            boolean hasSidecar,
            VclodOctantHydrator.RollupScratch scratch) {
        if (hasSidecar && scratch != null) {
            int cx = (sideW0 & 0xF) >>> (fine ? 1 : 0);
            int cy = ((sideW0 >>> 4) & 0xF) >>> (fine ? 1 : 0);
            int cz = ((sideW0 >>> 8) & 0xF) >>> (fine ? 1 : 0);
            if (cx < 8
                    && cy < 8
                    && cz < 8
                    && VclodOctantHydrator.sidecarRoleAt(scratch, cx, cy, cz)
                            == VolumetricSidecar.ROLE_VERTICAL_LOG) {
                return true;
            }
        }
        int sx0 = sideW0 & 0xF;
        int sy0 = (sideW0 >>> 4) & 0xF;
        int sz0 = (sideW0 >>> 8) & 0xF;
        int w = ((sideW0 >>> 12) & 0xF) + 1;
        int h = ((sideW0 >>> 16) & 0xF) + 1;
        int sx1 = sx0 + ((dir < 2) ? 1 : w);
        int sy1 = sy0 + h;
        int sz1 = sz0 + ((dir < 2) ? w : 1);
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int uw0 = vq[q];
            if (((uw0 >>> 20) & 0x7) != 2 || (uw0 & QuadData.FLAG_BIOME_TINT) != 0) {
                continue;
            }
            int uMat = vq[q + 1] & 0xFFFF;
            if (uMat <= 0 || uMat == sideMat) {
                continue;
            }
            int uy = (uw0 >>> 4) & 0xF;
            if (uy < sy0 || uy >= sy1) {
                continue;
            }
            int ux0 = uw0 & 0xF;
            int uz0 = (uw0 >>> 8) & 0xF;
            int ux1 = ux0 + ((uw0 >>> 12) & 0xF) + 1;
            int uz1 = uz0 + ((uw0 >>> 16) & 0xF) + 1;
            if (sx0 < ux1
                    && ux0 < sx1
                    && sz0 < uz1
                    && uz0 < sz1
                    && hasMatchingVerticalCapOnColumn(vq, 3, uMat, sx0, sy0, sy1, sz0, sx1, sz1)) {
                return true;
            }
        }
        return false;
    }

    private static boolean overlapsContrastingUpQuad(int[] vq, int sideW0, int dir, int sideMat) {
        int sx0 = sideW0 & 0xF;
        int sy0 = (sideW0 >>> 4) & 0xF;
        int sz0 = (sideW0 >>> 8) & 0xF;
        int w = ((sideW0 >>> 12) & 0xF) + 1;
        int h = ((sideW0 >>> 16) & 0xF) + 1;
        int sx1 = sx0 + ((dir < 2) ? 1 : w);
        int sy1 = sy0 + h;
        int sz1 = sz0 + ((dir < 2) ? w : 1);
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int uw0 = vq[q];
            if (((uw0 >>> 20) & 0x7) != 2) {
                continue;
            }
            int uMat = vq[q + 1] & 0xFFFF;
            if (uMat <= 0 || uMat == sideMat) {
                continue;
            }
            int uy = (uw0 >>> 4) & 0xF;
            if (uy < sy0 || uy >= sy1) {
                continue;
            }
            int ux0 = uw0 & 0xF;
            int uz0 = (uw0 >>> 8) & 0xF;
            int ux1 = ux0 + ((uw0 >>> 12) & 0xF) + 1;
            int uz1 = uz0 + ((uw0 >>> 16) & 0xF) + 1;
            if (sx0 < ux1 && ux0 < sx1 && sz0 < uz1 && uz0 < sz1) {
                return true;
            }
        }
        return false;
    }

    private static void addAreaVote(int[] mats, int[] areas, int mat, int area) {
        for (int i = 0; i < mats.length; i++) {
            if (mats[i] == mat) {
                areas[i] += area;
                return;
            }
            if (mats[i] == 0) {
                mats[i] = mat;
                areas[i] = area;
                return;
            }
        }
    }

    private static int pickMaxAreaMat(int[] mats, int[] areas) {
        int bestMat = 0;
        int bestArea = 0;
        for (int i = 0; i < mats.length; i++) {
            if (mats[i] != 0 && areas[i] > bestArea) {
                bestArea = areas[i];
                bestMat = mats[i];
            }
        }
        return bestMat;
    }
}
