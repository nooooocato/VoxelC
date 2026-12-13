package dev.voxelc.core.lod;

import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.streaming.VoxelSectionSnapshot;
import dev.voxelc.core.streaming.VoxelSectionView;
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
    static final int FLAG_TERRAIN_SOLID = 1 << 8;
    static final int FLAG_BOUNDARY_SOLID_ANCHOR = 1 << 9;
    static final int FLAG_CANOPY = 1 << 10;
    static final int FLAG_STRUCTURE = 1 << 11;

    static final int PROXY_P0 = 1;
    static final int PROXY_P1 = 1 << 1;
    static final int PROXY_P2 = 1 << 2;
    static final int PROXY_P3 = 1 << 3;
    static final int PROXY_ALL = PROXY_P0 | PROXY_P1 | PROXY_P2 | PROXY_P3;

    private static final int NON_SIMPLE_OPAQUE_MASK =
            BlockStateFlagBit.AIR.mask()
                    | BlockStateFlagBit.FLUID.mask()
                    | BlockStateFlagBit.GLASS_SHELL.mask()
                    | BlockStateFlagBit.PORTAL_EMISSIVE.mask()
                    | BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                    | BlockStateFlagBit.SURFACE_FLORA.mask()
                    | BlockStateFlagBit.THIN_OVERLAY.mask()
                    | BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask()
                    | BlockStateFlagBit.VERTICAL_COLUMN.mask()
                    | BlockStateFlagBit.VERTICAL_LOG.mask()
                    | BlockStateFlagBit.STRUCTURE.mask()
                    | BlockStateFlagBit.BIOME_TINTED.mask()
                    | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask()
                    | BlockStateFlagBit.STATIC_BE_PROXY.mask()
                    | BlockStateFlagBit.WOODEN_FENCE.mask()
                    | BlockStateFlagBit.STRUCTURAL_LATTICE.mask()
                    | BlockStateFlagBit.PERFORATED_SOLID.mask();

    private static final ThreadLocal<MacroScratch> SCRATCH = ThreadLocal.withInitial(MacroScratch::new);

    private MacroCellAggregator() {
    }

    /** Reusable flat primitive SoA grid for {@code LOD 1..4} ({@code <= 4096} cells). */
    static final class MacroCellGridSoa {
        final short[] flags;
        final byte[] porosityAo, emittedLight, topDrop4, exposedWaterTopSky;
        final int[] topMat, sideMat, topArgb, sideArgb, volumeAlbedo;
        final float[] opacity, skyVis, fluidAlphaNorm, fluidLumaNorm;
        final float[] alphaX, alphaY, alphaZ, volumeFill, sigmaTotal;
        int cellsPerAxis, cellDim, lodLevel, maxEmittedLight;
        short visibilityMask = SectionVisibilityBuilder.ALL_VISIBLE;
        int presentProxyMask = PROXY_ALL;
        boolean allOpaqueBuried;
        int[] haloStates;

        MacroCellGridSoa(int maxCells) {
            this.flags = new short[maxCells];
            this.porosityAo = new byte[maxCells];
            this.emittedLight = new byte[maxCells];
            this.topDrop4 = new byte[maxCells];
            this.exposedWaterTopSky = new byte[maxCells];
            this.topMat = new int[maxCells];
            this.sideMat = new int[maxCells];
            this.topArgb = new int[maxCells];
            this.sideArgb = new int[maxCells];
            this.volumeAlbedo = new int[maxCells];
            this.opacity = new float[maxCells];
            this.skyVis = new float[maxCells];
            this.fluidAlphaNorm = new float[maxCells];
            this.fluidLumaNorm = new float[maxCells];
            this.alphaX = new float[maxCells];
            this.alphaY = new float[maxCells];
            this.alphaZ = new float[maxCells];
            this.volumeFill = new float[maxCells];
            this.sigmaTotal = new float[maxCells];
        }

        void reset(int lodLevel, int cellsPerAxis, int cellDim) {
            this.lodLevel = lodLevel;
            this.cellsPerAxis = cellsPerAxis;
            this.cellDim = cellDim;
            this.maxEmittedLight = 0;
            this.visibilityMask = SectionVisibilityBuilder.ALL_VISIBLE;
            this.presentProxyMask = PROXY_ALL;
            this.allOpaqueBuried = false;
            this.haloStates = null;
            int total = cellsPerAxis * cellsPerAxis * cellsPerAxis;
            Arrays.fill(flags, 0, total, (short) 0);
            Arrays.fill(emittedLight, 0, total, (byte) 0);
            Arrays.fill(exposedWaterTopSky, 0, total, (byte) 0);
            Arrays.fill(alphaX, 0, total, 0.0f);
            Arrays.fill(alphaY, 0, total, 0.0f);
            Arrays.fill(alphaZ, 0, total, 0.0f);
            Arrays.fill(volumeFill, 0, total, 0.0f);
            Arrays.fill(sigmaTotal, 0, total, 0.0f);
        }

        int index(int x, int y, int z) { return (y * cellsPerAxis + z) * cellsPerAxis + x; }
        boolean isSolid(int i) { return (flags[i] & FLAG_SOLID) != 0; }
        boolean isTopTinted(int i) { return (flags[i] & FLAG_TOP_TINTED) != 0; }
        boolean isSideTinted(int i) { return (flags[i] & FLAG_SIDE_TINTED) != 0; }
        boolean isFloraSplatted(int i) { return (flags[i] & FLAG_FLORA_SPLATTED) != 0; }
        boolean isFluid(int i) { return (flags[i] & FLAG_FLUID) != 0; }
        boolean isTranslucentFluid(int i) { return (flags[i] & FLAG_TRANSLUCENT_FLUID) != 0; }
        boolean isGlass(int i) { return (flags[i] & FLAG_GLASS) != 0; }
        boolean hasExposedWaterTop(int i) { return (flags[i] & FLAG_EXPOSED_WATER_TOP) != 0; }
        boolean isTerrainSolid(int i) { return (flags[i] & FLAG_TERRAIN_SOLID) != 0; }
        boolean hasBoundarySolidAnchor(int i) { return (flags[i] & FLAG_BOUNDARY_SOLID_ANCHOR) != 0; }
        boolean isCanopy(int i) { return (flags[i] & FLAG_CANOPY) != 0; }
        boolean isStructure(int i) { return (flags[i] & FLAG_STRUCTURE) != 0; }
        int topDrop4(int i) { return topDrop4[i] & 0xF; }
        int exposedWaterTopSky(int i) { return exposedWaterTopSky[i] & 0xF; }
        int emittedLight(int i) { return emittedLight[i] & 0xF; }
        int porosityAo(int i) { return porosityAo[i] & 3; }

        void setCell(
                int i, int cellFlags, int topM, int sideM, int topC, int sideC, int volAlbedo,
                int ao, int emit, int drop4, int waterTopSky, float op, float sv, float fAlpha, float fLuma) {
            setCellFull(i, cellFlags, topM, sideM, topC, sideC, volAlbedo, ao, emit, drop4, waterTopSky,
                    op, sv, fAlpha, fLuma, op, op, op, op, 0.0f);
        }

        void setCellFull(
                int i, int cellFlags, int topM, int sideM, int topC, int sideC, int volAlbedo,
                int ao, int emit, int drop4, int waterTopSky, float op, float sv, float fAlpha, float fLuma,
                float ax, float ay, float az, float volFill, float sigma) {
            flags[i] = (short) cellFlags; topMat[i] = topM; sideMat[i] = sideM;
            topArgb[i] = topC; sideArgb[i] = sideC; volumeAlbedo[i] = volAlbedo;
            porosityAo[i] = (byte) (ao & 3); emittedLight[i] = (byte) (emit & 0xF);
            topDrop4[i] = (byte) (drop4 & 0xF); exposedWaterTopSky[i] = (byte) (waterTopSky & 0xF);
            opacity[i] = op; skyVis[i] = sv; fluidAlphaNorm[i] = fAlpha; fluidLumaNorm[i] = fLuma;
            alphaX[i] = ax; alphaY[i] = ay; alphaZ[i] = az; volumeFill[i] = volFill; sigmaTotal[i] = sigma;
            if (emit > maxEmittedLight) maxEmittedLight = emit;
        }

        MacroVoxelDownsampler.MacroCell toRecord(int i) {
            int f = flags[i] & 0xFFFF;
            if ((f & FLAG_SOLID) == 0 && (emittedLight[i] & 0xF) == 0) {
                return MacroVoxelDownsampler.MacroCell.EMPTY;
            }
            return new MacroVoxelDownsampler.MacroCell(
                    (f & FLAG_SOLID) != 0, topMat[i], sideMat[i], topArgb[i], sideArgb[i],
                    (f & FLAG_TOP_TINTED) != 0, (f & FLAG_SIDE_TINTED) != 0, (f & FLAG_FLORA_SPLATTED) != 0,
                    porosityAo[i] & 3, emittedLight[i] & 0xF, opacity[i], skyVis[i], volumeAlbedo[i],
                    (f & FLAG_FLUID) != 0, (f & FLAG_TRANSLUCENT_FLUID) != 0, topDrop4[i] & 0xF, (f & FLAG_GLASS) != 0);
        }
    }

    private static final class MacroScratch {
        final int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        final int[] cellStates = new int[4096];
        final boolean[] cellExposed = new boolean[4096];
        final int[] aboveStates = new int[256];
        final boolean[] macroOpaqueCells = new boolean[512];
        final CellAccum accum = new CellAccum();
        final MacroCellGridSoa primaryGrid = new MacroCellGridSoa(512);
        final MacroCellGridSoa singleCellScratch = new MacroCellGridSoa(1);
    }

    /**
     * Builds a flat primitive SoA macro grid for {@code lod ∈ [1..4]} directly into the thread-local
     * scratchpad ({@code 0 B} steady-state heap allocation) using exposed-surface-only voting.
     */
    static MacroCellGridSoa buildGridSoaIntoScratch(
            VoxelSectionView snapshot, int lod, BlockStateDescriptorTable descriptors,
            int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        return buildGridSoaIntoScratch(
                snapshot, lod, descriptors, grassTintArgb, foliageTintArgb, waterTintArgb, null, 0);
    }

    /**
     * Builds a flat primitive SoA macro grid for {@code lod ∈ [1..4]} using an optional {@code 2.5 KB}
     * bottom-up {@link SubmergedColumnCarrier} for cross-section kelp/seagrass/coral/seabed optics.
     */
    static MacroCellGridSoa buildGridSoaIntoScratch(
            VoxelSectionView snapshot, int lod, BlockStateDescriptorTable descriptors,
            int grassTintArgb, int foliageTintArgb, int waterTintArgb,
            SubmergedColumnCarrier submergedCarrier, int sectionY) {
        int clampedLod = Math.clamp(lod, 1, 4);
        int cellDim = 1 << clampedLod;
        int cellsPerAxis = 16 / cellDim;
        int slice = cellDim * cellDim;
        MacroScratch scratch = SCRATCH.get();
        MacroCellGridSoa grid = scratch.primaryGrid;
        grid.reset(clampedLod, cellsPerAxis, cellDim);
        int[] haloStates = scratch.haloStates;
        snapshot.copyCoreAndCardinalBlockStateIds(haloStates);
        grid.haloStates = haloStates;
        grid.presentProxyMask = 0;
        int[] cellStates = scratch.cellStates;
        boolean[] cellExposed = scratch.cellExposed;
        int[] aboveStates = scratch.aboveStates;
        boolean[] macroOpaqueCells = scratch.macroOpaqueCells;
        int totalCells = cellsPerAxis * cellsPerAxis * cellsPerAxis;
        Arrays.fill(macroOpaqueCells, 0, totalCells, false);
        int vol = slice * cellDim;
        int opaqueCellCount = 0;

        for (int my = 0; my < cellsPerAxis; my++) {
            int baseY = my * cellDim;
            int aboveY = Math.min(16, baseY + cellDim);
            int yBoundaryMask = (my == 0 ? 4 : 0) | (my == cellsPerAxis - 1 ? 8 : 0);
            for (int mz = 0; mz < cellsPerAxis; mz++) {
                int baseZ = mz * cellDim;
                int yzBoundaryMask = yBoundaryMask | (mz == 0 ? 16 : 0) | (mz == cellsPerAxis - 1 ? 32 : 0);
                for (int mx = 0; mx < cellsPerAxis; mx++) {
                    int baseX = mx * cellDim;
                    int boundaryMask = yzBoundaryMask | (mx == 0 ? 1 : 0) | (mx == cellsPerAxis - 1 ? 2 : 0);
                    int cellIdx = grid.index(mx, my, mz);
                    if (clampedLod == 1 && tryWriteUniformSimpleOpaque2x2x2(
                            haloStates, baseX, baseY, baseZ, aboveY, boundaryMask, descriptors, grid, cellIdx)) {
                        macroOpaqueCells[cellIdx] = true;
                        opaqueCellCount++;
                        continue;
                    }
                    if (!copyCellStatesAndExposureFromHalo(
                            haloStates, baseX, baseY, baseZ, cellDim, slice, descriptors, cellStates, cellExposed)) {
                        continue;
                    }
                    copyAboveStatesFromHalo(haloStates, baseX, aboveY, baseZ, cellDim, aboveStates);
                    int waterDepth = 4;
                    int seabedRgb = DEEP_SEABED_FALLBACK_ARGB;
                    if (clampedLod >= 1 && containsTranslucentFluid(cellStates, vol, descriptors)) {
                        long depthAndBed = submergedCarrier != null
                                ? submergedCarrier.resolveWaterCell(
                                        baseX, baseZ, cellDim,
                                        (sectionY << 4) + Math.min(15, baseY + cellDim - 1))
                                : probeWaterColumnFromHalo(haloStates, descriptors, baseX, baseY, baseZ, cellDim);
                        waterDepth = (int) (depthAndBed >>> 32);
                        seabedRgb = (int) depthAndBed;
                    }
                    downsampleCellIntoSoa(
                            scratch.accum, cellStates, cellExposed, aboveStates, cellDim, clampedLod, boundaryMask,
                            descriptors, grassTintArgb, foliageTintArgb, waterTintArgb, waterDepth, seabedRgb,
                            grid, cellIdx);
                    if (grid.isFluid(cellIdx) && grid.hasExposedWaterTop(cellIdx)) {
                        int topSky = sampleWaterTopSky(snapshot, baseX, baseY, baseZ, cellDim, grid.topDrop4(cellIdx));
                        grid.exposedWaterTopSky[cellIdx] = (byte) topSky;
                    }
                    if (grid.isSolid(cellIdx) && !grid.isFluid(cellIdx) && !grid.isGlass(cellIdx)
                            && grid.opacity[cellIdx] >= 0.99f && grid.topDrop4(cellIdx) == 0) {
                        macroOpaqueCells[cellIdx] = true;
                        opaqueCellCount++;
                    }
                }
            }
        }
        if (opaqueCellCount == totalCells) {
            grid.visibilityMask = 0;
            grid.allOpaqueBuried = grid.presentProxyMask == 0
                    && areAllOuterFacesOccluded(snapshot, haloStates, descriptors);
        } else {
            grid.visibilityMask = SectionVisibilityBuilder.buildFromCellOpaque(cellsPerAxis, macroOpaqueCells);
        }
        return grid;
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
        int n = Math.max(1, cellDim);
        computeArrayExposure(stateIds, aboveStateIds, n, descriptors, scratch.cellExposed);
        downsampleCellIntoSoa(
                scratch.accum, stateIds, scratch.cellExposed, aboveStateIds, cellDim, lodLevel, 0, descriptors,
                grassTintArgb, foliageTintArgb, waterTintArgb, waterDepthBlocks, seabedRgb,
                scratch.singleCellScratch, 0);
        return scratch.singleCellScratch.toRecord(0);
    }

    private static void downsampleCellIntoSoa(
            CellAccum acc, int[] stateIds, boolean[] exposedFlags, int[] aboveStateIds, int cellDim, int lodLevel,
            int boundaryMask, BlockStateDescriptorTable descriptors, int grassTintArgb, int foliageTintArgb,
            int waterTintArgb, int waterDepthBlocks, int seabedRgb, MacroCellGridSoa outGrid, int dstIdx) {
        int n = Math.max(1, cellDim);
        acc.reset(n);
        if (stateIds.length < acc.vol) {
            throw new IllegalArgumentException("stateIds length " + stateIds.length + " < " + acc.vol);
        }
        int proxyMask = accumulateInteriorVoxels(
                acc, stateIds, exposedFlags, lodLevel, boundaryMask, descriptors,
                grassTintArgb, foliageTintArgb, waterTintArgb);
        outGrid.presentProxyMask |= proxyMask;
        boolean aboveHasFluid = accumulateAboveLayer(acc, aboveStateIds, descriptors, grassTintArgb);
        resolveMacroCellIntoSoa(acc, lodLevel, grassTintArgb, foliageTintArgb, waterTintArgb,
                aboveHasFluid, waterDepthBlocks, seabedRgb, outGrid, dstIdx);
    }

    /** Encodes clean unbaked {@code waterTint} RGB + {@code [7:4] waterDepth4 | [3:0] seabedLuma4} alpha for GPU Beer-Lambert evaluation. */
    static int encodeMacroWaterArgb(int waterTintArgb, int seabedRgb, int waterDepthBlocks) {
        int d4 = Math.clamp(waterDepthBlocks, 1, 15);
        int sr = (seabedRgb >>> 16) & 0xFF, sg = (seabedRgb >>> 8) & 0xFF, sb = seabedRgb & 0xFF;
        float lumaNorm = (0.2126f * sr + 0.7152f * sg + 0.0722f * sb) / 255.0f;
        int seabedLuma4 = Math.clamp(Math.round(lumaNorm * 15.0f), 1, 15);
        int encodedAlpha = (d4 << 4) | seabedLuma4;
        return (encodedAlpha << 24) | (waterTintArgb & 0x00FFFFFF);
    }

    /** Quantizes seabed RGB into 2-bit hue bucket {@code [0..3]} packed in {@code word1[23:22]} for macro water. */
    static int quantizeSeabedHue2(int seabedRgb) {
        int sr = (seabedRgb >>> 16) & 0xFF, sg = (seabedRgb >>> 8) & 0xFF, sb = seabedRgb & 0xFF;
        if (sg >= sr && sg > sb) {
            return 1; // olive / seagrass
        }
        if (sb >= sr && sb >= sg) {
            return 2; // cool slate / stone
        }
        if (sr > sb + 20 && sr >= sg) {
            return 0; // warm sand
        }
        return 3; // neutral dark mud / clay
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
            VoxelSectionView snapshot, int baseX, int baseY, int baseZ, int cellDim, int drop4) {
        int half = cellDim >> 1;
        int sx = Math.clamp(baseX + half, -1, 16);
        int sy = Math.clamp(baseY + cellDim - (drop4 & 7), -1, 16);
        int sz = Math.clamp(baseZ + half, -1, 16);
        int s0 = (snapshot.packedLight(sx, sy, sz) >>> 4) & 0xF;
        int s1 = (snapshot.packedLight(sx, Math.clamp(sy + 1, -1, 16), sz) >>> 4) & 0xF;
        return Math.max(s0, s1);
    }

    private static boolean isExposedNeighbor(int sid, BlockStateDescriptorTable descriptors) {
        return sid <= 0 || !BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(descriptors.flags(sid));
    }

    private static boolean isSimpleOpaqueTerrain(BlockStateDescriptorTable desc, int sid) {
        if (sid <= 0) {
            return false;
        }
        int f = desc.flags(sid);
        return BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(f)
                && (f & NON_SIMPLE_OPAQUE_MASK) == 0
                && desc.lightEmission(sid) < MacroVoxelDownsampler.NIGHT_VILLAGE_EMISSION_THRESHOLD;
    }

    private static boolean tryWriteUniformSimpleOpaque2x2x2(
            int[] halo, int bx, int by, int bz, int aboveY, int boundaryMask,
            BlockStateDescriptorTable desc, MacroCellGridSoa out, int idx) {
        int i0 = (by + 1) * VoxelSectionSnapshot.HALO_SLICE + (bz + 1) * VoxelSectionSnapshot.HALO_DIM + (bx + 1);
        int s0 = halo[i0];
        if (!isSimpleOpaqueTerrain(desc, s0)) {
            return false;
        }
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        if (halo[i0 + 1] != s0 || halo[i0 + dZ] != s0 || halo[i0 + dZ + 1] != s0
                || halo[i0 + dY] != s0 || halo[i0 + dY + 1] != s0
                || halo[i0 + dY + dZ] != s0 || halo[i0 + dY + dZ + 1] != s0) {
            return false;
        }
        int a0 = (aboveY + 1) * dY + (bz + 1) * dZ + (bx + 1);
        if (!isOpaqueNonEmissiveAbove(desc, halo[a0])
                || !isOpaqueNonEmissiveAbove(desc, halo[a0 + 1])
                || !isOpaqueNonEmissiveAbove(desc, halo[a0 + dZ])
                || !isOpaqueNonEmissiveAbove(desc, halo[a0 + dZ + 1])) {
            return false;
        }
        int topMat = desc.lodProxyMaterialId(s0);
        int sideMat = desc.sideProxyMaterialId(s0);
        if (sideMat == 0) {
            sideMat = topMat;
        }
        int cellFlags = FLAG_SOLID | FLAG_TERRAIN_SOLID | (boundaryMask != 0 ? FLAG_BOUNDARY_SOLID_ANCHOR : 0);
        out.setCellFull(idx, cellFlags, topMat, sideMat,
                0xFFFFFFFF, 0xFFFFFFFF, desc.proxyArgb(s0), 3, 0,
                0, 0, 1.0f, 0.2f, 0f, 0f,
                1.0f, 1.0f, 1.0f, 1.0f, 0.0f);
        return true;
    }

    private static boolean isOpaqueNonEmissiveAbove(BlockStateDescriptorTable desc, int sid) {
        return sid > 0
                && BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(desc.flags(sid))
                && desc.lightEmission(sid) < MacroVoxelDownsampler.NIGHT_VILLAGE_EMISSION_THRESHOLD;
    }

    private static boolean areAllOuterFacesOccluded(
            VoxelSectionView snapshot, int[] halo, BlockStateDescriptorTable desc) {
        for (int dir = 0; dir < 6; dir++) {
            int nbOct = snapshot.neighborOctantFullOpaque8(dir);
            if (nbOct >= 0) {
                int reqMask = switch (dir) {
                    case 0 -> 0b0101_0101; // neighbor x=0 octants (ox=0)
                    case 1 -> 0b1010_1010; // neighbor x=1 octants (ox=1)
                    case 2 -> 0b0000_1111; // neighbor y=0 octants (oy=0)
                    case 3 -> 0b1111_0000; // neighbor y=1 octants (oy=1)
                    case 4 -> 0b0011_0011; // neighbor z=0 octants (oz=0)
                    default -> 0b1100_1100; // neighbor z=1 octants (oz=1)
                };
                if ((nbOct & reqMask) != reqMask) {
                    return false;
                }
            } else if (!isCardinalBorderFaceOpaque(halo, dir, desc)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isCardinalBorderFaceOpaque(int[] halo, int dir, BlockStateDescriptorTable desc) {
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        for (int a = 0; a < 16; a++) {
            for (int b = 0; b < 16; b++) {
                int hi = switch (dir) {
                    case 0 -> (a + 1) * dY + (b + 1) * dZ + 17;
                    case 1 -> (a + 1) * dY + (b + 1) * dZ;
                    case 2 -> 17 * dY + (a + 1) * dZ + (b + 1);
                    case 3 -> (a + 1) * dZ + (b + 1);
                    case 4 -> (a + 1) * dY + 17 * dZ + (b + 1);
                    default -> (a + 1) * dY + (b + 1);
                };
                int sid = halo[hi];
                if (sid <= 0 || !BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(desc.flags(sid))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean copyCellStatesAndExposureFromHalo(
            int[] halo, int baseX, int baseY, int baseZ, int cellDim, int slice,
            BlockStateDescriptorTable descriptors, int[] outStates, boolean[] outExposed) {
        boolean any = false;
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        for (int ly = 0; ly < cellDim; ly++) {
            int yOff = (baseY + ly + 1) * dY;
            for (int lz = 0; lz < cellDim; lz++) {
                int rowOff = yOff + (baseZ + lz + 1) * dZ + (baseX + 1);
                int zOff = ly * slice + lz * cellDim;
                for (int lx = 0; lx < cellDim; lx++) {
                    int hi = rowOff + lx;
                    int sid = halo[hi];
                    outStates[zOff + lx] = sid;
                    if (sid > 0) {
                        any = true;
                        outExposed[zOff + lx] =
                                isExposedNeighbor(halo[hi + dY], descriptors)
                                || isExposedNeighbor(halo[hi - dY], descriptors)
                                || isExposedNeighbor(halo[hi + 1], descriptors)
                                || isExposedNeighbor(halo[hi - 1], descriptors)
                                || isExposedNeighbor(halo[hi + dZ], descriptors)
                                || isExposedNeighbor(halo[hi - dZ], descriptors);
                    } else {
                        outExposed[zOff + lx] = false;
                    }
                }
            }
        }
        return any;
    }

    private static void computeArrayExposure(
            int[] stateIds, int[] aboveStateIds, int n, BlockStateDescriptorTable descriptors, boolean[] outExposed) {
        int slice = n * n;
        for (int y = 0; y < n; y++) {
            for (int z = 0; z < n; z++) {
                for (int x = 0; x < n; x++) {
                    int idx = y * slice + z * n + x;
                    if (stateIds[idx] <= 0) {
                        outExposed[idx] = false;
                        continue;
                    }
                    int upSid = (y + 1 < n) ? stateIds[(y + 1) * slice + z * n + x]
                            : (aboveStateIds != null && aboveStateIds.length >= slice ? aboveStateIds[z * n + x] : 0);
                    boolean exposed = isExposedNeighbor(upSid, descriptors)
                            || (y > 0 && isExposedNeighbor(stateIds[(y - 1) * slice + z * n + x], descriptors))
                            || (x + 1 < n && isExposedNeighbor(stateIds[y * slice + z * n + (x + 1)], descriptors))
                            || (x > 0 && isExposedNeighbor(stateIds[y * slice + z * n + (x - 1)], descriptors))
                            || (z + 1 < n && isExposedNeighbor(stateIds[y * slice + (z + 1) * n + x], descriptors))
                            || (z > 0 && isExposedNeighbor(stateIds[y * slice + (z - 1) * n + x], descriptors));
                    outExposed[idx] = exposed;
                }
            }
        }
    }

    private static void copyAboveStatesFromHalo(
            int[] halo, int baseX, int aboveY, int baseZ, int cellDim, int[] outAbove) {
        int yOff = (aboveY + 1) * VoxelSectionSnapshot.HALO_SLICE;
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        for (int lz = 0; lz < cellDim; lz++) {
            int rowOff = yOff + (baseZ + lz + 1) * dZ + (baseX + 1);
            int dstRow = lz * cellDim;
            for (int lx = 0; lx < cellDim; lx++) {
                outAbove[dstRow + lx] = halo[rowOff + lx];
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

    private static final int SHALLOW_SUBMERGED_FLORA_MAX_DEPTH = 16;

    private static long probeWaterColumnFromHalo(
            int[] halo, BlockStateDescriptorTable descriptors,
            int baseX, int baseY, int baseZ, int cellDim) {
        int sx = Math.clamp(baseX + (cellDim >> 1), 0, 15);
        int sz = Math.clamp(baseZ + (cellDim >> 1), 0, 15);
        int colOff = (sz + 1) * VoxelSectionSnapshot.HALO_DIM + (sx + 1);
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        int depth = 0, seabed = DEEP_SEABED_FALLBACK_ARGB;
        boolean hitFloor = false;
        int floraDepth = -1;
        int floraR = 0, floraG = 0, floraB = 0, floraCount = 0;
        for (int y = Math.min(15, baseY + cellDim - 1); y >= -1; y--) {
            int sid = halo[(y + 1) * dY + colOff];
            if (sid <= 0) {
                continue;
            }
            int flags = descriptors.flags(sid);
            if (BlockStateFlagBit.SUBMERGED_FLORA.isSet(flags) && depth <= SHALLOW_SUBMERGED_FLORA_MAX_DEPTH) {
                int fArgb = descriptors.proxyArgb(sid);
                floraR += (fArgb >>> 16) & 0xFF;
                floraG += (fArgb >>> 8) & 0xFF;
                floraB += fArgb & 0xFF;
                floraCount++;
                if (floraDepth < 0) {
                    floraDepth = Math.max(1, depth);
                }
                depth++;
            } else if (BlockStateFlagBit.FLUID.isSet(flags)) {
                depth++;
            } else if (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags) || descriptors.opaqueRatio(sid) >= 0.45f) {
                seabed = descriptors.proxyArgb(sid);
                hitFloor = true;
                break;
            }
        }
        int effDepth = Math.max(1, hitFloor ? depth : depth + 8);
        if (floraCount > 0 && floraDepth <= SHALLOW_SUBMERGED_FLORA_MAX_DEPTH) {
            int avgFloraArgb = packRgb(floraR / floraCount, floraG / floraCount, floraB / floraCount);
            float blend = Math.clamp(0.45f + 0.15f * floraCount, 0.45f, 0.85f);
            seabed = MacroVoxelDownsampler.lerpArgb(seabed, avgFloraArgb, blend);
            effDepth = Math.max(1, Math.min(effDepth, floraDepth + 1));
        }
        return (((long) effDepth) << 32) | (seabed & 0xFFFFFFFFL);
    }

    private static final class VoteChannel {
        final int[] topMats = new int[MAX_VOTE_BUCKETS], sideMats = new int[MAX_VOTE_BUCKETS];
        final int[] weights = new int[MAX_VOTE_BUCKETS];
        final boolean[] tinted = new boolean[MAX_VOTE_BUCKETS], grassSide = new boolean[MAX_VOTE_BUCKETS];
        final boolean[] translucent = new boolean[MAX_VOTE_BUCKETS];
        int bucketCount, samples, topLayerCount, maxY = -1;
        double rSum, gSum, bSum, aSum, rawLumaSum;

        void reset() {
            bucketCount = samples = topLayerCount = 0; maxY = -1;
            rSum = gSum = bSum = aSum = rawLumaSum = 0.0;
        }

        void record(int topMat, int sideMat, boolean isTinted, boolean hasGrassSide, int weight, int argb, int y, boolean topLayer) {
            record(topMat, sideMat, isTinted, hasGrassSide, false, weight, argb, argb, y, topLayer);
        }

        void record(int topMat, int sideMat, boolean isTinted, boolean hasGrassSide, boolean isTranslucent,
                    int weight, int argb, int rawArgb, int y, boolean topLayer) {
            samples++;
            if (y > maxY) maxY = y;
            if (topLayer) topLayerCount++;
            rSum += (argb >>> 16) & 0xFF; gSum += (argb >>> 8) & 0xFF; bSum += argb & 0xFF;
            aSum += (rawArgb >>> 24) & 0xFF;
            rawLumaSum += 0.2126 * ((rawArgb >>> 16) & 0xFF)
                    + 0.7152 * ((rawArgb >>> 8) & 0xFF) + 0.0722 * (rawArgb & 0xFF);
            for (int i = 0; i < bucketCount; i++) {
                if (topMats[i] == topMat && sideMats[i] == sideMat) {
                    weights[i] += weight; tinted[i] |= isTinted;
                    grassSide[i] |= hasGrassSide; translucent[i] |= isTranslucent;
                    return;
                }
            }
            if (bucketCount < MAX_VOTE_BUCKETS) {
                int i = bucketCount++;
                topMats[i] = topMat; sideMats[i] = sideMat; weights[i] = weight;
                tinted[i] = isTinted; grassSide[i] = hasGrassSide; translucent[i] = isTranslucent;
            }
        }

        float avgAlphaNorm() { return (float) ((aSum / Math.max(1, samples)) / 255.0); }
        float avgRawLumaNorm() { return (float) ((rawLumaSum / Math.max(1, samples)) / 255.0); }

        int winner() {
            int best = -1, bestW = -1;
            for (int i = 0; i < bucketCount; i++) {
                if (weights[i] > bestW || (weights[i] == bestW && grassSide[i] && best >= 0 && !grassSide[best])) {
                    bestW = weights[i]; best = i;
                }
            }
            return best;
        }

        int avgArgb() {
            int d = Math.max(1, samples);
            return packRgb((int) Math.round(rSum / d), (int) Math.round(gSum / d), (int) Math.round(bSum / d));
        }
    }

    private static final class CellAccum {
        int n, slice, vol;
        int[] colVerticalCounts = new int[256];
        final float[] transX = new float[256];
        final float[] transY = new float[256];
        final float[] transZ = new float[256];
        final long[] floraColSeen = new long[4];
        final VoteChannel solid = new VoteChannel(), fluid = new VoteChannel();
        final VoteChannel canopy = new VoteChannel(), column = new VoteChannel();
        int glassCount, portalCount, staticBeCount, maxEmit, maxVerticalCol, maxSpecialY;
        int solidFillCount, maxSolidY, fallbackTopMat, fallbackSideMat, fallbackArgb;
        int naturalLeafSamples, verticalLogCount, structureCount;
        boolean fallbackTinted, hasBoundarySolid;
        int maxBoundarySolidY;
        int specialTopMat, specialSideMat, specialArgb;
        double sigmaTotal, trunkSupportSigma, floraWeightedSum, floraR, floraG, floraB, floraColorW;

        void reset(int cellDim) {
            this.n = cellDim; this.slice = cellDim * cellDim; this.vol = slice * cellDim;
            if (colVerticalCounts.length < slice) colVerticalCounts = new int[slice];
            else Arrays.fill(colVerticalCounts, 0, slice, 0);
            int rayLen = Math.min(slice, 256);
            Arrays.fill(transX, 0, rayLen, 1.0f);
            Arrays.fill(transY, 0, rayLen, 1.0f);
            Arrays.fill(transZ, 0, rayLen, 1.0f);
            Arrays.fill(floraColSeen, 0L);
            solid.reset(); fluid.reset(); canopy.reset(); column.reset();
            glassCount = portalCount = staticBeCount = maxEmit = maxVerticalCol = specialTopMat = specialSideMat = 0;
            solidFillCount = fallbackTopMat = fallbackSideMat = 0;
            naturalLeafSamples = verticalLogCount = structureCount = 0;
            maxSolidY = maxSpecialY = maxBoundarySolidY = -1;
            fallbackTinted = hasBoundarySolid = false;
            fallbackArgb = 0xFFFFFFFF;
            specialArgb = 0xFF99CCFF;
            sigmaTotal = trunkSupportSigma = floraWeightedSum = floraR = floraG = floraB = floraColorW = 0.0;
        }

        void recordRayAlpha(int x, int y, int z, float alpha) {
            float keep = 1.0f - Math.clamp(alpha, 0.0f, 1.0f);
            int rx = y * n + z;
            int ry = z * n + x;
            int rz = y * n + x;
            if (rx < transX.length) {
                transX[rx] *= keep;
                transY[ry] *= keep;
                transZ[rz] *= keep;
            }
        }

        float computeAxisAlpha(float[] trans) {
            int len = Math.min(slice, trans.length);
            if (len <= 0) {
                return 0.0f;
            }
            float sum = 0.0f;
            for (int i = 0; i < len; i++) {
                sum += (1.0f - trans[i]);
            }
            return sum / len;
        }

        void addFlora(int colIdx, boolean isUpperDouble, int argb, float cov, float height) {
            if (colIdx >= 0 && colIdx < 256) {
                int w = colIdx >>> 6;
                long bit = 1L << (colIdx & 63);
                if (isUpperDouble && (floraColSeen[w] & bit) != 0L) {
                    return;
                }
                floraColSeen[w] |= bit;
            }
            double term = Math.max(0.12f, height) * Math.max(0.15f, cov);
            floraWeightedSum += term;
            floraR += ((argb >>> 16) & 0xFF) * term;
            floraG += ((argb >>> 8) & 0xFF) * term;
            floraB += (argb & 0xFF) * term;
            floraColorW += term;
        }
    }

    private static int accumulateInteriorVoxels(
            CellAccum acc, int[] stateIds, boolean[] exposedFlags, int lodLevel, int boundaryMask,
            BlockStateDescriptorTable descriptors, int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        boolean checkBoundary = boundaryMask != 0;
        int proxyMask = 0;
        for (int y = 0; y < acc.n; y++) {
            boolean topLayer = (y == acc.n - 1);
            boolean boundY = checkBoundary && (((boundaryMask & 4) != 0 && y == 0) || ((boundaryMask & 8) != 0 && y == acc.n - 1));
            for (int z = 0; z < acc.n; z++) {
                int zBase = y * acc.slice + z * acc.n;
                boolean boundYZ = boundY || (checkBoundary && (((boundaryMask & 16) != 0 && z == 0) || ((boundaryMask & 32) != 0 && z == acc.n - 1)));
                for (int x = 0; x < acc.n; x++) {
                    int idx = zBase + x;
                    int sid = stateIds[idx];
                    if (sid <= 0) {
                        continue;
                    }
                    int flags = descriptors.flags(sid);
                    if (!BlockStateFlagBit.AIR.isSet(flags)) {
                        proxyMask |= proxyCategoryBits(flags);
                        boolean onBoundary = boundYZ || (checkBoundary && (((boundaryMask & 1) != 0 && x == 0) || ((boundaryMask & 2) != 0 && x == acc.n - 1)));
                        classifyVoxel(acc, sid, flags, exposedFlags[idx], onBoundary, x, y, z, topLayer, lodLevel,
                                descriptors, grassTintArgb, foliageTintArgb, waterTintArgb);
                    }
                }
            }
        }
        return proxyMask;
    }

    private static int proxyCategoryBits(int flags) {
        int bits = 0;
        if (BlockStateFlagBit.GLASS_SHELL.isSet(flags) || BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags)) {
            bits |= PROXY_P0;
        }
        if (BlockStateFlagBit.WOODEN_FENCE.isSet(flags)
                || BlockStateFlagBit.STRUCTURAL_LATTICE.isSet(flags)
                || (BlockStateFlagBit.PERFORATED_SOLID.isSet(flags) && !BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags))) {
            bits |= PROXY_P1;
        }
        if (BlockStateFlagBit.VERTICAL_COLUMN.isSet(flags)
                || (BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags) && BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(flags))) {
            bits |= PROXY_P2;
        }
        if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags) && !BlockStateFlagBit.DOUBLE_PLANT_UPPER.isSet(flags)) {
            bits |= PROXY_P3;
        }
        return bits;
    }

    private static void classifyVoxel(
            CellAccum acc, int sid, int flags, boolean exposed, boolean onBoundary, int x, int y, int z,
            boolean topLayer, int lodLevel, BlockStateDescriptorTable descriptors,
            int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        int colIdx = z * acc.n + x;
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
            acc.structureCount++;
            acc.recordRayAlpha(x, y, z, BlockStateFlagBit.GLASS_SHELL.isSet(flags) ? 0.65f : 0.90f);
            recordSpecialVoxel(acc, flags, topMat, sideMat, rawArgb, y);
        } else if (BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)) {
            float op = Math.clamp(descriptors.opaqueRatio(sid), 0.15f, 0.99f);
            acc.sigmaTotal += -Math.log(1.0 - op);
            if (BlockStateFlagBit.NATURAL_LEAVES.isSet(flags)) {
                acc.naturalLeafSamples++;
            }
            acc.recordRayAlpha(x, y, z, op);
            acc.canopy.record(topMat, sideMat, tinted, false, 1,
                    tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, foliageTintArgb) : rawArgb, y, topLayer);
        } else if (BlockStateFlagBit.FLUID.isSet(flags)) {
            boolean translucent = BlockStateFlagBit.TRANSLUCENT.isSet(flags);
            acc.recordRayAlpha(x, y, z, translucent ? 0.74f : 1.0f);
            acc.fluid.record(topMat, sideMat, tinted, false, translucent, topLayer ? 2 : 1,
                    tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, waterTintArgb) : rawArgb,
                    rawArgb, y, topLayer);
        } else if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags)
                || BlockStateFlagBit.THIN_OVERLAY.isSet(flags)
                || BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(flags)) {
            float avgH = descriptors.floraAvgHeightBlocks(sid);
            if (BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(flags)) {
                avgH = Math.max(avgH, 1.0f);
            }
            acc.addFlora(colIdx, BlockStateFlagBit.DOUBLE_PLANT_UPPER.isSet(flags),
                    tinted ? normalizeTintedFloraRgb(rawArgb, grassTintArgb) : rawArgb,
                    descriptors.floraTopCoverage(sid), avgH);
        } else if (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags) || descriptors.opaqueRatio(sid) >= 0.45f) {
            boolean isStructure = BlockStateFlagBit.STRUCTURE.isSet(flags);
            boolean isVerticalLog = BlockStateFlagBit.VERTICAL_LOG.isSet(flags);
            acc.solidFillCount++;
            if (isStructure) {
                acc.structureCount++;
            }
            if (isVerticalLog) {
                acc.verticalLogCount++;
                acc.trunkSupportSigma += 0.65;
            }
            acc.recordRayAlpha(x, y, z, BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                    ? 1.0f : Math.clamp(descriptors.opaqueRatio(sid), 0.45f, 1.0f));
            if (y > acc.maxSolidY) {
                acc.maxSolidY = y;
            }
            if (onBoundary) {
                acc.hasBoundarySolid = true;
                if (y > acc.maxBoundarySolidY) {
                    acc.maxBoundarySolidY = y;
                }
            }
            int tintedArgb = tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, grassTintArgb) : rawArgb;
            if (acc.fallbackTopMat == 0 || y >= acc.maxSolidY) {
                acc.fallbackTopMat = topMat;
                acc.fallbackSideMat = sideMat;
                acc.fallbackTinted = tinted;
                acc.fallbackArgb = tintedArgb;
            }
            if (exposed) {
                boolean grassSide = BlockStateFlagBit.GRASS_SIDE_OVERLAY.isSet(flags);
                int voteWeight = isStructure ? 5 : ((topLayer && grassSide) ? 4 : 2);
                acc.solid.record(topMat, sideMat, tinted, grassSide, voteWeight, tintedArgb, y, topLayer);
            }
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
            if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags)
                    || BlockStateFlagBit.THIN_OVERLAY.isSet(flags)
                    || BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(flags)) {
                int argb = descriptors.proxyArgb(sid);
                // 2-block tall flora carry: upper half sitting on the cell top carries full ribbon height.
                float carryH = BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(flags)
                        ? Math.max(1.5f, descriptors.floraAvgHeightBlocks(sid) * 2.0f)
                        : descriptors.floraAvgHeightBlocks(sid);
                acc.addFlora(i, BlockStateFlagBit.DOUBLE_PLANT_UPPER.isSet(flags),
                        BlockStateFlagBit.BIOME_TINTED.isSet(flags)
                                ? normalizeTintedFloraRgb(argb, grassTintArgb) : argb,
                        descriptors.floraTopCoverage(sid), carryH);
            }
        }
        return anyFluidAbove;
    }

    private static void resolveMacroCellIntoSoa(
            CellAccum acc, int lodLevel, int grassTintArgb, int foliageTintArgb, int waterTintArgb,
            boolean aboveHasFluid, int waterDepthBlocks, int seabedRgb, MacroCellGridSoa out, int idx) {
        int solidTotal = acc.solidFillCount + acc.fluid.samples;
        float solidFill = (float) solidTotal / (float) acc.vol;
        float alphaX = acc.computeAxisAlpha(acc.transX);
        float alphaY = acc.computeAxisAlpha(acc.transY);
        float alphaZ = acc.computeAxisAlpha(acc.transZ);
        float maxDirAlpha = Math.max(Math.max(alphaX, alphaZ), alphaY);

        double effectiveSigma = acc.sigmaTotal + (acc.naturalLeafSamples > 0 ? acc.trunkSupportSigma : 0.0);
        float canopySurvival = (float) (1.0 - Math.exp(-effectiveSigma / (double) acc.slice));
        float tau = MacroVoxelDownsampler.canopyThresholdForLod(lodLevel);

        int nonLogSolidCount = Math.max(0, acc.solidFillCount - acc.verticalLogCount);
        double logFillY = (double) acc.verticalLogCount / (double) acc.vol;
        double trunkLimit = Math.pow(acc.n, -1.5);
        boolean denseLogStructure = acc.verticalLogCount > 0 && logFillY >= trunkLimit;
        boolean k1CanopyBeatsSolid = acc.naturalLeafSamples > 0
                && canopySurvival >= tau
                && nonLogSolidCount == 0
                && acc.fluid.samples == 0
                && logFillY < trunkLimit;

        if (k1CanopyBeatsSolid
                || (!denseLogStructure && acc.canopy.samples > 0 && canopySurvival >= tau
                        && acc.canopy.samples > solidTotal && !acc.hasBoundarySolid)) {
            writeCanopyCell(acc, canopySurvival, (float) effectiveSigma, alphaX, alphaY, alphaZ, foliageTintArgb, out, idx);
            return;
        }
        boolean structureSurvives = acc.structureCount > 0 && maxDirAlpha >= PorterDuffPyramidRollup.STRUCTURE_SURVIVAL_FLOOR;
        boolean dustSpeck = !acc.hasBoundarySolid && acc.structureCount == 0
                && acc.maxEmit < MacroVoxelDownsampler.NIGHT_EMISSIVE_MAX_THRESHOLD
                && acc.canopy.samples == 0 && acc.fluid.samples == 0
                && solidFill < PorterDuffPyramidRollup.DUST_SPECK_FLOOR
                && maxDirAlpha < PorterDuffPyramidRollup.STRUCTURE_SURVIVAL_FLOOR;
        if (!dustSpeck && (solidFill >= 0.25f || maxDirAlpha >= 0.25f || acc.hasBoundarySolid
                || denseLogStructure || (structureSurvives && acc.solidFillCount > 0))) {
            boolean preferFluid = acc.fluid.samples > 0 && !aboveHasFluid
                    && (acc.fluid.samples >= acc.solidFillCount
                            || acc.fluid.topLayerCount > acc.solid.topLayerCount);
            if (preferFluid) {
                writeFluidCell(acc, solidFill, lodLevel, waterTintArgb, aboveHasFluid, waterDepthBlocks, seabedRgb,
                        alphaX, alphaY, alphaZ, out, idx);
                return;
            }
            if (acc.solidFillCount > 0) {
                writeSolidCell(acc, solidFill, grassTintArgb, alphaX, alphaY, alphaZ, out, idx);
                return;
            }
            writeFluidCell(acc, solidFill, lodLevel, waterTintArgb, aboveHasFluid, waterDepthBlocks, seabedRgb,
                    alphaX, alphaY, alphaZ, out, idx);
            return;
        }
        if (acc.canopy.samples > 0 && canopySurvival >= tau) {
            writeCanopyCell(acc, canopySurvival, (float) effectiveSigma, alphaX, alphaY, alphaZ, foliageTintArgb, out, idx);
            return;
        }
        if (lodLevel <= 2) {
            float minColDensity = 0.125f;
            float colDensity = (float) acc.column.samples / (float) acc.vol;
            if (acc.maxVerticalCol >= Math.max(1, acc.n / 2) && acc.column.samples > 0 && colDensity >= minColDensity) {
                int w = acc.column.winner();
                boolean tinted = w >= 0 && acc.column.tinted[w];
                int colTint = tinted ? grassTintArgb : 0xFFFFFFFF;
                float op = Math.clamp((float) acc.maxVerticalCol / (float) acc.n, 0.45f, 1.0f);
                int effectiveMaxY = Math.max(w >= 0 ? acc.column.maxY : -1, acc.maxBoundarySolidY);
                int cellFlags = FLAG_SOLID | (tinted ? (FLAG_TOP_TINTED | FLAG_SIDE_TINTED) : 0)
                        | (acc.hasBoundarySolid ? FLAG_BOUNDARY_SOLID_ANCHOR : 0);
                out.setCellFull(idx, cellFlags,
                        w >= 0 ? acc.column.topMats[w] : 0, w >= 0 ? acc.column.sideMats[w] : 0,
                        colTint, colTint, acc.column.avgArgb(), 2, acc.maxEmit,
                        acc.hasBoundarySolid ? packCellDrop4(acc.n, effectiveMaxY, false) : 0, 0, op, 1.0f - op * 0.5f,
                        0f, 0f, alphaX, alphaY, alphaZ, colDensity, 0.0f);
                return;
            }
        }
        boolean isGlass = acc.portalCount == 0
                && (acc.glassCount >= Math.max(1, acc.slice / 2)
                        || (acc.glassCount > 0 && maxDirAlpha >= PorterDuffPyramidRollup.STRUCTURE_SURVIVAL_FLOOR));
        if (acc.portalCount > 0 || isGlass || acc.staticBeCount >= Math.max(1, acc.vol / 4)) {
            float op = acc.portalCount > 0 ? 0.95f : 0.60f;
            int effectiveMaxY = Math.max(acc.maxSpecialY, acc.maxBoundarySolidY);
            int cellFlags = FLAG_SOLID | FLAG_STRUCTURE | (isGlass ? FLAG_GLASS : 0)
                    | (acc.hasBoundarySolid ? FLAG_BOUNDARY_SOLID_ANCHOR : 0);
            float specFill = (float) (acc.portalCount + acc.glassCount + acc.staticBeCount) / (float) acc.vol;
            out.setCellFull(idx, cellFlags,
                    acc.specialTopMat, acc.specialSideMat, 0xFFFFFFFF, 0xFFFFFFFF, acc.specialArgb,
                    3, acc.maxEmit, packCellDrop4(acc.n, effectiveMaxY, false), 0, op, 1.0f - op * 0.4f, 0f, 0f,
                    alphaX, alphaY, alphaZ, specFill, 0.0f);
            return;
        }
        if (acc.maxEmit >= MacroVoxelDownsampler.NIGHT_VILLAGE_EMISSION_THRESHOLD) {
            out.setCellFull(idx, 0, 0, 0, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFD88A, 3, acc.maxEmit, 0, 0,
                    0.15f, 1.0f, 0f, 0f, alphaX, alphaY, alphaZ, 0.0f, 0.0f);
        }
    }

    private static void writeCanopyCell(
            CellAccum acc, float canopySurvival, float effectiveSigma,
            float alphaX, float alphaY, float alphaZ, int foliageTintArgb, MacroCellGridSoa out, int idx) {
        int w = acc.canopy.winner();
        boolean tinted = w >= 0 && acc.canopy.tinted[w];
        int faceTint = tinted ? foliageTintArgb : 0xFFFFFFFF;
        int ao = Math.clamp(Math.round((1.0f - canopySurvival * 0.55f) * 3.0f), 1, 3);
        int effectiveMaxY = Math.max(acc.canopy.maxY, acc.maxBoundarySolidY);
        int cellFlags = FLAG_SOLID | FLAG_CANOPY | (tinted ? (FLAG_TOP_TINTED | FLAG_SIDE_TINTED) : 0)
                | (acc.hasBoundarySolid ? FLAG_BOUNDARY_SOLID_ANCHOR : 0);
        float volFill = (float) (acc.canopy.samples + acc.verticalLogCount) / (float) acc.vol;
        // Store per-column normalized optical depth (effectiveSigma / slice) so 2x2x2 rollup (sum/4) is scale-invariant.
        float perColumnSigma = (float) (effectiveSigma / (double) Math.max(1, acc.slice));
        out.setCellFull(idx, cellFlags, w >= 0 ? acc.canopy.topMats[w] : 0, w >= 0 ? acc.canopy.sideMats[w] : 0,
                faceTint, faceTint, acc.canopy.avgArgb(), ao, acc.maxEmit,
                packCellDrop4(acc.n, effectiveMaxY, false), 0, canopySurvival, 1.0f - canopySurvival * 0.7f, 0f, 0f,
                alphaX, alphaY, alphaZ, volFill, perColumnSigma);
    }

    private static void writeFluidCell(
            CellAccum acc, float solidFill, int lodLevel, int waterTintArgb,
            boolean aboveHasFluid, int waterDepthBlocks, int seabedRgb,
            float alphaX, float alphaY, float alphaZ, MacroCellGridSoa out, int idx) {
        int w = acc.fluid.winner();
        boolean tinted = w >= 0 && acc.fluid.tinted[w];
        boolean translucent = w >= 0 && acc.fluid.translucent[w];
        boolean exposedTop = (acc.fluid.maxY < acc.n - 1) || !aboveHasFluid;
        int effectiveMaxY = Math.max(acc.fluid.maxY, acc.maxBoundarySolidY);
        boolean allowFluidInset = exposedTop && acc.maxBoundarySolidY < effectiveMaxY;
        float alphaNorm = acc.fluid.avgAlphaNorm();
        float lumaNorm = acc.fluid.avgRawLumaNorm();
        int faceTint = (tinted && translucent && lodLevel >= 1)
                ? encodeMacroWaterArgb(waterTintArgb, seabedRgb, waterDepthBlocks)
                : (tinted ? waterTintArgb : 0xFFFFFFFF);
        int macroWaterHueOrAo = (tinted && translucent && lodLevel >= 1)
                ? quantizeSeabedHue2(seabedRgb)
                : 3;
        float op = translucent ? Math.clamp(solidFill * 1.15f, 0.55f, 0.95f) : 1.0f;
        int cellFlags = FLAG_SOLID | FLAG_FLUID
                | (tinted ? (FLAG_TOP_TINTED | FLAG_SIDE_TINTED) : 0)
                | (translucent ? FLAG_TRANSLUCENT_FLUID : 0)
                | (exposedTop ? FLAG_EXPOSED_WATER_TOP : 0)
                | (acc.hasBoundarySolid ? FLAG_BOUNDARY_SOLID_ANCHOR : 0);
        out.setCellFull(idx, cellFlags, w >= 0 ? acc.fluid.topMats[w] : 0, w >= 0 ? acc.fluid.sideMats[w] : 0,
                faceTint, faceTint, acc.fluid.avgArgb(), macroWaterHueOrAo, acc.maxEmit,
                packCellDrop4(acc.n, effectiveMaxY, allowFluidInset), 0, op,
                translucent ? (1.0f - op * 0.5f) : 0.0f, alphaNorm, lumaNorm,
                alphaX, alphaY, alphaZ, solidFill, 0.0f);
    }

    private static void writeSolidCell(
            CellAccum acc, float solidFill, int grassTintArgb,
            float alphaX, float alphaY, float alphaZ, MacroCellGridSoa out, int idx) {
        int w = acc.solid.winner();
        boolean hasExposed = acc.solid.samples > 0 && w >= 0;
        int topMat = hasExposed ? acc.solid.topMats[w] : acc.fallbackTopMat;
        int sideMat = hasExposed ? acc.solid.sideMats[w] : acc.fallbackSideMat;
        boolean tinted = hasExposed
                ? (acc.solid.tinted[w] || acc.solid.grassSide[w])
                : acc.fallbackTinted;
        int volumeAlbedo = hasExposed ? acc.solid.avgArgb() : acc.fallbackArgb;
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
                int splatRgb = topTinted ? MacroVoxelDownsampler.lerpArgb(grassTintArgb, fArgb, cov) : fArgb;
                topColor = (covAlpha << 24) | (splatRgb & 0x00FFFFFF);
                topTinted = true;
                splatted = true;
            }
        }
        float op = Math.clamp(Math.max(solidFill * 1.25f, Math.max(Math.max(alphaX, alphaZ), alphaY)), 0.5f, 1.0f);
        int cellFlags = FLAG_SOLID | FLAG_TERRAIN_SOLID
                | (acc.structureCount > 0 ? FLAG_STRUCTURE : 0)
                | (topTinted ? FLAG_TOP_TINTED : 0) | (tinted ? FLAG_SIDE_TINTED : 0)
                | (splatted ? FLAG_FLORA_SPLATTED : 0)
                | (acc.hasBoundarySolid ? FLAG_BOUNDARY_SOLID_ANCHOR : 0);
        // Use acc.maxSolidY (not acc.solid.maxY): an unexposed solid block above exposed lower rock
        // is provably buried beneath solid terrain above, so dropping topDrop4 below acc.maxSolidY
        // would punch a fake 1-block internal slit and emit phantom rock faces inside cave ceilings.
        int maxY = Math.max(acc.maxSolidY, acc.maxBoundarySolidY);
        out.setCellFull(idx, cellFlags, topMat, sideMat,
                topColor, sideColor, volumeAlbedo, 3, acc.maxEmit,
                packCellDrop4(acc.n, maxY, false), 0, op, 1.0f - op * 0.8f, 0f, 0f,
                alphaX, alphaY, alphaZ, solidFill, 0.0f);
    }

    private static int packCellDrop4(int cellDim, int maxFilledY, boolean fluidInset) {
        int clampedMax = maxFilledY >= 0 ? Math.min(maxFilledY, cellDim - 1) : (cellDim - 1);
        int dropBlocks = (cellDim - 1) - clampedMax;
        if (cellDim >= 16) {
            return Math.clamp(dropBlocks, 0, 15);
        }
        return QuadData.packTopDrop4(Math.clamp(dropBlocks, 0, 7), fluidInset);
    }

    /**
     * Converts a biome-tinted greyscale flora sprite mean ({@code ~0x93} luma) into tint space
     * relative to {@code grassTintArgb} so GPU multiplication by {@code grass_block_top} texture
     * ({@code ~0.58} luma) never double-darkens splatted meadows into dark blotches.
     */
    static int normalizeTintedFloraRgb(int rawSpriteArgb, int grassTintArgb) {
        int r = (rawSpriteArgb >>> 16) & 0xFF;
        int g = (rawSpriteArgb >>> 8) & 0xFF;
        int b = rawSpriteArgb & 0xFF;
        double luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        double scale = Math.clamp(242.0 / Math.max(38.0, luma), 0.90, 1.75);
        int normSprite = packRgb(
                (int) Math.round(r * scale),
                (int) Math.round(g * scale),
                (int) Math.round(b * scale));
        return MacroVoxelDownsampler.multiplyArgb(normSprite, grassTintArgb);
    }

    static int packRgb(int r, int g, int b) {
        return 0xFF000000 | (Math.clamp(r, 0, 255) << 16) | (Math.clamp(g, 0, 255) << 8) | Math.clamp(b, 0, 255);
    }
}
