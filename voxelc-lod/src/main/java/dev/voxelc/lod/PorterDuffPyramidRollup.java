package dev.voxelc.lod;

import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.util.Objects;

/**
 * Porter-Duff feature-preserving {@code 2×2×2} pyramid rollup operator ({@code LOD 1 -> 2 -> 3 ->
 * 4}) eliminating distant baldness while staying strictly within the 8-byte {@code QuadData} ABI
 * (Track {@code U3} {@code FR-2}):
 *
 * <ul>
 *   <li>Skyline max-envelope {@code h_max = max(child h_max)} into {@code topDrop4} ({@code 0..15
 *       m} exact at {@code LOD 4}).
 *   <li>Directional projected-area opacity {@code (alphaXZ, alphaY)} stacked via Porter-Duff Over
 *       {@code a_front + (1 - a_front) * a_back} averaged over perpendicular rays.
 *   <li>Semantic survival floors: structures/glass/roofs {@code >= 0.12} with {@code 2.5×} vote
 *       boost, canopies {@code 1 - exp(-sigma / slice) >= tau_L}, night lights {@code MAX(emit >=
 *       8)}, and dust-speck suppression ({@code fill < 0.06}).
 * </ul>
 */
public final class PorterDuffPyramidRollup {

    /** Minimum directional projected-area opacity for {@code STRUCTURE / GLASS / ROOF} survival. */
    public static final float STRUCTURE_SURVIVAL_FLOOR = 0.12f;

    /** Minimum isolated non-structure/non-boundary/non-emissive dust-speck volume fill floor. */
    public static final float DUST_SPECK_FLOOR = 0.06f;

    /**
     * Minimum volumetric solid fill preserving cavern walls/ceilings without sealing tunnels
     * ({@code GOAL-2}).
     */
    public static final float CAVITY_SOLID_FILL_FLOOR = 0.40f;

    private static final int VOTE_NORMAL = 2;
    private static final int VOTE_STRUCTURE = 5; // exact 2.5x boost over normal terrain
    private static final int VOTE_QUAD_STAMPED =
            100; // authoritative quad face always beats sidecar/fallback
    private static final int[] MASK6_TO_NIBBLE24 = buildMask6ToNibble24();

    private static int[] buildMask6ToNibble24() {
        int[] table = new int[64];
        for (int mask = 0; mask < 64; mask++) {
            int nib = 0;
            for (int d = 0; d < 6; d++) {
                if ((mask & (1 << d)) != 0) {
                    nib |= 0xF << (d << 2);
                }
            }
            table[mask] = nib;
        }
        return table;
    }

    private PorterDuffPyramidRollup() {}

    /**
     * Rolls up an {@code N^3} child {@link MacroCellAggregator.MacroCellGridSoa} ({@code N >= 2},
     * even) into an {@code (N/2)^3} parent grid at {@code targetLod ∈ [2..4]}.
     */
    public static MacroCellAggregator.MacroCellGridSoa rollup2x2x2(
            MacroCellAggregator.MacroCellGridSoa child, int targetLod) {
        return rollup2x2x2(child, targetLod, null);
    }

    /**
     * Rolls up an {@code N^3} child {@link MacroCellAggregator.MacroCellGridSoa} ({@code N >= 2},
     * even) into an {@code (N/2)^3} parent grid at {@code targetLod ∈ [2..4]}, optionally
     * accumulating maximum geometric error {@code (delta_xz, delta_y)} in meters into {@code
     * outDeltaXzY2[0..1]}.
     */
    public static MacroCellAggregator.MacroCellGridSoa rollup2x2x2(
            MacroCellAggregator.MacroCellGridSoa child, int targetLod, float[] outDeltaXzY2) {
        Objects.requireNonNull(child, "child");
        int cn = child.cellsPerAxis;
        if (cn < 2 || (cn & 1) != 0) {
            throw new IllegalArgumentException(
                    "Child grid cellsPerAxis must be even >= 2, got " + cn);
        }
        int pn = cn >>> 1;
        int clampedLod = Math.clamp(targetLod, 2, 4);
        int parentCellDim = Math.max(2, child.cellDim << 1);
        MacroCellAggregator.MacroCellGridSoa out =
                new MacroCellAggregator.MacroCellGridSoa(pn * pn * pn);
        out.reset(clampedLod, pn, parentCellDim);
        boolean[] opaqueCells = new boolean[pn * pn * pn];
        int[] childIndices = new int[8];

        for (int py = 0; py < pn; py++) {
            for (int pz = 0; pz < pn; pz++) {
                for (int px = 0; px < pn; px++) {
                    for (int oct = 0; oct < 8; oct++) {
                        int cx = (px << 1) | (oct & 1);
                        int cz = (pz << 1) | ((oct >>> 1) & 1);
                        int cy = (py << 1) | ((oct >>> 2) & 1);
                        childIndices[oct] = child.index(cx, cy, cz);
                    }
                    int dstIdx = out.index(px, py, pz);
                    foldOctantChildren(
                            child,
                            childIndices,
                            clampedLod,
                            parentCellDim,
                            out,
                            dstIdx,
                            outDeltaXzY2);
                    if (isOpaqueMacroCell(out, dstIdx)) {
                        opaqueCells[dstIdx] = true;
                    }
                }
            }
        }
        out.visibilityMask = SectionVisibilityBuilder.buildFromCellOpaque(pn, opaqueCells);
        return out;
    }

    /**
     * Returns {@code true} iff rolled macro cell {@code dstIdx} genuinely seals visibility portals.
     */
    public static boolean isOpaqueMacroCell(MacroCellAggregator.MacroCellGridSoa grid, int idx) {
        return grid.isSolid(idx)
                && !grid.isFluid(idx)
                && !grid.isGlass(idx)
                && grid.opacity[idx] >= 0.99f
                && grid.volumeFill[idx] >= 0.85f
                && grid.topDrop4(idx) == 0;
    }

    /**
     * Rolls up an {@code N^3} child {@link MacroCellAggregator.MacroCellGridSoa} ({@code N ∈ {8,
     * 16}}) by {@code 2×2×2} into a pre-allocated {@code 16^3} parent {@code out} at offset {@code
     * (dstOffX, dstOffY, dstOffZ)}, marking full opaque cells into {@code outOpaqueCells}.
     */
    public static void rollupIntoParentSubGrid(
            MacroCellAggregator.MacroCellGridSoa child,
            int targetLod,
            MacroCellAggregator.MacroCellGridSoa out,
            int dstOffX,
            int dstOffY,
            int dstOffZ,
            boolean[] outOpaqueCells) {
        rollupIntoParentSubGrid(
                child, targetLod, out, dstOffX, dstOffY, dstOffZ, outOpaqueCells, null);
    }

