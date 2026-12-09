package dev.voxelc.core.lod;

import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.streaming.VoxelSectionSnapshot;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import dev.voxelc.core.world.BlockStateFlagBit;
import java.util.Objects;

/**
 * Optical and geometric macro-voxel cell aggregator for Clipmap {@code LOD 1..3} ({@code FR-5}).
 *
 * <p>Downsamples fine {@code N×N×N} volumes ({@code N = 1 << lod}) into {@link MacroVoxelDownsampler.MacroCell}s
 * with mode voting, Beer-Lambert canopy survival, {@code topDrop4} surface alignment, real flora
 * coverage {@code w ∈ [0, 0.75]}, and {@code LOD 2..3} CPU Beer-Lambert water absorption.
 */
public final class MacroCellAggregator {

    private static final int MAX_VOTE_BUCKETS = 16;
    private static final float DEFAULT_FLUID_ALPHA = 0.74f;
    private static final float DEFAULT_FLUID_MEAN_LUMA = 0.72f;
    private static final double WATER_ABSORPTION_BETA = 0.22;
    private static final int DEEP_SEABED_FALLBACK_ARGB = 0xFF4A5044;

    private MacroCellAggregator() {
    }

    record GridBuildResult(MacroVoxelDownsampler.MacroCell[] grid, int cellsPerAxis, int cellDim, short visibilityMask) {
    }

    static GridBuildResult buildGrid(
            VoxelSectionSnapshot snapshot, int lod, BlockStateDescriptorTable descriptors,
            int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        int cellDim = 1 << lod;
        int cellsPerAxis = 16 / cellDim;
        int slice = cellDim * cellDim;
        int[] cellStates = new int[slice * cellDim];
        int[] aboveStates = new int[slice];
        MacroVoxelDownsampler.MacroCell[] grid = new MacroVoxelDownsampler.MacroCell[4096];
        int fullyOpaqueSolidCells = 0;

        for (int my = 0; my < cellsPerAxis; my++) {
            int baseY = my * cellDim;
            int aboveY = Math.min(16, baseY + cellDim);
            for (int mz = 0; mz < cellsPerAxis; mz++) {
                int baseZ = mz * cellDim;
                for (int mx = 0; mx < cellsPerAxis; mx++) {
                    int baseX = mx * cellDim;
                    if (!copyCellStates(snapshot, baseX, baseY, baseZ, cellDim, slice, cellStates)) {
                        continue;
                    }
                    copyAboveStates(snapshot, baseX, aboveY, baseZ, cellDim, aboveStates);
                    int waterDepth = 4;
                    int seabedRgb = DEEP_SEABED_FALLBACK_ARGB;
                    if (lod >= 2 && containsTranslucentFluid(cellStates, descriptors)) {
                        long depthAndBed = probeWaterColumn(snapshot, descriptors, baseX, baseY, baseZ, cellDim);
                        waterDepth = (int) (depthAndBed >>> 32);
                        seabedRgb = (int) depthAndBed;
                    }
                    MacroVoxelDownsampler.MacroCell cell = downsampleCell(
                            cellStates, aboveStates, cellDim, lod, descriptors,
                            grassTintArgb, foliageTintArgb, waterTintArgb, waterDepth, seabedRgb);
                    grid[(my << 8) | (mz << 4) | mx] = cell;
                    if (cell.solid() && !cell.isFluid() && !cell.isGlass() && cell.opacity() >= 0.99f) {
                        fullyOpaqueSolidCells++;
                    }
                }
            }
        }
        int totalCells = cellsPerAxis * cellsPerAxis * cellsPerAxis;
        short visMask = (fullyOpaqueSolidCells == totalCells)
                ? SectionVisibilityBuilder.NONE_VISIBLE
                : SectionVisibilityBuilder.ALL_VISIBLE;
        return new GridBuildResult(grid, cellsPerAxis, cellDim, visMask);
    }

