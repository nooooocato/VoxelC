package dev.voxelc.core.lod;

import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.streaming.VoxelSectionSnapshot;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import dev.voxelc.core.world.BlockStateFlagBit;
import java.util.Arrays;
import java.util.Objects;

/**
 * Zero-allocation thread-local flat-SoA optical and geometric macro-voxel cell aggregator for
 * Clipmap {@code LOD 1..3} ({@code FR-5}), plus {@code ~8 KB} L1d {@code LOD 1 (8^3) -> LOD 2 (4^3)}
 * {@code 2×2×2} folding preserving {@code min(topDrop4)} and {@code max(exposedWaterTopSky)}.
 */
public final class MacroCellAggregator {

    private static final int MAX_VOTE_BUCKETS = 16;
    private static final float DEFAULT_FLUID_ALPHA = 0.74f;
    private static final float DEFAULT_FLUID_MEAN_LUMA = 0.72f;
    private static final double WATER_ABSORPTION_BETA = 0.22;
    private static final int DEEP_SEABED_FALLBACK_ARGB = 0xFF4A5044;

    static final int FLAG_SOLID = 1;
    static final int FLAG_TOP_TINTED = 1 << 1;
    static final int FLAG_SIDE_TINTED = 1 << 2;
    static final int FLAG_FLORA_SPLATTED = 1 << 3;
    static final int FLAG_FLUID = 1 << 4;
    static final int FLAG_TRANSLUCENT_FLUID = 1 << 5;
    static final int FLAG_GLASS = 1 << 6;
    static final int FLAG_EXPOSED_WATER_TOP = 1 << 7;

    private static final ThreadLocal<MacroScratch> SCRATCH = ThreadLocal.withInitial(MacroScratch::new);

    private MacroCellAggregator() {
    }

    /**
     * Reusable flat primitive SoA grid for {@code LOD 1..3} ({@code <= 512} cells = {@code ~15 KB};
     * {@code LOD 2} {@code 64} cells = {@code ~2 KB} L1d resident).
     */
    static final class MacroCellGridSoa {
        final byte[] flags;
        final int[] topMat;
        final int[] sideMat;
        final int[] topArgb;
        final int[] sideArgb;
        final int[] volumeAlbedo;
        final byte[] porosityAo;
        final byte[] emittedLight;
        final byte[] topDrop4;
        final byte[] exposedWaterTopSky;
        final float[] opacity;
        final float[] skyVis;
        final float[] fluidAlphaNorm;
        final float[] fluidLumaNorm;

        int cellsPerAxis;
        int cellDim;
        int lodLevel;
        int maxEmittedLight;
        short visibilityMask = SectionVisibilityBuilder.ALL_VISIBLE;

        MacroCellGridSoa(int maxCells) {
            this.flags = new byte[maxCells];
            this.topMat = new int[maxCells];
            this.sideMat = new int[maxCells];
            this.topArgb = new int[maxCells];
            this.sideArgb = new int[maxCells];
            this.volumeAlbedo = new int[maxCells];
            this.porosityAo = new byte[maxCells];
            this.emittedLight = new byte[maxCells];
            this.topDrop4 = new byte[maxCells];
            this.exposedWaterTopSky = new byte[maxCells];
            this.opacity = new float[maxCells];
            this.skyVis = new float[maxCells];
            this.fluidAlphaNorm = new float[maxCells];
            this.fluidLumaNorm = new float[maxCells];
        }

        void reset(int lodLevel, int cellsPerAxis, int cellDim) {
            this.lodLevel = lodLevel;
            this.cellsPerAxis = cellsPerAxis;
            this.cellDim = cellDim;
            this.maxEmittedLight = 0;
            this.visibilityMask = SectionVisibilityBuilder.ALL_VISIBLE;
            int total = cellsPerAxis * cellsPerAxis * cellsPerAxis;
            Arrays.fill(flags, 0, total, (byte) 0);
            Arrays.fill(emittedLight, 0, total, (byte) 0);
            Arrays.fill(exposedWaterTopSky, 0, total, (byte) 0);
        }