    /**
     * Rolls up an {@code N^3} child {@link MacroCellAggregator.MacroCellGridSoa} ({@code N ∈ {8,
     * 16}}) by {@code 2×2×2} into a pre-allocated {@code 16^3} parent {@code out} at offset {@code
     * (dstOffX, dstOffY, dstOffZ)}, accumulating maximum geometric error {@code (delta_xz,
     * delta_y)} in meters into optional {@code outDeltaXzY2[0..1]}.
     */
    public static void rollupIntoParentSubGrid(
            MacroCellAggregator.MacroCellGridSoa child,
            int targetLod,
            MacroCellAggregator.MacroCellGridSoa out,
            int dstOffX,
            int dstOffY,
            int dstOffZ,
            boolean[] outOpaqueCells,
            float[] outDeltaXzY2) {
        int cn = child.cellsPerAxis;
        int half = cn >>> 1;
        int clampedLod = Math.clamp(targetLod, 1, 4);
        int parentCellDim = out.cellDim;
        int[] idx8 = new int[8];
        for (int py = 0; py < half; py++) {
            for (int pz = 0; pz < half; pz++) {
                for (int px = 0; px < half; px++) {
                    for (int oct = 0; oct < 8; oct++) {
                        idx8[oct] =
                                child.index(
                                        (px << 1) | (oct & 1),
                                        (py << 1) | ((oct >>> 2) & 1),
                                        (pz << 1) | ((oct >>> 1) & 1));
                    }
                    int dstIdx = out.index(dstOffX + px, dstOffY + py, dstOffZ + pz);
                    foldOctantChildren(
                            child, idx8, clampedLod, parentCellDim, out, dstIdx, outDeltaXzY2);
                    if (outOpaqueCells != null && isOpaqueMacroCell(out, dstIdx)) {
                        outOpaqueCells[dstIdx] = true;
                    }
                }
            }
        }
    }

    /**
     * Rolls up 8 octant-ordered child grids ({@code oct = (oy << 2) | (oz << 1) | ox}) of identical
     * dimension {@code N^3} into a single {@code N^3} parent super-node grid at {@code targetLod ∈
     * [2..4]}.
     */
    public static MacroCellAggregator.MacroCellGridSoa rollupSuperNodeOctants(
            MacroCellAggregator.MacroCellGridSoa[] octantChildren8, int targetLod) {
        if (octantChildren8 == null || octantChildren8.length != 8) {
            throw new IllegalArgumentException("Expected 8 octant child grids");
        }
        int n = 0;
        int childCellDim = 0;
        for (MacroCellAggregator.MacroCellGridSoa g : octantChildren8) {
            if (g != null) {
                n = g.cellsPerAxis;
                childCellDim = g.cellDim;
                break;
            }
        }
        if (n < 2 || (n & 1) != 0) {
            throw new IllegalArgumentException(
                    "Super-node child grids must have even cellsPerAxis >= 2, got " + n);
        }
        int half = n >>> 1;
        int clampedLod = Math.clamp(targetLod, 2, 4);
        int parentCellDim = Math.max(2, childCellDim << 1);
        MacroCellAggregator.MacroCellGridSoa out =
                new MacroCellAggregator.MacroCellGridSoa(n * n * n);
        out.reset(clampedLod, n, parentCellDim);
        boolean[] opaqueCells = new boolean[n * n * n];
        int[] idx8 = new int[8];

        for (int oct = 0; oct < 8; oct++) {
            MacroCellAggregator.MacroCellGridSoa src = octantChildren8[oct];
            if (src == null) {
                continue;
            }
            int baseX = (oct & 1) * half;
            int baseZ = ((oct >>> 1) & 1) * half;
            int baseY = ((oct >>> 2) & 1) * half;
            for (int ly = 0; ly < half; ly++) {
                for (int lz = 0; lz < half; lz++) {
                    for (int lx = 0; lx < half; lx++) {
                        for (int c = 0; c < 8; c++) {
                            idx8[c] =
                                    src.index(
                                            (lx << 1) | (c & 1),
                                            (ly << 1) | ((c >>> 2) & 1),
                                            (lz << 1) | ((c >>> 1) & 1));
                        }
                        int dstIdx = out.index(baseX + lx, baseY + ly, baseZ + lz);
                        foldOctantChildren(src, idx8, clampedLod, parentCellDim, out, dstIdx, null);
                        if (isOpaqueMacroCell(out, dstIdx)) {
                            opaqueCells[dstIdx] = true;
                        }
                    }
                }
            }
        }
        out.visibilityMask = SectionVisibilityBuilder.buildFromCellOpaque(n, opaqueCells);
        return out;
    }

    /**
     * Porter-Duff Over operator stacking {@code front} over {@code back}: {@code front + (1 -
     * front) * back}.
     */
    public static float porterDuffOver(float front, float back) {
        float f = Math.clamp(front, 0.0f, 1.0f);
        float b = Math.clamp(back, 0.0f, 1.0f);
        return f + (1.0f - f) * b;
    }

    private static boolean isOctantCompletelyEmpty(
            MacroCellAggregator.MacroCellGridSoa src, int[] idx8) {
        int mask = 0;
        for (int oct = 0; oct < 8; oct++) {
            int ci = idx8[oct];
            mask |=
                    (src.flags[ci] & 0xFFFF)
                            | (src.emittedLight[ci] & 0xFF)
                            | (src.haloBlkLight[ci] & 0xFF);
        }
        return mask == 0;
    }