    /** Evaluates optical survival, {@code topDrop4}, and flora splatting for a single {@code N×N×N} volume. */
    public static MacroVoxelDownsampler.MacroCell downsampleCell(
            int[] stateIds, int[] aboveStateIds, int cellDim, int lodLevel,
            BlockStateDescriptorTable descriptors, int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        return downsampleCell(stateIds, aboveStateIds, cellDim, lodLevel, descriptors,
                grassTintArgb, foliageTintArgb, waterTintArgb, 4, DEEP_SEABED_FALLBACK_ARGB);
    }

    static MacroVoxelDownsampler.MacroCell downsampleCell(
            int[] stateIds, int[] aboveStateIds, int cellDim, int lodLevel,
            BlockStateDescriptorTable descriptors, int grassTintArgb, int foliageTintArgb, int waterTintArgb,
            int waterDepthBlocks, int seabedRgb) {
        Objects.requireNonNull(stateIds, "stateIds");
        Objects.requireNonNull(descriptors, "descriptors");
        int n = Math.max(1, cellDim);
        CellAccum acc = new CellAccum(n);
        if (stateIds.length < acc.vol) {
            throw new IllegalArgumentException("stateIds length " + stateIds.length + " < " + acc.vol);
        }
        accumulateInteriorVoxels(acc, stateIds, lodLevel, descriptors, grassTintArgb, foliageTintArgb, waterTintArgb);
        boolean aboveHasFluid = accumulateAboveLayer(acc, aboveStateIds, descriptors, grassTintArgb);
        return resolveMacroCell(acc, lodLevel, grassTintArgb, foliageTintArgb, waterTintArgb,
                aboveHasFluid, waterDepthBlocks, seabedRgb);
    }

    /** Computes Beer-Lambert column-attenuated Stream-0 water tint using default vanilla water alpha/luma. */
    static int beerLambertWaterTint(int waterTintArgb, int seabedRgb, int waterDepthBlocks) {
        return beerLambertWaterTint(waterTintArgb, seabedRgb, waterDepthBlocks,
                DEFAULT_FLUID_ALPHA, DEFAULT_FLUID_MEAN_LUMA);
    }

    /** Computes Beer-Lambert column-attenuated Stream-0 fluid tint from real baked sprite alpha and mean luma. */
    static int beerLambertWaterTint(
            int waterTintArgb, int seabedRgb, int waterDepthBlocks, float fluidAlpha, float fluidMeanLuma) {
        float a = (fluidAlpha > 0.05f && fluidAlpha < 0.98f) ? fluidAlpha : DEFAULT_FLUID_ALPHA;
        float luma = Math.clamp(fluidMeanLuma > 0.05f ? fluidMeanLuma : DEFAULT_FLUID_MEAN_LUMA, 0.20f, 1.0f);
        float seabedAtten = (float) Math.exp(-WATER_ABSORPTION_BETA * Math.max(1, waterDepthBlocks));
        float sbScale = ((1.0f - a) * seabedAtten) / luma;
        int tr = (waterTintArgb >>> 16) & 0xFF, tg = (waterTintArgb >>> 8) & 0xFF, tb = waterTintArgb & 0xFF;
        int sr = (seabedRgb >>> 16) & 0xFF, sg = (seabedRgb >>> 8) & 0xFF, sb = seabedRgb & 0xFF;
        return packRgb(Math.round(a * tr + sbScale * sr),
                Math.round(a * tg + sbScale * sg),
                Math.round(a * tb + sbScale * sb));
    }

    private static boolean copyCellStates(
            VoxelSectionSnapshot snapshot, int baseX, int baseY, int baseZ, int cellDim, int slice, int[] outStates) {
        boolean any = false;
        for (int ly = 0; ly < cellDim; ly++) {
            for (int lz = 0; lz < cellDim; lz++) {
                int zOff = ly * slice + lz * cellDim;
                for (int lx = 0; lx < cellDim; lx++) {
                    int sid = snapshot.blockStateId(baseX + lx, baseY + ly, baseZ + lz);
                    outStates[zOff + lx] = sid;
                    any |= sid > 0;
                }
            }
        }
        return any;
    }