        int index(int x, int y, int z) {
            int d = cellsPerAxis;
            return (y * d + z) * d + x;
        }

        boolean isSolid(int idx) { return (flags[idx] & FLAG_SOLID) != 0; }
        boolean isTopTinted(int idx) { return (flags[idx] & FLAG_TOP_TINTED) != 0; }
        boolean isSideTinted(int idx) { return (flags[idx] & FLAG_SIDE_TINTED) != 0; }
        boolean isFloraSplatted(int idx) { return (flags[idx] & FLAG_FLORA_SPLATTED) != 0; }
        boolean isFluid(int idx) { return (flags[idx] & FLAG_FLUID) != 0; }
        boolean isTranslucentFluid(int idx) { return (flags[idx] & FLAG_TRANSLUCENT_FLUID) != 0; }
        boolean isGlass(int idx) { return (flags[idx] & FLAG_GLASS) != 0; }
        boolean hasExposedWaterTop(int idx) { return (flags[idx] & FLAG_EXPOSED_WATER_TOP) != 0; }
        int topDrop4(int idx) { return topDrop4[idx] & 0xF; }
        int exposedWaterTopSky(int idx) { return exposedWaterTopSky[idx] & 0xF; }
        int emittedLight(int idx) { return emittedLight[idx] & 0xF; }
        int porosityAo(int idx) { return porosityAo[idx] & 3; }

        void setCell(
                int idx, int cellFlags, int topM, int sideM, int topC, int sideC, int volAlbedo,
                int ao, int emit, int drop4, int waterTopSky, float op, float sv, float fAlpha, float fLuma) {
            flags[idx] = (byte) cellFlags;
            topMat[idx] = topM;
            sideMat[idx] = sideM;
            topArgb[idx] = topC;
            sideArgb[idx] = sideC;
            volumeAlbedo[idx] = volAlbedo;
            porosityAo[idx] = (byte) (ao & 3);
            emittedLight[idx] = (byte) (emit & 0xF);
            topDrop4[idx] = (byte) (drop4 & 0xF);
            exposedWaterTopSky[idx] = (byte) (waterTopSky & 0xF);
            opacity[idx] = op;
            skyVis[idx] = sv;
            fluidAlphaNorm[idx] = fAlpha;
            fluidLumaNorm[idx] = fLuma;
            if (emit > maxEmittedLight) {
                maxEmittedLight = emit;
            }
        }

        MacroVoxelDownsampler.MacroCell toRecord(int idx) {
            int f = flags[idx] & 0xFF;
            if ((f & FLAG_SOLID) == 0 && (emittedLight[idx] & 0xF) == 0) {
                return MacroVoxelDownsampler.MacroCell.EMPTY;
            }
            return new MacroVoxelDownsampler.MacroCell(
                    (f & FLAG_SOLID) != 0, topMat[idx], sideMat[idx], topArgb[idx], sideArgb[idx],
                    (f & FLAG_TOP_TINTED) != 0, (f & FLAG_SIDE_TINTED) != 0, (f & FLAG_FLORA_SPLATTED) != 0,
                    porosityAo[idx] & 3, emittedLight[idx] & 0xF, opacity[idx], skyVis[idx], volumeAlbedo[idx],
                    (f & FLAG_FLUID) != 0, (f & FLAG_TRANSLUCENT_FLUID) != 0, topDrop4[idx] & 0xF, (f & FLAG_GLASS) != 0);
        }
    }

    private static final class MacroScratch {
        final int[] cellStates = new int[512];
        final int[] aboveStates = new int[64];
        final CellAccum accum = new CellAccum();
        final MacroCellGridSoa primaryGrid = new MacroCellGridSoa(512);
        final MacroCellGridSoa lod2FoldGrid = new MacroCellGridSoa(64);
        final MacroCellGridSoa singleCellScratch = new MacroCellGridSoa(1);
    }