    private static void foldOctantChildren(
            MacroCellAggregator.MacroCellGridSoa src,
            int[] idx8,
            int targetLod,
            int parentCellDim,
            MacroCellAggregator.MacroCellGridSoa out,
            int dstIdx,
            float[] outDeltaXzY2) {
        if (isOctantCompletelyEmpty(src, idx8)) {
            return;
        }
        int childDim = src.cellDim;
        float alphaX = computeAxisPorterDuff(src, idx8, 0);
        float alphaY = computeAxisPorterDuff(src, idx8, 1);
        float alphaZ = computeAxisPorterDuff(src, idx8, 2);
        float alphaXZ = Math.max(alphaX, alphaZ);
        float maxDirAlpha = Math.max(alphaXZ, alphaY);

        int maxEmit = 0;
        int emissiveClusterSum = 0;
        int haloSum = 0;
        int litOrOccupiedCount = 0;
        int maxHalo = 0;
        int maxSkylineY16 = -1;
        int minOccupiedY16 = Integer.MAX_VALUE;
        int solidMaxTopY16 = -1;
        int fluidMaxTopY16 = -1;
        int exposedFluidMaxTopY16 = -1;
        int solidChildren = 0;
        int structureChildren = 0;
        int glassChildren = 0;
        int canopyChildren = 0;
        int fluidChildren = 0;
        int exposedFluidChildren = 0;
        int sideExposedFluidChildren = 0;
        int boundaryAnchored = 0;
        int maxWaterTopSky = 0;
        int occupiedColumnsMask4 = 0;
        boolean hasFloatingUpperWithoutLower = false;
        float minChildAlphaXZ = 1.0f;
        float minChildAlphaY = 1.0f;
        float volFillSum = 0.0f;
        double canopySigmaSum = 0.0;

        for (int oct = 0; oct < 8; oct++) {
            int ci = idx8[oct];
            int emit = src.emittedLight(ci);
            int halo = Math.max(emit, src.haloBlkLight(ci));
            if (emit >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD) {
                emissiveClusterSum += Math.max(1, src.emissiveClusterCount(ci));
                if (emit > maxEmit) {
                    maxEmit = emit;
                }
            }
            boolean hasOptical =
                    src.isSolid(ci)
                            || src.isFluid(ci)
                            || halo >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD;
            if (hasOptical) {
                haloSum += halo;
                litOrOccupiedCount++;
                if (halo > maxHalo) {
                    maxHalo = halo;
                }
            }
            if (!src.isSolid(ci) && !src.isFluid(ci)) {
                continue;
            }
            solidChildren++;
            int colBit = 1 << (oct & 3);
            occupiedColumnsMask4 |= colBit;
            int cy = (oct >>> 2) & 1;
            if (cy == 1 && !src.isSolid(idx8[oct & 3]) && !src.isFluid(idx8[oct & 3])) {
                hasFloatingUpperWithoutLower = true;
            }
            minChildAlphaXZ = Math.min(minChildAlphaXZ, Math.min(src.alphaX[ci], src.alphaZ[ci]));
            minChildAlphaY = Math.min(minChildAlphaY, src.alphaY[ci]);
            volFillSum += Math.max(0.0f, src.volumeFill[ci]);
            int childTopY16 = ((cy + 1) * childDim << 4) - (src.topDrop4(ci) * childDim);
            if (childTopY16 > maxSkylineY16) {
                maxSkylineY16 = childTopY16;
            }
            if (childTopY16 < minOccupiedY16) {
                minOccupiedY16 = childTopY16;
            }
            if (src.isStructure(ci)) {
                structureChildren++;
            }
            if (src.isGlass(ci)) {
                glassChildren++;
            }
            if (src.isCanopy(ci)) {
                canopyChildren++;
                canopySigmaSum += Math.max(0.0, src.sigmaTotal[ci]);
            }
            if (src.isFluid(ci)) {
                fluidChildren++;
                if (childTopY16 > fluidMaxTopY16) {
                    fluidMaxTopY16 = childTopY16;
                }
                if (src.hasExposedWaterTop(ci) || src.isFluidInset(ci)) {
                    exposedFluidChildren++;
                    if (childTopY16 > exposedFluidMaxTopY16) {
                        exposedFluidMaxTopY16 = childTopY16;
                    }
                }
                boolean coveredAboveByNonFluid =
                        cy == 0
                                && src.isSolid(idx8[(oct & 3) | 4])
                                && !src.isFluid(idx8[(oct & 3) | 4]);
                if (!coveredAboveByNonFluid
                        && (src.isFluidSideExposed(ci) || (src.faceQuadMask[ci] & 0b110011) != 0)) {
                    sideExposedFluidChildren++;
                }
                maxWaterTopSky = Math.max(maxWaterTopSky, src.exposedWaterTopSky(ci));
            } else if (childTopY16 > solidMaxTopY16) {
                solidMaxTopY16 = childTopY16;
            }
            if (src.hasBoundarySolidAnchor(ci)) {
                boundaryAnchored++;
            }
        }
        boolean hasGroundedColumn = false;
        for (int col = 0; col < 4; col++) {
            if (src.isSolid(idx8[col]) && src.isSolid(idx8[col | 4])) {
                hasGroundedColumn = true;
                break;
            }
        }

        float avgVolFill = volFillSum * 0.125f;
        float canopySurvival =
                canopyChildren > 0 ? (float) (1.0 - Math.exp(-canopySigmaSum / 4.0)) : 0.0f;
        float tau = MacroVoxelDownsampler.canopyThresholdForLod(targetLod);

        boolean groundedAnchor =
                boundaryAnchored > 0
                        && (hasGroundedColumn
                                || solidChildren >= 2
                                || maxDirAlpha >= 0.25f
                                || avgVolFill >= CAVITY_SOLID_FILL_FLOOR);
        boolean hasStructure =
                (structureChildren > 0 || glassChildren > 0)
                        && maxDirAlpha >= STRUCTURE_SURVIVAL_FLOOR;
        boolean hasCanopy = canopyChildren > 0 && canopySurvival >= tau;
        boolean hasFluid =
                fluidChildren > 0
                        && (maxDirAlpha >= 0.25f
                                || avgVolFill >= 0.25f
                                || exposedFluidChildren > 0
                                || sideExposedFluidChildren > 0);
        boolean hasTerrain =
                solidChildren > 0
                        && (avgVolFill >= CAVITY_SOLID_FILL_FLOOR
                                || maxDirAlpha >= 0.25f
                                || hasGroundedColumn
                                || groundedAnchor);
        boolean decayLoneOnTerrain = (hasTerrain || hasStructure) && emissiveClusterSum < 3;
        int rolledSelfEmit =
                maxEmit == 0 ? 0 : (decayLoneOnTerrain ? Math.max(0, maxEmit - 2) : maxEmit);
        int rolledHalo =
                maxHalo == 0
                        ? 0
                        : Math.clamp(
                                Math.round(
                                        0.65f * ((float) haloSum / Math.max(1, litOrOccupiedCount))
                                                + 0.35f * maxHalo),
                                0,
                                15);
        rolledHalo = Math.max(rolledHalo, rolledSelfEmit);
        int clampedCluster = Math.min(255, emissiveClusterSum);

        boolean isEmissiveOnly =
                rolledSelfEmit >= MacroVoxelDownsampler.NIGHT_EMISSIVE_MAX_THRESHOLD;

        // Prune isolated non-grounded specks (including isolated floating chunk-border specks)
        // cleanly.
        if (!hasStructure
                && !hasCanopy
                && !hasFluid
                && !isEmissiveOnly
                && !hasGroundedColumn
                && !groundedAnchor
                && avgVolFill < DUST_SPECK_FLOOR
                && maxDirAlpha < STRUCTURE_SURVIVAL_FLOOR) {
            return;
        }
        if (!hasStructure && !hasCanopy && !hasFluid && !hasTerrain) {
            if (isEmissiveOnly) {
                int bestEmissiveIdx = pickBestChild(src, idx8, childDim, false, false, false, true);
                if (bestEmissiveIdx >= 0) {
                    writeRolledCell(
                            src,
                            idx8,
                            bestEmissiveIdx,
                            parentCellDim,
                            maxSkylineY16,
                            rolledSelfEmit,
                            rolledHalo,
                            clampedCluster,
                            maxWaterTopSky,
                            alphaX,
                            alphaY,
                            alphaZ,
                            avgVolFill,
                            (float) (canopySigmaSum * 0.25),
                            false,
                            false,
                            false,
                            false,
                            groundedAnchor,
                            out,
                            dstIdx);
                }
            }
            return;
        }

        boolean preferFluid =
                MacroVoxelDownsampler.shouldFluidWinSurface(
                        hasFluid,
                        fluidMaxTopY16,
                        solidMaxTopY16,
                        exposedFluidChildren,
                        fluidChildren,
                        solidChildren - fluidChildren,
                        sideExposedFluidChildren);
        int winnerIdx =
                pickBestChild(
                        src,
                        idx8,
                        childDim,
                        hasStructure,
                        hasCanopy && !hasStructure && !hasTerrain,
                        preferFluid,
                        false);
        if (winnerIdx < 0) {
            return;
        }
        boolean winnerCanopy = src.isCanopy(winnerIdx);
        boolean winnerStructure = src.isStructure(winnerIdx) || src.isGlass(winnerIdx);
        boolean winnerGlass = src.isGlass(winnerIdx);
        boolean winnerFluid = src.isFluid(winnerIdx);
        boolean fluidInset =
                winnerFluid && exposedFluidChildren > 0 && exposedFluidMaxTopY16 >= fluidMaxTopY16;
        int effectiveSkylineY16 =
                winnerFluid
                        ? (exposedFluidMaxTopY16 >= 0
                                ? exposedFluidMaxTopY16
                                : (fluidMaxTopY16 >= 0 ? fluidMaxTopY16 : maxSkylineY16))
                        : (solidMaxTopY16 >= 0 ? solidMaxTopY16 : maxSkylineY16);
        writeRolledCell(
                src,
                idx8,
                winnerIdx,
                parentCellDim,
                effectiveSkylineY16,
                rolledSelfEmit,
                rolledHalo,
                clampedCluster,
                maxWaterTopSky,
                alphaX,
                alphaY,
                alphaZ,
                avgVolFill,
                (float) (canopySigmaSum * 0.25),
                winnerCanopy,
                winnerStructure,
                winnerGlass,
                fluidInset,
                groundedAnchor,
                out,
                dstIdx);
        if (winnerFluid && sideExposedFluidChildren > 0) {
            out.flags[dstIdx] |= (short) MacroCellAggregator.FLAG_FLUID_SIDE_EXPOSED;
        }

        if (outDeltaXzY2 != null && outDeltaXzY2.length >= 2) {
            int colCount = Integer.bitCount(occupiedColumnsMask4);
            float colDeltaXz =
                    (colCount > 0 && colCount < 4) ? childDim * (4 - colCount) * 0.5f : 0.0f;
            float alphaDeltaXz =
                    (1.0f - Math.min(Math.min(alphaX, alphaZ), minChildAlphaXZ)) * childDim;
            float localDeltaXz =
                    Math.min((float) parentCellDim, Math.max(colDeltaXz, alphaDeltaXz));

            float reliefY =
                    (maxSkylineY16 > minOccupiedY16 && minOccupiedY16 != Integer.MAX_VALUE)
                            ? ((maxSkylineY16 - minOccupiedY16) / 16.0f)
                            : 0.0f;
            float overhangY = hasFloatingUpperWithoutLower ? (float) childDim : 0.0f;
            float slabY = (1.0f - Math.min(alphaY, minChildAlphaY)) * childDim;
            float localDeltaY =
                    Math.min((float) parentCellDim, Math.max(reliefY, Math.max(overhangY, slabY)));

            if (localDeltaXz > outDeltaXzY2[0]) {
                outDeltaXzY2[0] = localDeltaXz;
            }
            if (localDeltaY > outDeltaXzY2[1]) {
                outDeltaXzY2[1] = localDeltaY;
            }
        }
    }