    private static void copyAboveStates(
            VoxelSectionSnapshot snapshot, int baseX, int aboveY, int baseZ, int cellDim, int[] outAbove) {
        for (int lz = 0; lz < cellDim; lz++) {
            for (int lx = 0; lx < cellDim; lx++) {
                outAbove[lz * cellDim + lx] = snapshot.blockStateId(baseX + lx, aboveY, baseZ + lz);
            }
        }
    }

    private static boolean containsTranslucentFluid(int[] stateIds, BlockStateDescriptorTable descriptors) {
        for (int sid : stateIds) {
            if (sid > 0) {
                int f = descriptors.flags(sid);
                if (BlockStateFlagBit.FLUID.isSet(f) && BlockStateFlagBit.TRANSLUCENT.isSet(f)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static long probeWaterColumn(
            VoxelSectionSnapshot snapshot, BlockStateDescriptorTable descriptors,
            int baseX, int baseY, int baseZ, int cellDim) {
        int sx = Math.clamp(baseX + (cellDim >> 1), 0, 15);
        int sz = Math.clamp(baseZ + (cellDim >> 1), 0, 15);
        int depth = 0, seabed = DEEP_SEABED_FALLBACK_ARGB;
        boolean hitFloor = false;
        for (int y = Math.min(15, baseY + cellDim - 1); y >= -1; y--) {
            int sid = snapshot.blockStateId(sx, y, sz);
            if (sid <= 0) {
                continue;
            }
            int flags = descriptors.flags(sid);
            if (BlockStateFlagBit.FLUID.isSet(flags)) {
                depth++;
            } else if (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags) || descriptors.opaqueRatio(sid) >= 0.45f) {
                seabed = descriptors.proxyArgb(sid);
                hitFloor = true;
                break;
            }
        }
        return (((long) Math.max(1, hitFloor ? depth : depth + 8)) << 32) | (seabed & 0xFFFFFFFFL);
    }

    private static final class VoteChannel {
        final int[] topMats = new int[MAX_VOTE_BUCKETS], sideMats = new int[MAX_VOTE_BUCKETS];
        final int[] weights = new int[MAX_VOTE_BUCKETS];
        final boolean[] tinted = new boolean[MAX_VOTE_BUCKETS], grassSide = new boolean[MAX_VOTE_BUCKETS];
        final boolean[] translucent = new boolean[MAX_VOTE_BUCKETS];
        int bucketCount, samples, topLayerCount, maxY = -1;
        double rSum, gSum, bSum, aSum, rawLumaSum;

        void record(int topMat, int sideMat, boolean isTinted, boolean hasGrassSide, int weight, int argb, int y, boolean topLayer) {
            record(topMat, sideMat, isTinted, hasGrassSide, false, weight, argb, argb, y, topLayer);
        }

        void record(int topMat, int sideMat, boolean isTinted, boolean hasGrassSide, boolean isTranslucent,
                    int weight, int argb, int rawArgb, int y, boolean topLayer) {
            samples++;
            if (y > maxY) {
                maxY = y;
            }
            if (topLayer) {
                topLayerCount++;
            }
            rSum += (argb >>> 16) & 0xFF;
            gSum += (argb >>> 8) & 0xFF;
            bSum += argb & 0xFF;
            aSum += (rawArgb >>> 24) & 0xFF;
            rawLumaSum += 0.2126 * ((rawArgb >>> 16) & 0xFF)
                    + 0.7152 * ((rawArgb >>> 8) & 0xFF)
                    + 0.0722 * (rawArgb & 0xFF);
            for (int i = 0; i < bucketCount; i++) {
                if (topMats[i] == topMat && sideMats[i] == sideMat) {
                    weights[i] += weight;
                    tinted[i] |= isTinted;
                    grassSide[i] |= hasGrassSide;
                    translucent[i] |= isTranslucent;
                    return;
                }
            }
            if (bucketCount < MAX_VOTE_BUCKETS) {
                int i = bucketCount++;
                topMats[i] = topMat;
                sideMats[i] = sideMat;
                weights[i] = weight;
                tinted[i] = isTinted;
                grassSide[i] = hasGrassSide;
                translucent[i] = isTranslucent;
            }
        }

        float avgAlphaNorm() {
            return (float) ((aSum / Math.max(1, samples)) / 255.0);
        }

        float avgRawLumaNorm() {
            return (float) ((rawLumaSum / Math.max(1, samples)) / 255.0);
        }

        int winner() {
            int best = -1, bestW = -1;
            for (int i = 0; i < bucketCount; i++) {
                if (weights[i] > bestW || (weights[i] == bestW && grassSide[i] && best >= 0 && !grassSide[best])) {
                    bestW = weights[i];
                    best = i;
                }
            }
            return best;
        }

        int avgArgb() {
            int denom = Math.max(1, samples);
            return packRgb((int) Math.round(rSum / denom), (int) Math.round(gSum / denom), (int) Math.round(bSum / denom));
        }
    }

    private static final class CellAccum {
        final int n, slice, vol;
        final int[] colVerticalCounts;
        final VoteChannel solid = new VoteChannel(), fluid = new VoteChannel();
        final VoteChannel canopy = new VoteChannel(), column = new VoteChannel();
        int glassCount, portalCount, staticBeCount, maxEmit, maxVerticalCol, maxSpecialY = -1;
        int specialTopMat, specialSideMat, specialArgb = 0xFF99CCFF;
        double sigmaTotal, floraWeightedSum, floraR, floraG, floraB, floraColorW;

        CellAccum(int n) {
            this.n = n;
            this.slice = n * n;
            this.vol = slice * n;
            this.colVerticalCounts = new int[slice];
        }

        void addFlora(int argb, float cov, float height) {
            double term = Math.max(0.12f, height) * Math.max(0.15f, cov);
            floraWeightedSum += term;
            floraR += ((argb >>> 16) & 0xFF) * term;
            floraG += ((argb >>> 8) & 0xFF) * term;
            floraB += (argb & 0xFF) * term;
            floraColorW += term;
        }
    }

    private static void accumulateInteriorVoxels(
            CellAccum acc, int[] stateIds, int lodLevel, BlockStateDescriptorTable descriptors,
            int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        for (int y = 0; y < acc.n; y++) {
            boolean topLayer = (y == acc.n - 1);
            for (int z = 0; z < acc.n; z++) {
                int zBase = y * acc.slice + z * acc.n;
                for (int x = 0; x < acc.n; x++) {
                    int sid = stateIds[zBase + x];
                    if (sid <= 0) {
                        continue;
                    }
                    int flags = descriptors.flags(sid);
                    if (!BlockStateFlagBit.AIR.isSet(flags)) {
                        classifyVoxel(acc, sid, flags, z * acc.n + x, y, topLayer, lodLevel,
                                descriptors, grassTintArgb, foliageTintArgb, waterTintArgb);
                    }
                }
            }
        }
    }

    private static void classifyVoxel(
            CellAccum acc, int sid, int flags, int colIdx, int y, boolean topLayer, int lodLevel,
            BlockStateDescriptorTable descriptors, int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        int emit = descriptors.lightEmission(sid);
        if (emit >= MacroVoxelDownsampler.NIGHT_VILLAGE_EMISSION_THRESHOLD && emit > acc.maxEmit) {
            acc.maxEmit = emit;
        }
        int topMat = descriptors.lodProxyMaterialId(sid);
        int sideMat = descriptors.sideProxyMaterialId(sid);
        if (sideMat == 0) {
            sideMat = topMat;
        }
        boolean tinted = BlockStateFlagBit.BIOME_TINTED.isSet(flags);
        int rawArgb = descriptors.proxyArgb(sid);

        if (BlockStateFlagBit.VERTICAL_COLUMN.isSet(flags)) {
            acc.maxVerticalCol = Math.max(acc.maxVerticalCol, ++acc.colVerticalCounts[colIdx]);
            acc.column.record(topMat, sideMat, tinted, false, 1,
                    tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, grassTintArgb) : rawArgb, y, topLayer);
        }
        if (BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags) || BlockStateFlagBit.GLASS_SHELL.isSet(flags)
                || (BlockStateFlagBit.STATIC_BE_PROXY.isSet(flags) && lodLevel >= 2)) {
            recordSpecialVoxel(acc, flags, topMat, sideMat, rawArgb, y);
        } else if (BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)) {
            acc.sigmaTotal += -Math.log(1.0 - Math.clamp(descriptors.opaqueRatio(sid), 0.15f, 0.99f));
            acc.canopy.record(topMat, sideMat, tinted, false, 1,
                    tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, foliageTintArgb) : rawArgb, y, topLayer);
        } else if (BlockStateFlagBit.FLUID.isSet(flags)) {
            boolean translucent = BlockStateFlagBit.TRANSLUCENT.isSet(flags);
            acc.fluid.record(topMat, sideMat, tinted, false, translucent, topLayer ? 2 : 1,
                    tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, waterTintArgb) : rawArgb,
                    rawArgb, y, topLayer);
        } else if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags) || BlockStateFlagBit.THIN_OVERLAY.isSet(flags)) {
            acc.addFlora(tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, grassTintArgb) : rawArgb,
                    descriptors.floraTopCoverage(sid), descriptors.floraAvgHeightBlocks(sid));
        } else if (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags) || descriptors.opaqueRatio(sid) >= 0.45f) {
            boolean grassSide = BlockStateFlagBit.GRASS_SIDE_OVERLAY.isSet(flags);
            acc.solid.record(topMat, sideMat, tinted, grassSide, (topLayer && grassSide) ? 2 : 1,
                    tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, grassTintArgb) : rawArgb, y, topLayer);
        }
    }

    private static void recordSpecialVoxel(CellAccum acc, int flags, int topMat, int sideMat, int rawArgb, int y) {
        acc.maxSpecialY = Math.max(acc.maxSpecialY, y);
        if (BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags)) {
            acc.portalCount++;
            acc.maxEmit = Math.max(acc.maxEmit, 11);
            acc.specialTopMat = topMat;
            acc.specialSideMat = sideMat;
            acc.specialArgb = rawArgb;
            return;
        }
        if (BlockStateFlagBit.GLASS_SHELL.isSet(flags)) {
            acc.glassCount++;
        } else {
            acc.staticBeCount++;
        }
        if (acc.specialTopMat == 0) {
            acc.specialTopMat = topMat;
            acc.specialSideMat = sideMat;
            acc.specialArgb = rawArgb;
        }
    }

    private static boolean accumulateAboveLayer(
            CellAccum acc, int[] aboveStateIds, BlockStateDescriptorTable descriptors, int grassTintArgb) {
        if (aboveStateIds == null || aboveStateIds.length < acc.slice) {
            return false;
        }
        boolean anyFluidAbove = false;
        for (int i = 0; i < acc.slice; i++) {
            int sid = aboveStateIds[i];
            if (sid <= 0) {
                continue;
            }
            int flags = descriptors.flags(sid);
            int emit = descriptors.lightEmission(sid);
            if (emit >= MacroVoxelDownsampler.NIGHT_VILLAGE_EMISSION_THRESHOLD && emit > acc.maxEmit) {
                acc.maxEmit = emit;
            }
            anyFluidAbove |= BlockStateFlagBit.FLUID.isSet(flags);
            if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags) || BlockStateFlagBit.THIN_OVERLAY.isSet(flags)) {
                int argb = descriptors.proxyArgb(sid);
                acc.addFlora(BlockStateFlagBit.BIOME_TINTED.isSet(flags)
                        ? MacroVoxelDownsampler.multiplyArgb(argb, grassTintArgb) : argb,
                        descriptors.floraTopCoverage(sid), descriptors.floraAvgHeightBlocks(sid));
            }
        }
        return anyFluidAbove;
    }

    private static MacroVoxelDownsampler.MacroCell resolveMacroCell(
            CellAccum acc, int lodLevel, int grassTintArgb, int foliageTintArgb, int waterTintArgb,
            boolean aboveHasFluid, int waterDepthBlocks, int seabedRgb) {
        int solidTotal = acc.solid.samples + acc.fluid.samples;
        float solidFill = (float) solidTotal / (float) acc.vol;
        float canopySurvival = (float) (1.0 - Math.exp(-acc.sigmaTotal / (double) acc.slice));
        float tau = MacroVoxelDownsampler.canopyThresholdForLod(lodLevel);

        if (acc.canopy.samples > 0 && canopySurvival >= tau && acc.canopy.samples > solidTotal) {
            return buildCanopyCell(acc, canopySurvival, foliageTintArgb);
        }
        if (solidFill >= 0.25f || acc.solid.samples >= acc.slice) {
            boolean preferFluid = acc.fluid.samples > 0 && !aboveHasFluid
                    && (acc.fluid.samples >= acc.solid.samples
                            || acc.fluid.topLayerCount > acc.solid.topLayerCount);
            if (preferFluid) {
                return buildFluidCell(acc, solidFill, lodLevel, waterTintArgb, aboveHasFluid, waterDepthBlocks, seabedRgb);
            }
            if (acc.solid.samples > 0) {
                return buildSolidCell(acc, solidFill, grassTintArgb);
            }
            return buildFluidCell(acc, solidFill, lodLevel, waterTintArgb, aboveHasFluid, waterDepthBlocks, seabedRgb);
        }
        if (acc.canopy.samples > 0 && canopySurvival >= tau) {
            return buildCanopyCell(acc, canopySurvival, foliageTintArgb);
        }
        if (acc.maxVerticalCol >= Math.max(1, acc.n / 2) && acc.column.samples > 0) {
            int w = acc.column.winner();
            float op = Math.clamp((float) acc.maxVerticalCol / (float) acc.n, 0.45f, 1.0f);
            return new MacroVoxelDownsampler.MacroCell(true, w >= 0 ? acc.column.topMats[w] : 0,
                    w >= 0 ? acc.column.sideMats[w] : 0, 0xFFFFFFFF, 0xFFFFFFFF, false, false, false,
                    2, acc.maxEmit, op, 1.0f - op * 0.5f, acc.column.avgArgb(), false, false, 0, false);
        }
        return resolveSpecialOrEmptyCell(acc);
    }

    private static MacroVoxelDownsampler.MacroCell buildCanopyCell(CellAccum acc, float canopySurvival, int foliageTintArgb) {
        int w = acc.canopy.winner();
        boolean tinted = w >= 0 && acc.canopy.tinted[w];
        int faceTint = tinted ? foliageTintArgb : 0xFFFFFFFF;
        int ao = Math.clamp(Math.round((1.0f - canopySurvival * 0.55f) * 3.0f), 1, 3);
        return new MacroVoxelDownsampler.MacroCell(true, w >= 0 ? acc.canopy.topMats[w] : 0,
                w >= 0 ? acc.canopy.sideMats[w] : 0, faceTint, faceTint, tinted, tinted, false, ao,
                acc.maxEmit, canopySurvival, 1.0f - canopySurvival * 0.7f, acc.canopy.avgArgb(), false, false,
                packCellDrop4(acc.n, acc.canopy.maxY, false), false);
    }

    private static MacroVoxelDownsampler.MacroCell buildFluidCell(
            CellAccum acc, float solidFill, int lodLevel, int waterTintArgb,
            boolean aboveHasFluid, int waterDepthBlocks, int seabedRgb) {
        int w = acc.fluid.winner();
        boolean tinted = w >= 0 && acc.fluid.tinted[w];
        boolean translucent = w >= 0 && acc.fluid.translucent[w];
        boolean exposedTop = (acc.fluid.maxY < acc.n - 1) || !aboveHasFluid;
        int faceTint = (tinted && translucent && lodLevel >= 2)
                ? beerLambertWaterTint(waterTintArgb, seabedRgb, waterDepthBlocks,
                        acc.fluid.avgAlphaNorm(), acc.fluid.avgRawLumaNorm())
                : (tinted ? waterTintArgb : 0xFFFFFFFF);
        float op = translucent ? Math.clamp(solidFill * 1.15f, 0.55f, 0.95f) : 1.0f;
        return new MacroVoxelDownsampler.MacroCell(true, w >= 0 ? acc.fluid.topMats[w] : 0,
                w >= 0 ? acc.fluid.sideMats[w] : 0, faceTint, faceTint, tinted, tinted, false, 3, acc.maxEmit,
                op, translucent ? (1.0f - op * 0.5f) : 0.0f, acc.fluid.avgArgb(), true, translucent,
                packCellDrop4(acc.n, acc.fluid.maxY, exposedTop), false);
    }

    private static MacroVoxelDownsampler.MacroCell buildSolidCell(CellAccum acc, float solidFill, int grassTintArgb) {
        int w = acc.solid.winner();
        boolean tinted = w >= 0 && (acc.solid.tinted[w] || acc.solid.grassSide[w]);
        int volumeAlbedo = acc.solid.avgArgb();
        int topColor = tinted ? grassTintArgb : 0xFFFFFFFF;
        int sideColor = topColor;
        boolean topTinted = tinted, splatted = false;

        double normFlora = acc.floraWeightedSum / (double) acc.slice;
        if (normFlora > 1e-4 && acc.floraColorW > 1e-6) {
            float cov = Math.clamp((float) (1.0 - Math.exp(-MacroVoxelDownsampler.FLORA_SPLAT_KAPPA * normFlora)), 0.0f, 0.75f);
            int fArgb = packRgb((int) Math.round(acc.floraR / acc.floraColorW),
                    (int) Math.round(acc.floraG / acc.floraColorW), (int) Math.round(acc.floraB / acc.floraColorW));
            volumeAlbedo = MacroVoxelDownsampler.lerpArgb(volumeAlbedo, fArgb, cov);
            if (cov >= 0.08f) {
                int covAlpha = Math.clamp(Math.round(cov * 255.0f), 1, 191);
                topColor = (covAlpha << 24) | ((topTinted ? volumeAlbedo : fArgb) & 0x00FFFFFF);
                topTinted = true;
                splatted = true;
            }
        }
        float op = Math.clamp(solidFill * 1.25f, 0.5f, 1.0f);
        return new MacroVoxelDownsampler.MacroCell(true, w >= 0 ? acc.solid.topMats[w] : 0,
                w >= 0 ? acc.solid.sideMats[w] : 0, topColor, sideColor, topTinted, tinted, splatted,
                3, acc.maxEmit, op, 1.0f - op * 0.8f, volumeAlbedo, false, false,
                packCellDrop4(acc.n, acc.solid.maxY, false), false);
    }

    private static MacroVoxelDownsampler.MacroCell resolveSpecialOrEmptyCell(CellAccum acc) {
        boolean isGlass = acc.portalCount == 0 && acc.glassCount >= Math.max(1, acc.slice / 2);
        if (acc.portalCount > 0 || isGlass || acc.staticBeCount >= Math.max(1, acc.vol / 4)) {
            float op = acc.portalCount > 0 ? 0.95f : 0.60f;
            return new MacroVoxelDownsampler.MacroCell(true, acc.specialTopMat, acc.specialSideMat,
                    0xFFFFFFFF, 0xFFFFFFFF, false, false, false, 3, acc.maxEmit, op, 1.0f - op * 0.4f,
                    acc.specialArgb, false, false, packCellDrop4(acc.n, acc.maxSpecialY, false), isGlass);
        }
        if (acc.maxEmit >= MacroVoxelDownsampler.NIGHT_VILLAGE_EMISSION_THRESHOLD) {
            return new MacroVoxelDownsampler.MacroCell(false, 0, 0, 0xFFFFFFFF, 0xFFFFFFFF, false, false, false,
                    3, acc.maxEmit, 0.15f, 1.0f, 0xFFFFD88A, false, false, 0, false);
        }
        return MacroVoxelDownsampler.MacroCell.EMPTY;
    }

    private static int packCellDrop4(int cellDim, int maxFilledY, boolean fluidInset) {
        int clampedMax = maxFilledY >= 0 ? Math.min(maxFilledY, cellDim - 1) : (cellDim - 1);
        return QuadData.packTopDrop4(Math.clamp((cellDim - 1) - clampedMax, 0, 7), fluidInset);
    }

    static int packRgb(int r, int g, int b) {
        return 0xFF000000 | (Math.clamp(r, 0, 255) << 16) | (Math.clamp(g, 0, 255) << 8) | Math.clamp(b, 0, 255);
    }
}