    /**
     * Builds a flat primitive SoA macro grid for {@code lod ∈ [1..3]} directly into the thread-local
     * scratchpad ({@code 0 B} steady-state heap allocation).
     */
    static MacroCellGridSoa buildGridSoaIntoScratch(
            VoxelSectionSnapshot snapshot, int lod, BlockStateDescriptorTable descriptors,
            int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        int clampedLod = Math.clamp(lod, 1, 3);
        int cellDim = 1 << clampedLod;
        int cellsPerAxis = 16 / cellDim;
        int slice = cellDim * cellDim;
        MacroScratch scratch = SCRATCH.get();
        MacroCellGridSoa grid = scratch.primaryGrid;
        grid.reset(clampedLod, cellsPerAxis, cellDim);
        int[] cellStates = scratch.cellStates;
        int[] aboveStates = scratch.aboveStates;
        int vol = slice * cellDim;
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
                    if (clampedLod >= 2 && containsTranslucentFluid(cellStates, vol, descriptors)) {
                        long depthAndBed = probeWaterColumn(snapshot, descriptors, baseX, baseY, baseZ, cellDim);
                        waterDepth = (int) (depthAndBed >>> 32);
                        seabedRgb = (int) depthAndBed;
                    }
                    int cellIdx = grid.index(mx, my, mz);
                    downsampleCellIntoSoa(
                            scratch.accum, cellStates, aboveStates, cellDim, clampedLod, descriptors,
                            grassTintArgb, foliageTintArgb, waterTintArgb, waterDepth, seabedRgb,
                            grid, cellIdx);
                    if (grid.isFluid(cellIdx) && grid.hasExposedWaterTop(cellIdx)) {
                        int topSky = sampleWaterTopSky(snapshot, baseX, baseY, baseZ, cellDim, grid.topDrop4(cellIdx));
                        grid.exposedWaterTopSky[cellIdx] = (byte) topSky;
                    }
                    if (grid.isSolid(cellIdx) && !grid.isFluid(cellIdx) && !grid.isGlass(cellIdx)
                            && grid.opacity[cellIdx] >= 0.99f) {
                        fullyOpaqueSolidCells++;
                    }
                }
            }
        }
        int totalCells = cellsPerAxis * cellsPerAxis * cellsPerAxis;
        grid.visibilityMask = (fullyOpaqueSolidCells == totalCells)
                ? SectionVisibilityBuilder.NONE_VISIBLE
                : SectionVisibilityBuilder.ALL_VISIBLE;
        return grid;
    }

    /**
     * Folds a {@code LOD 1 (8^3)} SoA grid into a {@code LOD 2 (4^3)} SoA grid strictly in L1d
     * ({@code 0 B} steady-state heap allocation), preserving {@code min(topDrop4)} ({@code 0.000m}
     * sea level) and {@code max(exposedWaterTopSky)} plus Stream-0 Beer-Lambert water color.
     */
    static MacroCellGridSoa foldLod1ToLod2IntoScratch(
            MacroCellGridSoa lod1, VoxelSectionSnapshot snapshot,
            BlockStateDescriptorTable descriptors, int waterTintArgb) {
        MacroCellGridSoa out = SCRATCH.get().lod2FoldGrid;
        out.reset(2, 4, 4);
        int fullyOpaqueSolidCells = 0;

        for (int cy = 0; cy < 4; cy++) {
            for (int cz = 0; cz < 4; cz++) {
                for (int cx = 0; cx < 4; cx++) {
                    int dstIdx = out.index(cx, cy, cz);
                    foldSingle2x2x2Cell(lod1, out, dstIdx, cx, cy, cz, snapshot, descriptors, waterTintArgb);
                    if (out.isSolid(dstIdx) && !out.isFluid(dstIdx) && !out.isGlass(dstIdx)
                            && out.opacity[dstIdx] >= 0.99f) {
                        fullyOpaqueSolidCells++;
                    }
                }
            }
        }
        out.visibilityMask = (fullyOpaqueSolidCells == 64)
                ? SectionVisibilityBuilder.NONE_VISIBLE
                : SectionVisibilityBuilder.ALL_VISIBLE;
        return out;
    }

    private static void foldSingle2x2x2Cell(
            MacroCellGridSoa lod1, MacroCellGridSoa out, int dstIdx,
            int cx, int cy, int cz, VoxelSectionSnapshot snapshot,
            BlockStateDescriptorTable descriptors, int waterTintArgb) {
        int bx = cx << 1, by = cy << 1, bz = cz << 1;
        int solidCount = 0, fluidCount = 0, transFluidCount = 0, glassCount = 0;
        int fluidTopCount = 0, solidTopCount = 0;
        int maxEmit = 0, maxWaterTopSky = 0;
        boolean anyExposedWaterTop = false;
        int minFluidDrop = 7, minSolidDrop = 7, minGlassDrop = 7;
        boolean fluidInsetOnMin = false;

        int repFluidIdx = -1, repSolidIdx = -1, repGlassIdx = -1;
        float opSum = 0.0f, svSum = 0.0f, fluidAlphaSum = 0.0f, fluidLumaSum = 0.0f;

        for (int dy = 1; dy >= 0; dy--) {
            int dropBias = dy == 1 ? 0 : 2;
            for (int dz = 0; dz < 2; dz++) {
                for (int dx = 0; dx < 2; dx++) {
                    int sIdx = lod1.index(bx + dx, by + dy, bz + dz);
                    int emit = lod1.emittedLight(sIdx);
                    if (emit > maxEmit) {
                        maxEmit = emit;
                    }
                    if (!lod1.isSolid(sIdx)) {
                        continue;
                    }
                    opSum += lod1.opacity[sIdx];
                    svSum += lod1.skyVis[sIdx];
                    int drop4 = lod1.topDrop4(sIdx);
                    int localDrop = Math.min(7, dropBias + (drop4 & 7));

                    if (lod1.isFluid(sIdx)) {
                        fluidCount++;
                        if (dy == 1) {
                            fluidTopCount++;
                        }
                        if (lod1.isTranslucentFluid(sIdx)) {
                            transFluidCount++;
                        }
                        fluidAlphaSum += lod1.fluidAlphaNorm[sIdx];
                        fluidLumaSum += lod1.fluidLumaNorm[sIdx];
                        if (lod1.hasExposedWaterTop(sIdx)) {
                            anyExposedWaterTop = true;
                            int wSky = lod1.exposedWaterTopSky(sIdx);
                            if (wSky > maxWaterTopSky) {
                                maxWaterTopSky = wSky;
                            }
                        }
                        if (localDrop < minFluidDrop) {
                            minFluidDrop = localDrop;
                            fluidInsetOnMin = (drop4 & 8) != 0;
                            repFluidIdx = sIdx;
                        } else if (localDrop == minFluidDrop) {
                            fluidInsetOnMin |= (drop4 & 8) != 0;
                            if (repFluidIdx < 0) {
                                repFluidIdx = sIdx;
                            }
                        }
                    } else if (lod1.isGlass(sIdx)) {
                        glassCount++;
                        if (localDrop < minGlassDrop) {
                            minGlassDrop = localDrop;
                            repGlassIdx = sIdx;
                        }
                    } else {
                        solidCount++;
                        if (dy == 1) {
                            solidTopCount++;
                        }
                        if (localDrop < minSolidDrop) {
                            minSolidDrop = localDrop;
                            repSolidIdx = sIdx;
                        }
                    }
                }
            }
        }

        int totalPopulated = solidCount + fluidCount + glassCount;
        if (totalPopulated == 0) {
            if (maxEmit >= MacroVoxelDownsampler.NIGHT_VILLAGE_EMISSION_THRESHOLD) {
                out.setCell(dstIdx, 0, 0, 0, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFD88A,
                        3, maxEmit, 0, 0, 0.15f, 1.0f, 0f, 0f);
            }
            return;
        }

        boolean chooseFluid = fluidCount > 0 && (fluidCount >= solidCount || fluidTopCount > solidTopCount);
        if (chooseFluid && repFluidIdx >= 0) {
            boolean tinted = lod1.isTopTinted(repFluidIdx);
            boolean translucent = transFluidCount > 0;
            float avgAlpha = fluidAlphaSum / fluidCount;
            float avgLuma = fluidLumaSum / fluidCount;
            int faceTint = lod1.topArgb[repFluidIdx];
            if (tinted && translucent) {
                long depthAndBed = snapshot != null && descriptors != null
                        ? probeWaterColumn(snapshot, descriptors, cx * 4, cy * 4, cz * 4, 4)
                        : ((4L << 32) | (DEEP_SEABED_FALLBACK_ARGB & 0xFFFFFFFFL));
                faceTint = beerLambertWaterTint(
                        waterTintArgb, (int) depthAndBed, (int) (depthAndBed >>> 32), avgAlpha, avgLuma);
            }
            int cellFlags = FLAG_SOLID | FLAG_FLUID
                    | (tinted ? (FLAG_TOP_TINTED | FLAG_SIDE_TINTED) : 0)
                    | (translucent ? FLAG_TRANSLUCENT_FLUID : 0)
                    | (anyExposedWaterTop ? FLAG_EXPOSED_WATER_TOP : 0);
            int drop4 = QuadData.packTopDrop4(minFluidDrop, fluidInsetOnMin);
            float op = Math.clamp(opSum / 8.0f * 1.15f, 0.55f, translucent ? 0.95f : 1.0f);
            out.setCell(dstIdx, cellFlags, lod1.topMat[repFluidIdx], lod1.sideMat[repFluidIdx],
                    faceTint, faceTint, lod1.volumeAlbedo[repFluidIdx], 3, maxEmit, drop4, maxWaterTopSky,
                    op, translucent ? (1.0f - op * 0.5f) : 0.0f, avgAlpha, avgLuma);
            return;
        }
        if (solidCount > 0 && repSolidIdx >= 0) {
            int cellFlags = FLAG_SOLID
                    | (lod1.isTopTinted(repSolidIdx) ? FLAG_TOP_TINTED : 0)
                    | (lod1.isSideTinted(repSolidIdx) ? FLAG_SIDE_TINTED : 0)
                    | (lod1.isFloraSplatted(repSolidIdx) ? FLAG_FLORA_SPLATTED : 0);
            float op = solidCount >= 4 ? Math.clamp(opSum / solidCount, 0.5f, 1.0f)
                    : Math.clamp((solidCount / 8.0f) * 1.25f, 0.5f, 1.0f);
            out.setCell(dstIdx, cellFlags, lod1.topMat[repSolidIdx], lod1.sideMat[repSolidIdx],
                    lod1.topArgb[repSolidIdx], lod1.sideArgb[repSolidIdx], lod1.volumeAlbedo[repSolidIdx],
                    lod1.porosityAo(repSolidIdx), maxEmit, QuadData.packTopDrop4(minSolidDrop, false), 0,
                    op, Math.clamp(svSum / totalPopulated, 0.0f, 1.0f), 0f, 0f);
            return;
        }
        if (glassCount > 0 && repGlassIdx >= 0) {
            out.setCell(dstIdx, FLAG_SOLID | FLAG_GLASS, lod1.topMat[repGlassIdx], lod1.sideMat[repGlassIdx],
                    0xFFFFFFFF, 0xFFFFFFFF, lod1.volumeAlbedo[repGlassIdx],
                    3, maxEmit, QuadData.packTopDrop4(minGlassDrop, false), 0, 0.60f, 0.76f, 0f, 0f);
        }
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
        MacroScratch scratch = SCRATCH.get();
        scratch.singleCellScratch.reset(lodLevel, 1, Math.max(1, cellDim));
        downsampleCellIntoSoa(
                scratch.accum, stateIds, aboveStateIds, cellDim, lodLevel, descriptors,
                grassTintArgb, foliageTintArgb, waterTintArgb, waterDepthBlocks, seabedRgb,
                scratch.singleCellScratch, 0);
        return scratch.singleCellScratch.toRecord(0);
    }

    private static void downsampleCellIntoSoa(
            CellAccum acc, int[] stateIds, int[] aboveStateIds, int cellDim, int lodLevel,
            BlockStateDescriptorTable descriptors, int grassTintArgb, int foliageTintArgb, int waterTintArgb,
            int waterDepthBlocks, int seabedRgb, MacroCellGridSoa outGrid, int dstIdx) {
        int n = Math.max(1, cellDim);
        acc.reset(n);
        if (stateIds.length < acc.vol) {
            throw new IllegalArgumentException("stateIds length " + stateIds.length + " < " + acc.vol);
        }
        accumulateInteriorVoxels(acc, stateIds, lodLevel, descriptors, grassTintArgb, foliageTintArgb, waterTintArgb);
        boolean aboveHasFluid = accumulateAboveLayer(acc, aboveStateIds, descriptors, grassTintArgb);
        resolveMacroCellIntoSoa(acc, lodLevel, grassTintArgb, foliageTintArgb, waterTintArgb,
                aboveHasFluid, waterDepthBlocks, seabedRgb, outGrid, dstIdx);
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

    private static int sampleWaterTopSky(
            VoxelSectionSnapshot snapshot, int baseX, int baseY, int baseZ, int cellDim, int drop4) {
        int half = cellDim >> 1;
        int sx = Math.clamp(baseX + half, -1, 16);
        int sy = Math.clamp(baseY + cellDim - (drop4 & 7), -1, 16);
        int sz = Math.clamp(baseZ + half, -1, 16);
        int s0 = (snapshot.packedLight(sx, sy, sz) >>> 4) & 0xF;
        int s1 = (snapshot.packedLight(sx, Math.clamp(sy + 1, -1, 16), sz) >>> 4) & 0xF;
        return Math.max(s0, s1);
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

    private static boolean containsTranslucentFluid(int[] stateIds, int len, BlockStateDescriptorTable descriptors) {
        for (int i = 0; i < len; i++) {
            int sid = stateIds[i];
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

        void reset() {
            bucketCount = 0;
            samples = 0;
            topLayerCount = 0;
            maxY = -1;
            rSum = 0.0;
            gSum = 0.0;
            bSum = 0.0;
            aSum = 0.0;
            rawLumaSum = 0.0;
        }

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

        float avgAlphaNorm() { return (float) ((aSum / Math.max(1, samples)) / 255.0); }
        float avgRawLumaNorm() { return (float) ((rawLumaSum / Math.max(1, samples)) / 255.0); }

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
        int n, slice, vol;
        int[] colVerticalCounts = new int[64];
        final VoteChannel solid = new VoteChannel(), fluid = new VoteChannel();
        final VoteChannel canopy = new VoteChannel(), column = new VoteChannel();
        int glassCount, portalCount, staticBeCount, maxEmit, maxVerticalCol, maxSpecialY;
        int specialTopMat, specialSideMat, specialArgb;
        double sigmaTotal, floraWeightedSum, floraR, floraG, floraB, floraColorW;

        void reset(int cellDim) {
            this.n = cellDim;
            this.slice = cellDim * cellDim;
            this.vol = slice * cellDim;
            if (colVerticalCounts.length < slice) {
                colVerticalCounts = new int[slice];
            } else {
                Arrays.fill(colVerticalCounts, 0, slice, 0);
            }
            solid.reset();
            fluid.reset();
            canopy.reset();
            column.reset();
            glassCount = 0;
            portalCount = 0;
            staticBeCount = 0;
            maxEmit = 0;
            maxVerticalCol = 0;
            maxSpecialY = -1;
            specialTopMat = 0;
            specialSideMat = 0;
            specialArgb = 0xFF99CCFF;
            sigmaTotal = 0.0;
            floraWeightedSum = 0.0;
            floraR = 0.0;
            floraG = 0.0;
            floraB = 0.0;
            floraColorW = 0.0;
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

    private static void resolveMacroCellIntoSoa(
            CellAccum acc, int lodLevel, int grassTintArgb, int foliageTintArgb, int waterTintArgb,
            boolean aboveHasFluid, int waterDepthBlocks, int seabedRgb, MacroCellGridSoa out, int idx) {
        int solidTotal = acc.solid.samples + acc.fluid.samples;
        float solidFill = (float) solidTotal / (float) acc.vol;
        float canopySurvival = (float) (1.0 - Math.exp(-acc.sigmaTotal / (double) acc.slice));
        float tau = MacroVoxelDownsampler.canopyThresholdForLod(lodLevel);

        if (acc.canopy.samples > 0 && canopySurvival >= tau && acc.canopy.samples > solidTotal) {
            writeCanopyCell(acc, canopySurvival, foliageTintArgb, out, idx);
            return;
        }
        if (solidFill >= 0.25f || acc.solid.samples >= acc.slice) {
            boolean preferFluid = acc.fluid.samples > 0 && !aboveHasFluid
                    && (acc.fluid.samples >= acc.solid.samples
                            || acc.fluid.topLayerCount > acc.solid.topLayerCount);
            if (preferFluid) {
                writeFluidCell(acc, solidFill, lodLevel, waterTintArgb, aboveHasFluid, waterDepthBlocks, seabedRgb, out, idx);
                return;
            }
            if (acc.solid.samples > 0) {
                writeSolidCell(acc, solidFill, grassTintArgb, out, idx);
                return;
            }
            writeFluidCell(acc, solidFill, lodLevel, waterTintArgb, aboveHasFluid, waterDepthBlocks, seabedRgb, out, idx);
            return;
        }
        if (acc.canopy.samples > 0 && canopySurvival >= tau) {
            writeCanopyCell(acc, canopySurvival, foliageTintArgb, out, idx);
            return;
        }
        if (acc.maxVerticalCol >= Math.max(1, acc.n / 2) && acc.column.samples > 0) {
            int w = acc.column.winner();
            float op = Math.clamp((float) acc.maxVerticalCol / (float) acc.n, 0.45f, 1.0f);
            out.setCell(idx, FLAG_SOLID, w >= 0 ? acc.column.topMats[w] : 0, w >= 0 ? acc.column.sideMats[w] : 0,
                    0xFFFFFFFF, 0xFFFFFFFF, acc.column.avgArgb(), 2, acc.maxEmit, 0, 0, op, 1.0f - op * 0.5f, 0f, 0f);
            return;
        }
        boolean isGlass = acc.portalCount == 0 && acc.glassCount >= Math.max(1, acc.slice / 2);
        if (acc.portalCount > 0 || isGlass || acc.staticBeCount >= Math.max(1, acc.vol / 4)) {
            float op = acc.portalCount > 0 ? 0.95f : 0.60f;
            out.setCell(idx, FLAG_SOLID | (isGlass ? FLAG_GLASS : 0),
                    acc.specialTopMat, acc.specialSideMat, 0xFFFFFFFF, 0xFFFFFFFF, acc.specialArgb,
                    3, acc.maxEmit, packCellDrop4(acc.n, acc.maxSpecialY, false), 0, op, 1.0f - op * 0.4f, 0f, 0f);
            return;
        }
        if (acc.maxEmit >= MacroVoxelDownsampler.NIGHT_VILLAGE_EMISSION_THRESHOLD) {
            out.setCell(idx, 0, 0, 0, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFD88A, 3, acc.maxEmit, 0, 0, 0.15f, 1.0f, 0f, 0f);
        }
    }

    private static void writeCanopyCell(
            CellAccum acc, float canopySurvival, int foliageTintArgb, MacroCellGridSoa out, int idx) {
        int w = acc.canopy.winner();
        boolean tinted = w >= 0 && acc.canopy.tinted[w];
        int faceTint = tinted ? foliageTintArgb : 0xFFFFFFFF;
        int ao = Math.clamp(Math.round((1.0f - canopySurvival * 0.55f) * 3.0f), 1, 3);
        int cellFlags = FLAG_SOLID | (tinted ? (FLAG_TOP_TINTED | FLAG_SIDE_TINTED) : 0);
        out.setCell(idx, cellFlags, w >= 0 ? acc.canopy.topMats[w] : 0, w >= 0 ? acc.canopy.sideMats[w] : 0,
                faceTint, faceTint, acc.canopy.avgArgb(), ao, acc.maxEmit,
                packCellDrop4(acc.n, acc.canopy.maxY, false), 0, canopySurvival, 1.0f - canopySurvival * 0.7f, 0f, 0f);
    }

    private static void writeFluidCell(
            CellAccum acc, float solidFill, int lodLevel, int waterTintArgb,
            boolean aboveHasFluid, int waterDepthBlocks, int seabedRgb, MacroCellGridSoa out, int idx) {
        int w = acc.fluid.winner();
        boolean tinted = w >= 0 && acc.fluid.tinted[w];
        boolean translucent = w >= 0 && acc.fluid.translucent[w];
        boolean exposedTop = (acc.fluid.maxY < acc.n - 1) || !aboveHasFluid;
        float alphaNorm = acc.fluid.avgAlphaNorm();
        float lumaNorm = acc.fluid.avgRawLumaNorm();
        int faceTint = (tinted && translucent && lodLevel >= 2)
                ? beerLambertWaterTint(waterTintArgb, seabedRgb, waterDepthBlocks, alphaNorm, lumaNorm)
                : (tinted ? waterTintArgb : 0xFFFFFFFF);
        float op = translucent ? Math.clamp(solidFill * 1.15f, 0.55f, 0.95f) : 1.0f;
        int cellFlags = FLAG_SOLID | FLAG_FLUID
                | (tinted ? (FLAG_TOP_TINTED | FLAG_SIDE_TINTED) : 0)
                | (translucent ? FLAG_TRANSLUCENT_FLUID : 0)
                | (exposedTop ? FLAG_EXPOSED_WATER_TOP : 0);
        out.setCell(idx, cellFlags, w >= 0 ? acc.fluid.topMats[w] : 0, w >= 0 ? acc.fluid.sideMats[w] : 0,
                faceTint, faceTint, acc.fluid.avgArgb(), 3, acc.maxEmit,
                packCellDrop4(acc.n, acc.fluid.maxY, exposedTop), 0, op,
                translucent ? (1.0f - op * 0.5f) : 0.0f, alphaNorm, lumaNorm);
    }

    private static void writeSolidCell(
            CellAccum acc, float solidFill, int grassTintArgb, MacroCellGridSoa out, int idx) {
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
        int cellFlags = FLAG_SOLID | (topTinted ? FLAG_TOP_TINTED : 0) | (tinted ? FLAG_SIDE_TINTED : 0)
                | (splatted ? FLAG_FLORA_SPLATTED : 0);
        out.setCell(idx, cellFlags, w >= 0 ? acc.solid.topMats[w] : 0, w >= 0 ? acc.solid.sideMats[w] : 0,
                topColor, sideColor, volumeAlbedo, 3, acc.maxEmit,
                packCellDrop4(acc.n, acc.solid.maxY, false), 0, op, 1.0f - op * 0.8f, 0f, 0f);
    }

    private static int packCellDrop4(int cellDim, int maxFilledY, boolean fluidInset) {
        int clampedMax = maxFilledY >= 0 ? Math.min(maxFilledY, cellDim - 1) : (cellDim - 1);
        return QuadData.packTopDrop4(Math.clamp((cellDim - 1) - clampedMax, 0, 7), fluidInset);
    }

    static int packRgb(int r, int g, int b) {
        return 0xFF000000 | (Math.clamp(r, 0, 255) << 16) | (Math.clamp(g, 0, 255) << 8) | Math.clamp(b, 0, 255);
    }
}