    private static float computeAxisPorterDuff(
            MacroCellAggregator.MacroCellGridSoa src, int[] idx8, int axis) {
        float sum = 0.0f;
        for (int b = 0; b < 2; b++) {
            for (int a = 0; a < 2; a++) {
                int oct0;
                int oct1;
                if (axis == 0) { // X rays: pair (ox=0, ox=1) for each (oy=b, oz=a)
                    oct0 = (b << 2) | (a << 1);
                    oct1 = oct0 | 1;
                    sum += porterDuffOver(src.alphaX[idx8[oct0]], src.alphaX[idx8[oct1]]);
                } else if (axis == 1) { // Y rays: pair (oy=0, oy=1) for each (oz=b, ox=a)
                    oct0 = (b << 1) | a;
                    oct1 = oct0 | 4;
                    sum += porterDuffOver(src.alphaY[idx8[oct0]], src.alphaY[idx8[oct1]]);
                } else { // Z rays: pair (oz=0, oz=1) for each (oy=b, ox=a)
                    oct0 = (b << 2) | a;
                    oct1 = oct0 | 2;
                    sum += porterDuffOver(src.alphaZ[idx8[oct0]], src.alphaZ[idx8[oct1]]);
                }
            }
        }
        return sum * 0.25f;
    }

    private static int pickBestChild(
            MacroCellAggregator.MacroCellGridSoa src,
            int[] idx8,
            int childDim,
            boolean boostStructures,
            boolean preferCanopy,
            boolean preferFluid,
            boolean emissiveFallback) {
        int bestIdx = -1;
        int bestScore = -1;
        long bestTieKey = Long.MIN_VALUE;
        for (int oct = 0; oct < 8; oct++) {
            int ci = idx8[oct];
            if (!src.isSolid(ci)
                    && !(emissiveFallback
                            && src.emittedLight(ci)
                                    >= MacroVoxelDownsampler.NIGHT_EMISSIVE_MAX_THRESHOLD)) {
                continue;
            }
            int score = 0;
            int mat = src.faceMat(ci, 2);
            for (int other = 0; other < 8; other++) {
                int oj = idx8[other];
                if (!src.isSolid(oj) || src.faceMat(oj, 2) != mat) {
                    continue;
                }
                boolean isStruct = src.isStructure(oj) || src.isGlass(oj);
                int w = (boostStructures && isStruct) ? VOTE_STRUCTURE : VOTE_NORMAL;
                if (preferCanopy && src.isCanopy(oj)) {
                    w += 3;
                }
                if (preferFluid && src.isFluid(oj)) {
                    w += 2;
                }
                score += w;
            }
            if (emissiveFallback) {
                score += src.emittedLight(ci) * 4;
            }
            int oy = (oct >>> 2) & 1;
            boolean isFluid = src.isFluid(ci);
            boolean exposedFluid =
                    isFluid
                            && (src.hasExposedWaterTop(ci)
                                    || src.isFluidInset(ci)
                                    || src.isFluidSideExposed(ci)
                                    || (src.faceQuadMask[ci] & 0b110011) != 0);
            int childTopY16 = ((oy + 1) * childDim << 4) - (src.topDrop4(ci) * childDim);
            // When fluid wins the surface tie-break (fluidMaxTopY16 >= solidMaxTopY16), never let
            // submerged riverbed solid cells outvote exposed surface fluid cells by count.
            int effectiveScore =
                    (preferFluid && !emissiveFallback)
                            ? (exposedFluid ? (1000 + score) : (isFluid ? (500 + score) : score))
                            : score;
            long tieKey =
                    (((long)
                                            (preferFluid
                                                    ? (exposedFluid ? 2 : (isFluid ? 1 : 0))
                                                    : (!isFluid ? 1 : 0)))
                                    << 20)
                            | (((long) Math.max(0, childTopY16) & 0xFFFFL) << 4)
                            | (oy & 1L);
            if (effectiveScore > bestScore
                    || (effectiveScore == bestScore && tieKey > bestTieKey)) {
                bestScore = effectiveScore;
                bestTieKey = tieKey;
                bestIdx = ci;
            }
        }
        return bestIdx;
    }

    private static final int[] OUTER_OCTANT_MASK_6 = {
        0b1010_1010, // +X: ox=1
        0b0101_0101, // -X: ox=0
        0b1111_0000, // +Y: oy=1
        0b0000_1111, // -Y: oy=0
        0b1100_1100, // +Z: oz=1
        0b0011_0011 // -Z: oz=0
    };

    private static void writeRolledCell(
            MacroCellAggregator.MacroCellGridSoa src,
            int[] idx8,
            int winnerIdx,
            int parentCellDim,
            int maxSkylineY16,
            int rolledSelfEmit,
            int rolledHaloBlk,
            int clusterCount,
            int maxWaterTopSky,
            float alphaX,
            float alphaY,
            float alphaZ,
            float avgVolFill,
            float rolledSigma,
            boolean isCanopy,
            boolean isStructure,
            boolean isGlass,
            boolean fluidInsetOverride,
            boolean boundaryAnchored,
            MacroCellAggregator.MacroCellGridSoa out,
            int dstIdx) {
        int baseFlags = src.flags[winnerIdx] & 0xFFFF;
        boolean fluidInset =
                src.isFluid(winnerIdx)
                        && (fluidInsetOverride
                                || src.hasExposedWaterTop(winnerIdx)
                                || src.isFluidInset(winnerIdx));
        int flags =
                (baseFlags & ~MacroCellAggregator.FLAG_FLUID_INSET)
                        | MacroCellAggregator.FLAG_SOLID
                        | (isCanopy ? MacroCellAggregator.FLAG_CANOPY : 0)
                        | (isStructure ? MacroCellAggregator.FLAG_STRUCTURE : 0)
                        | (isGlass ? MacroCellAggregator.FLAG_GLASS : 0)
                        | (fluidInset ? MacroCellAggregator.FLAG_FLUID_INSET : 0)
                        | (boundaryAnchored ? MacroCellAggregator.FLAG_BOUNDARY_SOLID_ANCHOR : 0);
        int parentTopY16 = parentCellDim << 4;
        int clampedMaxY16 =
                maxSkylineY16 >= 0 ? Math.min(maxSkylineY16, parentTopY16) : parentTopY16;
        int drop16 = Math.max(0, parentTopY16 - clampedMaxY16);
        int drop4 =
                Math.clamp(
                        (drop16 + (parentCellDim >>> 1)) / Math.max(1, parentCellDim),
                        0,
                        QuadData.TOP_DROP4_MASK);
        float op = Math.clamp(Math.max(Math.max(alphaX, alphaZ), alphaY), 0.15f, 1.0f);
        out.copyMaterialsFrom(src, winnerIdx, dstIdx);
        out.setCellMetrics(
                dstIdx,
                flags,
                src.topArgb[winnerIdx],
                src.sideArgb[winnerIdx],
                src.volumeAlbedo[winnerIdx],
                src.porosityAo(winnerIdx),
                rolledSelfEmit,
                rolledHaloBlk,
                clusterCount,
                drop4,
                maxWaterTopSky,
                op,
                src.skyVis[winnerIdx],
                src.fluidAlphaNorm[winnerIdx],
                src.fluidLumaNorm[winnerIdx],
                alphaX,
                alphaY,
                alphaZ,
                avgVolFill,
                rolledSigma);
        electOuterCardinalMaterials(
                src, idx8, winnerIdx, src.isFluid(winnerIdx), parentCellDim, out, dstIdx);
        rollupDirectionalSky4(src, idx8, winnerIdx, src.isFluid(winnerIdx), out, dstIdx);
        rollupDirectionalBlk4(src, idx8, src.isFluid(winnerIdx), out, dstIdx);
    }

    private static void electOuterCardinalMaterials(
            MacroCellAggregator.MacroCellGridSoa src,
            int[] idx8,
            int winnerIdx,
            boolean winnerFluid,
            int parentCellDim,
            MacroCellAggregator.MacroCellGridSoa out,
            int dstIdx) {
        if (src.isSolid(winnerIdx)) {
            out.setUniformMats(dstIdx, 0, 0, 0);
        }
        int outTopArgb = src.topArgb[winnerIdx];
        int outSideArgb = src.sideArgb[winnerIdx];
        int electedTintedSideArgb = 0;
        int electedUntintedSideArgb = outSideArgb;
        for (int d = 0; d < 6; d++) {
            int bestCi = pickOuterCardinalChild(src, idx8, OUTER_OCTANT_MASK_6[d], d, winnerFluid);
            if (bestCi < 0) {
                bestCi = pickOuterCardinalChild(src, idx8, 0xFF, d, winnerFluid);
            }
            if (bestCi < 0) {
                continue;
            }
            int mat =
                    MacroPillarMaterialPolicy.resolveRolledFaceMat(
                            src, idx8, bestCi, d, parentCellDim);
            boolean faceTinted =
                    MacroPillarMaterialPolicy.resolveRolledFaceTinted(
                            src, idx8, bestCi, d, parentCellDim);
            out.setFaceMat(dstIdx, d, mat);
            out.setFaceTinted(dstIdx, d, faceTinted);
            if (src.isFaceQuadStamped(bestCi, d)) {
                out.setFaceQuadStamped(dstIdx, d);
            }
            if (d == 2) {
                outTopArgb = src.topArgb[bestCi];
                syncTopFloraFlag(out, dstIdx, src.isFloraSplatted(bestCi));
            } else if (faceTinted) {
                int cand = resolveTintedSideColor(src, bestCi);
                if (electedTintedSideArgb == 0
                        || (isWhiteRgb(electedTintedSideArgb) && !isWhiteRgb(cand))) {
                    electedTintedSideArgb = cand;
                }
            } else if (d != 3) {
                electedUntintedSideArgb = src.sideArgb[bestCi];
            }
        }
        if (src.isSolid(winnerIdx)) {
            long repairedColors =
                    repairMissingFaceMaterials(
                            src,
                            idx8,
                            winnerFluid,
                            out,
                            dstIdx,
                            outTopArgb,
                            electedTintedSideArgb,
                            outSideArgb);
            outTopArgb = (int) (repairedColors >>> 32);
            electedTintedSideArgb = (int) repairedColors;
        }
        if (parentCellDim >= 2) {
            MacroPillarMaterialPolicy.normalizePillarFacesAtMacroScale(out, dstIdx, parentCellDim);
        }
        if (parentCellDim >= 4) {
            normalizeRimmedSoilSidesAtLod2Plus(out, dstIdx);
        }
        if (out.isFaceTinted(dstIdx, 2) && isWhiteRgb(outTopArgb)) {
            outTopArgb = findFallbackNonWhiteTint(src, idx8, winnerFluid, true, outTopArgb);
        }
        boolean anyNonUpTinted = (out.faceTintMask(dstIdx) & 0b111011) != 0;
        if (anyNonUpTinted) {
            int candidate = electedTintedSideArgb != 0 ? electedTintedSideArgb : outSideArgb;
            outSideArgb =
                    isWhiteRgb(candidate)
                            ? findFallbackNonWhiteTint(src, idx8, winnerFluid, false, candidate)
                            : candidate;
        } else {
            outSideArgb = electedUntintedSideArgb;
        }
        out.topArgb[dstIdx] = outTopArgb;
        out.sideArgb[dstIdx] = outSideArgb;
    }

    /**
     * Guarantees every face {@code d in [0..5]} on a solid rolled cell has a non-zero material
     * without ever stripping {@code faceTinted} or copying a rimmed side material onto {@code
     * DOWN}. Returns packed {@code (outTopArgb << 32) | (electedTintedSideArgb & 0xFFFFFFFFL)}.
     */
    private static long repairMissingFaceMaterials(
            MacroCellAggregator.MacroCellGridSoa src,
            int[] idx8,
            boolean winnerFluid,
            MacroCellAggregator.MacroCellGridSoa out,
            int dstIdx,
            int outTopArgb,
            int electedTintedSideArgb,
            int outSideArgb) {
        int refSideDir = findPopulatedSideDir(out, dstIdx);
        // 1. Repair missing horizontal sides: stamped/populated side -> DOWN -> UP.
        for (int d = 0; d < 6; d++) {
            if (d == 2 || d == 3 || out.faceMat(dstIdx, d) != 0) {
                continue;
            }
            int srcDir =
                    refSideDir >= 0
                            ? refSideDir
                            : (out.faceMat(dstIdx, 3) != 0
                                    ? 3
                                    : (out.faceMat(dstIdx, 2) != 0 ? 2 : -1));
            if (srcDir >= 0) {
                boolean tinted = out.isFaceTinted(dstIdx, srcDir);
                out.setFaceMat(dstIdx, d, out.faceMat(dstIdx, srcDir));
                out.setFaceTinted(dstIdx, d, tinted);
                if (tinted
                        && srcDir == 2
                        && (electedTintedSideArgb == 0 || isWhiteRgb(electedTintedSideArgb))
                        && !isWhiteRgb(outTopArgb)) {
                    electedTintedSideArgb = outTopArgb;
                }
            }
        }
        // 2. Repair missing UP: populated side (preserving tint & non-white argb) -> DOWN.
        if (out.faceMat(dstIdx, 2) == 0) {
            int srcDir = refSideDir >= 0 ? refSideDir : (out.faceMat(dstIdx, 3) != 0 ? 3 : -1);
            if (srcDir >= 0) {
                boolean tinted = out.isFaceTinted(dstIdx, srcDir);
                out.setFaceMat(dstIdx, 2, out.faceMat(dstIdx, srcDir));
                out.setFaceTinted(dstIdx, 2, tinted);
                if (tinted) {
                    int sideTint =
                            (electedTintedSideArgb != 0 && !isWhiteRgb(electedTintedSideArgb))
                                    ? electedTintedSideArgb
                                    : outSideArgb;
                    if (!isWhiteRgb(sideTint)) {
                        outTopArgb = sideTint;
                    }
                }
            }
        }
        // 3. Repair missing DOWN: any untinted solid face in idx8 -> UP (keeping faceTinted).
        if (out.faceMat(dstIdx, 3) == 0) {
            int untintedMat = findAnyUntintedSolidFaceMat(src, idx8, winnerFluid);
            if (untintedMat > 0) {
                out.setFaceMat(dstIdx, 3, untintedMat);
                out.setFaceTinted(dstIdx, 3, false);
            } else if (out.faceMat(dstIdx, 2) != 0) {
                boolean upTinted = out.isFaceTinted(dstIdx, 2);
                out.setFaceMat(dstIdx, 3, out.faceMat(dstIdx, 2));
                out.setFaceTinted(dstIdx, 3, upTinted);
                if (upTinted
                        && (electedTintedSideArgb == 0 || isWhiteRgb(electedTintedSideArgb))
                        && !isWhiteRgb(outTopArgb)) {
                    electedTintedSideArgb = outTopArgb;
                }
            }
        }
        return (((long) outTopArgb) << 32) | (electedTintedSideArgb & 0xFFFFFFFFL);
    }

    private static int findPopulatedSideDir(MacroCellAggregator.MacroCellGridSoa out, int dstIdx) {
        int anySide = -1;
        for (int d = 0; d < 6; d++) {
            if (d == 2 || d == 3 || out.faceMat(dstIdx, d) == 0) {
                continue;
            }
            if (out.isFaceQuadStamped(dstIdx, d)) {
                return d;
            }
            if (anySide < 0) {
                anySide = d;
            }
        }
        return anySide;
    }

    private static int findAnyUntintedSolidFaceMat(
            MacroCellAggregator.MacroCellGridSoa src, int[] idx8, boolean winnerFluid) {
        int downUnstamped = 0;
        int uniformStamped = 0;
        int uniformUnstamped = 0;
        int anyFallback = 0;
        for (int oct = 0; oct < 8; oct++) {
            int ci = idx8[oct];
            if (!src.isSolid(ci) || src.isFluid(ci) != winnerFluid) {
                continue;
            }
            int upMat = src.faceMat(ci, 2);
            for (int d = 0; d < 6; d++) {
                int m = src.faceMat(ci, d);
                if (m <= 0 || src.isFaceTinted(ci, d)) {
                    continue;
                }
                boolean stamped = src.isFaceQuadStamped(ci, d);
                if (d == 3) {
                    if (stamped) {
                        return m;
                    }
                    if (downUnstamped == 0) {
                        downUnstamped = m;
                    }
                    continue;
                }
                boolean uniformCell = (d != 2) && (upMat == 0 || upMat == m);
                if (uniformCell) {
                    if (stamped && uniformStamped == 0) {
                        uniformStamped = m;
                    } else if (uniformUnstamped == 0) {
                        uniformUnstamped = m;
                    }
                } else if (anyFallback == 0) {
                    anyFallback = m;
                }
            }
        }
        if (downUnstamped != 0) {
            return downUnstamped;
        }
        if (uniformStamped != 0) {
            return uniformStamped;
        }
        return uniformUnstamped != 0 ? uniformUnstamped : anyFallback;
    }

    private static void rollupDirectionalSky4(
            MacroCellAggregator.MacroCellGridSoa src,
            int[] idx8,
            int winnerIdx,
            boolean winnerFluid,
            MacroCellAggregator.MacroCellGridSoa out,
            int dstIdx) {
        int globalQuadSkySum = 0;
        int globalQuadSkyCount = 0;
        float quadSkyVisSum = 0.0f;
        int quadSkyVisCount = 0;
        float fallbackSkyVisSum = 0.0f;
        int fallbackSkyVisCount = 0;
        boolean allSolidSkyZero = true;
        boolean allSolidSkyFull = true;
        for (int oct = 0; oct < 8; oct++) {
            int ci = idx8[oct];
            if (!src.isSolid(ci)) {
                continue;
            }
            int skyMask = src.faceSkyStampedMask[ci] & 0x3F;
            if (skyMask != 0 && (allSolidSkyZero || allSolidSkyFull)) {
                int packedSky = src.faceSky4Packed[ci] & 0x00FFFFFF;
                if (packedSky != 0) {
                    allSolidSkyZero = false;
                }
                int nibMask = MASK6_TO_NIBBLE24[skyMask];
                if ((packedSky & nibMask) != nibMask) {
                    allSolidSkyFull = false;
                }
            }
            if (src.isFluid(ci) != winnerFluid) {
                continue;
            }
            float sv = src.skyVis[ci];
            fallbackSkyVisSum += sv;
            fallbackSkyVisCount++;
            if (skyMask != 0) {
                int cellAvg =
                        allSolidSkyZero ? 0 : (allSolidSkyFull ? 15 : src.avgStampedFaceSky4(ci));
                if (cellAvg >= 0) {
                    globalQuadSkySum += cellAvg;
                    globalQuadSkyCount++;
                }
                quadSkyVisSum += sv;
                quadSkyVisCount++;
            } else if (src.hasAnyFaceQuadStamped(ci)) {
                quadSkyVisSum += sv;
                quadSkyVisCount++;
            }
        }
        int globalQuadAvgSky4 =
                globalQuadSkyCount > 0
                        ? (globalQuadSkySum + (globalQuadSkyCount >>> 1)) / globalQuadSkyCount
                        : -1;
        if (quadSkyVisCount > 0) {
            out.skyVis[dstIdx] = quadSkyVisSum / quadSkyVisCount;
        } else if (globalQuadAvgSky4 >= 0) {
            out.skyVis[dstIdx] = globalQuadAvgSky4 / 15.0f;
        } else if (fallbackSkyVisCount > 0) {
            out.skyVis[dstIdx] = fallbackSkyVisSum / fallbackSkyVisCount;
        } else {
            out.skyVis[dstIdx] = src.isSolid(winnerIdx) ? 0.0f : src.skyVis[winnerIdx];
        }
        if (globalQuadAvgSky4 < 0) {
            return;
        }
        if (allSolidSkyZero || allSolidSkyFull) {
            int uniformVal = allSolidSkyZero ? 0 : 15;
            if (out.faceSkyStampedMask[dstIdx] == 0) {
                out.faceSky4Packed[dstIdx] = allSolidSkyZero ? 0 : 0x00FFFFFF;
                out.faceSkyStampedMask[dstIdx] = 0x3F;
            } else {
                for (int d = 0; d < 6; d++) {
                    out.recordFaceSky4(dstIdx, d, uniformVal);
                }
            }
            return;
        }
        for (int d = 0; d < 6; d++) {
            out.recordFaceSky4(
                    dstIdx,
                    d,
                    resolveDirectionalLight4(src, idx8, winnerFluid, d, globalQuadAvgSky4, true));
        }
    }

    private static void rollupDirectionalBlk4(
            MacroCellAggregator.MacroCellGridSoa src,
            int[] idx8,
            boolean winnerFluid,
            MacroCellAggregator.MacroCellGridSoa out,
            int dstIdx) {
        int globalQuadBlkSum = 0;
        int globalQuadBlkCount = 0;
        int globalQuadBlkMax = 0;
        int allSolidBlkOr = 0;
        for (int oct = 0; oct < 8; oct++) {
            int ci = idx8[oct];
            if (!src.isSolid(ci) || !src.hasAnyFaceBlk4(ci)) {
                continue;
            }
            int packedBlk = src.faceBlk4Packed[ci] & 0x00FFFFFF;
            allSolidBlkOr |= packedBlk;
            if (src.isFluid(ci) != winnerFluid) {
                continue;
            }
            int cellAvg = packedBlk == 0 ? 0 : src.avgStampedFaceBlk4(ci);
            if (cellAvg >= 0) {
                globalQuadBlkSum += cellAvg;
                globalQuadBlkCount++;
                if (cellAvg > globalQuadBlkMax) {
                    globalQuadBlkMax = cellAvg;
                }
            }
        }
        if (globalQuadBlkCount <= 0) {
            return;
        }
        if (allSolidBlkOr == 0) {
            if (out.faceBlkStampedMask[dstIdx] == 0) {
                out.faceBlk4Packed[dstIdx] = 0;
                out.faceBlkStampedMask[dstIdx] = 0x3F;
            } else {
                for (int d = 0; d < 6; d++) {
                    out.recordFaceBlk4(dstIdx, d, 0);
                }
            }
            return;
        }
        int globalQuadBlk4 =
                mergeDirectionalLight4(
                        globalQuadBlkSum, globalQuadBlkCount, globalQuadBlkMax, false);
        for (int d = 0; d < 6; d++) {
            out.recordFaceBlk4(
                    dstIdx,
                    d,
                    resolveDirectionalLight4(src, idx8, winnerFluid, d, globalQuadBlk4, false));
        }
    }

    private static int resolveDirectionalLight4(
            MacroCellAggregator.MacroCellGridSoa src,
            int[] idx8,
            boolean winnerFluid,
            int d,
            int globalQuadAvg,
            boolean sky) {
        int mask = OUTER_OCTANT_MASK_6[d];
        int exactDirSum = 0;
        int exactDirCount = 0;
        int exactDirMax = 0;
        int outerSolidDirSum = 0;
        int outerSolidDirCount = 0;
        int outerSolidDirMax = 0;
        int innerDirSum = 0;
        int innerDirCount = 0;
        int innerDirMax = 0;
        int outerAnySum = 0;
        int outerAnyCount = 0;
        int outerAnyMax = 0;
        for (int oct = 0; oct < 8; oct++) {
            int ci = idx8[oct];
            if (!src.isSolid(ci)) {
                continue;
            }
            boolean isOuter = (mask & (1 << oct)) != 0;
            boolean hasFace = sky ? src.hasFaceSky4(ci, d) : src.hasFaceBlk4(ci, d);
            int faceVal = hasFace ? (sky ? src.faceSky4(ci, d) : src.faceBlk4(ci, d)) : 0;
            if (!isOuter) {
                if (hasFace) {
                    innerDirSum += faceVal;
                    innerDirCount++;
                    if (faceVal > innerDirMax) {
                        innerDirMax = faceVal;
                    }
                }
                continue;
            }
            if (src.isFluid(ci) != winnerFluid) {
                if (hasFace) {
                    outerSolidDirSum += faceVal;
                    outerSolidDirCount++;
                    if (faceVal > outerSolidDirMax) {
                        outerSolidDirMax = faceVal;
                    }
                }
                continue;
            }
            if (hasFace) {
                exactDirSum += faceVal;
                exactDirCount++;
                if (faceVal > exactDirMax) {
                    exactDirMax = faceVal;
                }
            } else if (sky ? src.hasAnyFaceSky4(ci) : src.hasAnyFaceBlk4(ci)) {
                int avg = sky ? src.avgStampedFaceSky4(ci) : src.avgStampedFaceBlk4(ci);
                if (avg >= 0) {
                    outerAnySum += avg;
                    outerAnyCount++;
                    if (avg > outerAnyMax) {
                        outerAnyMax = avg;
                    }
                }
            }
        }
        if (exactDirCount > 0) {
            return mergeDirectionalLight4(exactDirSum, exactDirCount, exactDirMax, sky);
        }
        if (outerSolidDirCount > 0) {
            return mergeDirectionalLight4(
                    outerSolidDirSum, outerSolidDirCount, outerSolidDirMax, sky);
        }
        if (innerDirCount > 0) {
            return mergeDirectionalLight4(innerDirSum, innerDirCount, innerDirMax, sky);
        }
        if (outerAnyCount > 0) {
            return mergeDirectionalLight4(outerAnySum, outerAnyCount, outerAnyMax, sky);
        }
        return globalQuadAvg;
    }

    private static int mergeDirectionalLight4(int sum, int count, int maxVal, boolean sky) {
        int avg = (sum + (count >>> 1)) / count;
        if (sky || maxVal <= 2) {
            return avg;
        }
        // Preserve warm point-source blocklight (lava/torches) on neighboring macro walls across
        // LOD octaves
        // with natural 2-level octave attenuation while keeping dark unlit caves (maxVal == 0)
        // pitch black.
        return Math.max(avg, maxVal - 2);
    }

    private static int pickOuterCardinalChild(
            MacroCellAggregator.MacroCellGridSoa src,
            int[] idx8,
            int mask,
            int dir,
            boolean winnerFluid) {
        int bestCi = -1;
        int bestWeight = -1;
        for (int oct = 0; oct < 8; oct++) {
            if ((mask & (1 << oct)) == 0) {
                continue;
            }
            int ci = idx8[oct];
            if (!src.isSolid(ci) || src.isFluid(ci) != winnerFluid || src.faceMat(ci, dir) == 0) {
                continue;
            }
            int w =
                    (src.isFaceQuadStamped(ci, dir) ? VOTE_QUAD_STAMPED : 0)
                            + ((src.isStructure(ci) || src.isGlass(ci))
                                    ? VOTE_STRUCTURE
                                    : VOTE_NORMAL);
            if (w > bestWeight) {
                bestWeight = w;
                bestCi = ci;
            }
        }
        return bestCi;
    }

    private static void syncTopFloraFlag(
            MacroCellAggregator.MacroCellGridSoa out, int dstIdx, boolean floraSplatted) {
        int cur = out.flags[dstIdx] & 0xFFFF;
        out.flags[dstIdx] =
                (short)
                        (floraSplatted
                                ? (cur | MacroCellAggregator.FLAG_FLORA_SPLATTED)
                                : (cur & ~MacroCellAggregator.FLAG_FLORA_SPLATTED));
    }

    private static void normalizeRimmedSoilSidesAtLod2Plus(
            MacroCellAggregator.MacroCellGridSoa out, int dstIdx) {
        int downMat = out.faceMat(dstIdx, 3);
        if (downMat == 0) {
            return;
        }
        boolean downTinted = out.isFaceTinted(dstIdx, 3);
        for (int d = 0; d < 6; d++) {
            if (d == 2 || d == 3) {
                continue;
            }
            if (MacroCellAggregator.shouldReplaceRimmedSoilSideWithBottom(
                    out, dstIdx, out.faceMat(dstIdx, d))) {
                out.setFaceMat(dstIdx, d, downMat);
                out.setFaceTinted(dstIdx, d, downTinted);
            }
        }
    }

    private static int resolveTintedSideColor(MacroCellAggregator.MacroCellGridSoa src, int ci) {
        int side = src.sideArgb[ci];
        if (!isWhiteRgb(side)) {
            return side;
        }
        int top = src.topArgb[ci];
        return (src.isFaceTinted(ci, 2) && !isWhiteRgb(top)) ? top : side;
    }

    private static int findFallbackNonWhiteTint(
            MacroCellAggregator.MacroCellGridSoa src,
            int[] idx8,
            boolean winnerFluid,
            boolean preferTop,
            int fallback) {
        for (int oct = 0; oct < 8; oct++) {
            int ci = idx8[oct];
            if (!src.isSolid(ci) || src.isFluid(ci) != winnerFluid) {
                continue;
            }
            if (preferTop && src.isFaceTinted(ci, 2) && !isWhiteRgb(src.topArgb[ci])) {
                return src.topArgb[ci];
            }
            if (!preferTop
                    && (src.faceTintMask(ci) & 0b111011) != 0
                    && !isWhiteRgb(src.sideArgb[ci])) {
                return src.sideArgb[ci];
            }
        }
        for (int oct = 0; oct < 8; oct++) {
            int ci = idx8[oct];
            if (!src.isSolid(ci) || src.isFluid(ci) != winnerFluid) {
                continue;
            }
            if (src.isFaceTinted(ci, 2) && !isWhiteRgb(src.topArgb[ci])) {
                return src.topArgb[ci];
            }
            if ((src.faceTintMask(ci) & 0b111011) != 0 && !isWhiteRgb(src.sideArgb[ci])) {
                return src.sideArgb[ci];
            }
        }
        return fallback;
    }

    private static boolean isWhiteRgb(int argb) {
        return (argb & 0x00FFFFFF) == 0x00FFFFFF;
    }
}
