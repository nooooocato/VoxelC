package dev.voxelc.lod;

import dev.voxelc.lod.deco.DecoRoutingPolicy;
import dev.voxelc.lod.ir.SectionVisualIR;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.streaming.VoxelSectionView;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.Arrays;
import java.util.Objects;

/**
 * Zero-allocation thread-local flat-SoA optical and geometric macro-voxel cell aggregator for
 * Clipmap {@code LOD 1..3} ({@code FR-5}), plus {@code ~8 KB} L1d {@code LOD 1 (8^3) -> LOD 2
 * (4^3)} {@code 2×2×2} folding preserving {@code min(topDrop4)} and {@code
 * max(exposedWaterTopSky)}.
 */
public final class MacroCellAggregator {

    static final float DEFAULT_FLUID_ALPHA = 0.71f;
    private static final float DEFAULT_FLUID_MEAN_LUMA = 0.72f;
    private static final double WATER_ABSORPTION_BETA = 0.22;
    private static final int DEEP_SEABED_FALLBACK_ARGB = 0xFF4A5044;

    static final int FLAG_SOLID = 1;
    static final int FLAG_FLORA_SPLATTED = 1 << 3;
    static final int FLAG_FLUID = 1 << 4;
    static final int FLAG_TRANSLUCENT_FLUID = 1 << 5;
    static final int FLAG_GLASS = 1 << 6;
    static final int FLAG_EXPOSED_WATER_TOP = 1 << 7;
    static final int FLAG_TERRAIN_SOLID = 1 << 8;
    static final int FLAG_BOUNDARY_SOLID_ANCHOR = 1 << 9;
    static final int FLAG_CANOPY = 1 << 10;
    static final int FLAG_STRUCTURE = 1 << 11;
    static final int FLAG_FLUID_INSET = 1 << 12;
    static final int FLAG_VERTICAL_LOG = 1 << 13;
    static final int FLAG_FLUID_SIDE_EXPOSED = 1 << 14;

    static final int PROXY_P0 = 1;
    static final int PROXY_P1 = 1 << 1;
    static final int PROXY_P2 = 1 << 2;
    static final int PROXY_P3 = 1 << 3;
    static final int PROXY_ALL = PROXY_P0 | PROXY_P1 | PROXY_P2 | PROXY_P3;

    private static final long NON_SIMPLE_OPAQUE_MASK =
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
                    | BlockStateFlagBit.PERFORATED_SOLID.mask()
                    | BlockStateFlagBit.TRANSLUCENT.mask();

    private static final ThreadLocal<MacroScratch> SCRATCH =
            ThreadLocal.withInitial(MacroScratch::new);

    private MacroCellAggregator() {}

    /** Reusable flat primitive SoA grid for {@code LOD 1..4} ({@code <= 4096} cells). */
    public static final class MacroCellGridSoa {
        final short[] flags;
        final byte[] porosityAo,
                emittedLight,
                haloBlkLight,
                emissiveClusterCount,
                topDrop4,
                exposedWaterTopSky;
        final int[] faceMat6, topArgb, sideArgb, volumeAlbedo, faceSky4Packed, faceBlk4Packed;
        final byte[] faceTintMask6, faceQuadMask, faceSkyStampedMask, faceBlkStampedMask;
        final float[] opacity, skyVis, fluidAlphaNorm, fluidLumaNorm;
        final float[] alphaX, alphaY, alphaZ, volumeFill, sigmaTotal;
        public int cellsPerAxis;
        int cellDim, lodLevel, maxEmittedLight, maxHaloBlkLight;
        short visibilityMask = SectionVisibilityBuilder.ALL_VISIBLE;
        int presentProxyMask = PROXY_ALL;
        boolean allOpaqueBuried;
        boolean hasBeaconEmitter;
        int[] haloStates;

        MacroCellGridSoa(int maxCells) {
            this.flags = new short[maxCells];
            this.porosityAo = new byte[maxCells];
            this.emittedLight = new byte[maxCells];
            this.haloBlkLight = new byte[maxCells];
            this.emissiveClusterCount = new byte[maxCells];
            this.topDrop4 = new byte[maxCells];
            this.exposedWaterTopSky = new byte[maxCells];
            this.faceMat6 = new int[maxCells * 6];
            this.faceTintMask6 = new byte[maxCells];
            this.faceQuadMask = new byte[maxCells];
            this.faceSky4Packed = new int[maxCells];
            this.faceSkyStampedMask = new byte[maxCells];
            this.faceBlk4Packed = new int[maxCells];
            this.faceBlkStampedMask = new byte[maxCells];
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
            this.maxHaloBlkLight = 0;
            this.visibilityMask = SectionVisibilityBuilder.ALL_VISIBLE;
            this.presentProxyMask = PROXY_ALL;
            this.allOpaqueBuried = false;
            this.hasBeaconEmitter = false;
            this.haloStates = null;
            int total = cellsPerAxis * cellsPerAxis * cellsPerAxis;
            Arrays.fill(flags, 0, total, (short) 0);
            Arrays.fill(faceMat6, 0, total * 6, 0);
            Arrays.fill(faceTintMask6, 0, total, (byte) 0);
            Arrays.fill(faceQuadMask, 0, total, (byte) 0);
            Arrays.fill(faceSky4Packed, 0, total, 0);
            Arrays.fill(faceSkyStampedMask, 0, total, (byte) 0);
            Arrays.fill(faceBlk4Packed, 0, total, 0);
            Arrays.fill(faceBlkStampedMask, 0, total, (byte) 0);
            Arrays.fill(haloBlkLight, 0, total, (byte) 0);
            Arrays.fill(emissiveClusterCount, 0, total, (byte) 0);
            Arrays.fill(emittedLight, 0, total, (byte) 0);
            Arrays.fill(exposedWaterTopSky, 0, total, (byte) 0);
            Arrays.fill(alphaX, 0, total, 0.0f);
            Arrays.fill(alphaY, 0, total, 0.0f);
            Arrays.fill(alphaZ, 0, total, 0.0f);
            Arrays.fill(volumeFill, 0, total, 0.0f);
            Arrays.fill(sigmaTotal, 0, total, 0.0f);
        }

        public int index(int x, int y, int z) {
            return (y * cellsPerAxis + z) * cellsPerAxis + x;
        }

        public boolean isSolid(int i) {
            return (flags[i] & FLAG_SOLID) != 0;
        }

        public int faceMat(int i, int d) {
            return faceMat6[i * 6 + d];
        }

        void setFaceMat(int i, int d, int mat) {
            faceMat6[i * 6 + d] = mat;
        }

        int faceTintMask(int i) {
            return faceTintMask6[i] & 0x3F;
        }

        public boolean isFaceTinted(int i, int d) {
            return (faceTintMask6[i] & (1 << d)) != 0;
        }

        void setFaceTintMask(int i, int mask6) {
            faceTintMask6[i] = (byte) (mask6 & 0x3F);
        }

        void setFaceTinted(int i, int d, boolean tinted) {
            int bit = 1 << d;
            faceTintMask6[i] =
                    (byte)
                            (tinted
                                    ? ((faceTintMask6[i] & 0x3F) | bit)
                                    : ((faceTintMask6[i] & 0x3F) & ~bit));
        }

        void setFaceQuadStamped(int i, int d) {
            faceQuadMask[i] = (byte) ((faceQuadMask[i] & 0x3F) | (1 << d));
        }

        boolean isFaceQuadStamped(int i, int d) {
            return (faceQuadMask[i] & (1 << d)) != 0;
        }

        boolean hasAnyFaceQuadStamped(int i) {
            return (faceQuadMask[i] & 0x3F) != 0;
        }

        void recordFaceSky4(int i, int d, int sky4) {
            int clamped = Math.clamp(sky4, 0, 15);
            int bit = 1 << d;
            int shift = d << 2;
            if ((faceSkyStampedMask[i] & bit) == 0) {
                faceSky4Packed[i] = (faceSky4Packed[i] & ~(0xF << shift)) | (clamped << shift);
                faceSkyStampedMask[i] = (byte) ((faceSkyStampedMask[i] & 0x3F) | bit);
            } else {
                int prev = (faceSky4Packed[i] >>> shift) & 0xF;
                if (clamped > prev) {
                    faceSky4Packed[i] = (faceSky4Packed[i] & ~(0xF << shift)) | (clamped << shift);
                }
            }
        }

        boolean hasFaceSky4(int i, int d) {
            return (faceSkyStampedMask[i] & (1 << d)) != 0;
        }

        boolean hasAnyFaceSky4(int i) {
            return (faceSkyStampedMask[i] & 0x3F) != 0;
        }

        int faceSky4(int i, int d) {
            return (faceSky4Packed[i] >>> (d << 2)) & 0xF;
        }

        int maxStampedFaceSky4(int i) {
            int mask = faceSkyStampedMask[i] & 0x3F;
            if (mask == 0) {
                return -1;
            }
            int packed = faceSky4Packed[i];
            int best = 0;
            for (int d = 0; d < 6; d++) {
                if ((mask & (1 << d)) != 0) {
                    int s = (packed >>> (d << 2)) & 0xF;
                    if (s > best) {
                        best = s;
                    }
                }
            }
            return best;
        }

        int avgStampedFaceSky4(int i) {
            return avgStampedFaceNibble4(faceSky4Packed[i], faceSkyStampedMask[i] & 0x3F);
        }

        void recordFaceBlk4(int i, int d, int blk4) {
            int clamped = Math.clamp(blk4, 0, 15);
            int bit = 1 << d;
            int shift = d << 2;
            if ((faceBlkStampedMask[i] & bit) == 0) {
                faceBlk4Packed[i] = (faceBlk4Packed[i] & ~(0xF << shift)) | (clamped << shift);
                faceBlkStampedMask[i] = (byte) ((faceBlkStampedMask[i] & 0x3F) | bit);
            } else {
                int prev = (faceBlk4Packed[i] >>> shift) & 0xF;
                if (clamped > prev) {
                    faceBlk4Packed[i] = (faceBlk4Packed[i] & ~(0xF << shift)) | (clamped << shift);
                }
            }
        }

        boolean hasFaceBlk4(int i, int d) {
            return (faceBlkStampedMask[i] & (1 << d)) != 0;
        }

        boolean hasAnyFaceBlk4(int i) {
            return (faceBlkStampedMask[i] & 0x3F) != 0;
        }

        int faceBlk4(int i, int d) {
            return (faceBlk4Packed[i] >>> (d << 2)) & 0xF;
        }

        int avgStampedFaceBlk4(int i) {
            return avgStampedFaceNibble4(faceBlk4Packed[i], faceBlkStampedMask[i] & 0x3F);
        }

        private static int avgStampedFaceNibble4(int packed, int mask) {
            if (mask == 0) {
                return -1;
            }
            int sum = 0;
            int count = 0;
            for (int d = 0; d < 6; d++) {
                if ((mask & (1 << d)) != 0) {
                    sum += (packed >>> (d << 2)) & 0xF;
                    count++;
                }
            }
            return count > 0 ? (sum + (count >>> 1)) / count : -1;
        }

        void copyFaceSkyFrom(MacroCellGridSoa src, int srcIdx, int dstIdx) {
            faceSky4Packed[dstIdx] = src.faceSky4Packed[srcIdx];
            faceSkyStampedMask[dstIdx] = src.faceSkyStampedMask[srcIdx];
            faceBlk4Packed[dstIdx] = src.faceBlk4Packed[srcIdx];
            faceBlkStampedMask[dstIdx] = src.faceBlkStampedMask[srcIdx];
        }

        boolean isFloraSplatted(int i) {
            return (flags[i] & FLAG_FLORA_SPLATTED) != 0;
        }

        boolean isFluid(int i) {
            return (flags[i] & FLAG_FLUID) != 0;
        }

        boolean isTranslucentFluid(int i) {
            return (flags[i] & FLAG_TRANSLUCENT_FLUID) != 0;
        }

        boolean isGlass(int i) {
            return (flags[i] & FLAG_GLASS) != 0;
        }

        boolean hasExposedWaterTop(int i) {
            return (flags[i] & FLAG_EXPOSED_WATER_TOP) != 0;
        }

        boolean isTerrainSolid(int i) {
            return (flags[i] & FLAG_TERRAIN_SOLID) != 0;
        }

        boolean hasBoundarySolidAnchor(int i) {
            return (flags[i] & FLAG_BOUNDARY_SOLID_ANCHOR) != 0;
        }

        boolean isCanopy(int i) {
            return (flags[i] & FLAG_CANOPY) != 0;
        }

        boolean isStructure(int i) {
            return (flags[i] & FLAG_STRUCTURE) != 0;
        }

        boolean isFluidInset(int i) {
            return (flags[i] & FLAG_FLUID_INSET) != 0;
        }

        boolean isVerticalLog(int i) {
            return (flags[i] & FLAG_VERTICAL_LOG) != 0;
        }

        boolean isFluidSideExposed(int i) {
            return (flags[i] & FLAG_FLUID_SIDE_EXPOSED) != 0;
        }

        int topDrop4(int i) {
            return topDrop4[i] & 0xF;
        }

        int exposedWaterTopSky(int i) {
            return exposedWaterTopSky[i] & 0xF;
        }

        int emittedLight(int i) {
            return emittedLight[i] & 0xF;
        }

        int haloBlkLight(int i) {
            return haloBlkLight[i] & 0xF;
        }

        int emissiveClusterCount(int i) {
            return emissiveClusterCount[i] & 0xFF;
        }

        int porosityAo(int i) {
            return porosityAo[i] & 3;
        }

        void setCell(
                int i,
                int cellFlags,
                int topM,
                int sideM,
                int tintMask6,
                int topC,
                int sideC,
                int volAlbedo,
                int ao,
                int emit,
                int drop4,
                int waterTopSky,
                float op,
                float sv,
                float fAlpha,
                float fLuma) {
            setUniformMats(i, topM, sideM, tintMask6);
            setCellMetrics(
                    i,
                    cellFlags,
                    topC,
                    sideC,
                    volAlbedo,
                    ao,
                    emit,
                    drop4,
                    waterTopSky,
                    op,
                    sv,
                    fAlpha,
                    fLuma,
                    op,
                    op,
                    op,
                    op,
                    0.0f);
        }

        void setUniformMats(int i, int topM, int sideM, int tintMask6) {
            int b = i * 6;
            faceMat6[b] = sideM;
            faceMat6[b + 1] = sideM;
            faceMat6[b + 2] = topM;
            faceMat6[b + 3] = sideM;
            faceMat6[b + 4] = sideM;
            faceMat6[b + 5] = sideM;
            faceTintMask6[i] = (byte) (tintMask6 & 0x3F);
        }

        void copyMaterialsFrom(MacroCellGridSoa src, int srcIdx, int dstIdx) {
            System.arraycopy(src.faceMat6, srcIdx * 6, faceMat6, dstIdx * 6, 6);
            faceTintMask6[dstIdx] = src.faceTintMask6[srcIdx];
        }

        void setCellMetrics(
                int i,
                int cellFlags,
                int topC,
                int sideC,
                int volAlbedo,
                int ao,
                int emit,
                int drop4,
                int waterTopSky,
                float op,
                float sv,
                float fAlpha,
                float fLuma,
                float ax,
                float ay,
                float az,
                float volFill,
                float sigma) {
            setCellMetrics(
                    i,
                    cellFlags,
                    topC,
                    sideC,
                    volAlbedo,
                    ao,
                    emit,
                    emit,
                    emit >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD ? 1 : 0,
                    drop4,
                    waterTopSky,
                    op,
                    sv,
                    fAlpha,
                    fLuma,
                    ax,
                    ay,
                    az,
                    volFill,
                    sigma);
        }

        void setCellMetrics(
                int i,
                int cellFlags,
                int topC,
                int sideC,
                int volAlbedo,
                int ao,
                int emit,
                int haloBlk,
                int clusterCount,
                int drop4,
                int waterTopSky,
                float op,
                float sv,
                float fAlpha,
                float fLuma,
                float ax,
                float ay,
                float az,
                float volFill,
                float sigma) {
            int clampedEmit = Math.clamp(emit, 0, 15);
            int clampedHalo = Math.clamp(Math.max(clampedEmit, haloBlk), 0, 15);
            flags[i] = (short) cellFlags;
            topArgb[i] = topC;
            sideArgb[i] = sideC;
            volumeAlbedo[i] = volAlbedo;
            porosityAo[i] = (byte) (ao & 3);
            emittedLight[i] = (byte) clampedEmit;
            haloBlkLight[i] = (byte) clampedHalo;
            emissiveClusterCount[i] = (byte) Math.clamp(clusterCount, 0, 255);
            topDrop4[i] = (byte) (drop4 & 0xF);
            exposedWaterTopSky[i] = (byte) (waterTopSky & 0xF);
            opacity[i] = op;
            skyVis[i] = sv;
            fluidAlphaNorm[i] = fAlpha;
            fluidLumaNorm[i] = fLuma;
            alphaX[i] = ax;
            alphaY[i] = ay;
            alphaZ[i] = az;
            volumeFill[i] = volFill;
            sigmaTotal[i] = sigma;
            if (clampedEmit > maxEmittedLight) maxEmittedLight = clampedEmit;
            if (clampedHalo > maxHaloBlkLight) maxHaloBlkLight = clampedHalo;
        }

        MacroVoxelDownsampler.MacroCell toRecord(int i) {
            int f = flags[i] & 0xFFFF;
            if ((f & FLAG_SOLID) == 0 && (emittedLight[i] & 0xF) == 0) {
                return MacroVoxelDownsampler.MacroCell.EMPTY;
            }
            int tMask = faceTintMask(i);
            return new MacroVoxelDownsampler.MacroCell(
                    (f & FLAG_SOLID) != 0,
                    faceMat(i, 2),
                    faceMat(i, 0),
                    topArgb[i],
                    sideArgb[i],
                    (tMask & (1 << 2)) != 0,
                    (tMask & 0b110011) != 0,
                    (f & FLAG_FLORA_SPLATTED) != 0,
                    porosityAo[i] & 3,
                    emittedLight[i] & 0xF,
                    opacity[i],
                    skyVis[i],
                    volumeAlbedo[i],
                    (f & FLAG_FLUID) != 0,
                    (f & FLAG_TRANSLUCENT_FLUID) != 0,
                    topDrop4[i] & 0xF,
                    (f & FLAG_GLASS) != 0);
        }
    }

    private static final class MacroScratch {
        final int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        final int[] cellStates = new int[4096];
        final boolean[] cellExposed = new boolean[4096];
        final int[] aboveStates = new int[256];
        final boolean[] macroOpaqueCells = new boolean[4096];
        final CellAccum accum = new CellAccum();
        final MacroCellGridSoa primaryGrid = new MacroCellGridSoa(4096);
        final MacroCellGridSoa singleCellScratch = new MacroCellGridSoa(1);
    }

    /**
     * Builds a flat primitive SoA macro grid for {@code lod ∈ [1..4]} directly into the
     * thread-local scratchpad ({@code 0 B} steady-state heap allocation) using exposed-surface-only
     * voting.
     */
    public static MacroCellGridSoa buildGridSoaIntoScratch(
            VoxelSectionView snapshot,
            int lod,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb) {
        return buildGridSoaIntoScratch(
                snapshot, lod, descriptors, grassTintArgb, foliageTintArgb, waterTintArgb, null, 0);
    }

    /**
     * Builds a flat primitive SoA macro grid for {@code lod ∈ [1..4]} using an optional {@code 2.5
     * KB} bottom-up {@link SubmergedColumnCarrier} for cross-section kelp/seagrass/coral/seabed
     * optics.
     */
    public static MacroCellGridSoa buildGridSoaIntoScratch(
            VoxelSectionView snapshot,
            int lod,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            SubmergedColumnCarrier submergedCarrier,
            int sectionY) {
        return buildGridSoaIntoScratch(
                snapshot,
                lod,
                descriptors,
                grassTintArgb,
                foliageTintArgb,
                waterTintArgb,
                submergedCarrier,
                sectionY,
                false);
    }

    public static MacroCellGridSoa buildGridSoaIntoScratch(
            VoxelSectionView snapshot,
            int lod,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            SubmergedColumnCarrier submergedCarrier,
            int sectionY,
            boolean fine1m) {
        int clampedLod = Math.clamp(lod, 1, 4);
        int cellDim = (clampedLod == 1 && fine1m) ? 1 : (1 << clampedLod);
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
        SectionVisualIR irView = (snapshot instanceof SectionVisualIR ir) ? ir : null;
        if (clampedLod == 1
                && tryFastBuriedAllOpaqueSection(snapshot, irView, haloStates, descriptors)) {
            grid.visibilityMask = 0;
            grid.allOpaqueBuried = true;
            return grid;
        }
        SectionVisualIR waterTintIr =
                (irView != null && irView.hasPerCellWaterTintGrid()) ? irView : null;

        for (int my = 0; my < cellsPerAxis; my++) {
            int baseY = my * cellDim;
            int aboveY = Math.min(16, baseY + cellDim);
            int yBoundaryMask = (my == 0 ? 4 : 0) | (my == cellsPerAxis - 1 ? 8 : 0);
            for (int mz = 0; mz < cellsPerAxis; mz++) {
                int baseZ = mz * cellDim;
                int yzBoundaryMask =
                        yBoundaryMask | (mz == 0 ? 16 : 0) | (mz == cellsPerAxis - 1 ? 32 : 0);
                for (int mx = 0; mx < cellsPerAxis; mx++) {
                    int baseX = mx * cellDim;
                    int boundaryMask =
                            yzBoundaryMask | (mx == 0 ? 1 : 0) | (mx == cellsPerAxis - 1 ? 2 : 0);
                    int cellIdx = grid.index(mx, my, mz);
                    if (clampedLod == 1 && cellDim == 1) {
                        int i0 =
                                (baseY + 1) * VoxelSectionSnapshot.HALO_SLICE
                                        + (baseZ + 1) * VoxelSectionSnapshot.HALO_DIM
                                        + (baseX + 1);
                        int s0 = haloStates[i0];
                        if (s0 <= 0) {
                            continue;
                        }
                        if (tryWriteSimpleOpaque1x1x1(
                                haloStates,
                                s0,
                                baseX,
                                baseZ,
                                aboveY,
                                boundaryMask,
                                descriptors,
                                grid,
                                cellIdx)) {
                            macroOpaqueCells[cellIdx] = true;
                            opaqueCellCount++;
                            continue;
                        }
                    } else if (clampedLod == 1
                            && cellDim == 2
                            && tryWriteUniformSimpleOpaque2x2x2(
                                    haloStates,
                                    baseX,
                                    baseY,
                                    baseZ,
                                    aboveY,
                                    boundaryMask,
                                    descriptors,
                                    grid,
                                    cellIdx)) {
                        macroOpaqueCells[cellIdx] = true;
                        opaqueCellCount++;
                        continue;
                    }
                    if (!copyCellStatesAndExposureFromHalo(
                            haloStates,
                            baseX,
                            baseY,
                            baseZ,
                            cellDim,
                            slice,
                            descriptors,
                            cellStates,
                            cellExposed)) {
                        continue;
                    }
                    copyAboveStatesFromHalo(haloStates, baseX, aboveY, baseZ, cellDim, aboveStates);
                    int waterDepth = 4;
                    int seabedRgb = DEEP_SEABED_FALLBACK_ARGB;
                    if (clampedLod >= 1 && containsTranslucentFluid(cellStates, vol, descriptors)) {
                        long depthAndBed =
                                submergedCarrier != null
                                        ? submergedCarrier.resolveWaterCell(
                                                baseX,
                                                baseZ,
                                                cellDim,
                                                (sectionY << 4) + Math.min(15, baseY + cellDim - 1))
                                        : probeWaterColumnFromHalo(
                                                haloStates,
                                                descriptors,
                                                baseX,
                                                baseY,
                                                baseZ,
                                                cellDim);
                        waterDepth = (int) (depthAndBed >>> 32);
                        seabedRgb = (int) depthAndBed;
                    }
                    int cellWaterTintArgb =
                            waterTintIr != null
                                    ? waterTintIr.waterTintForLocalXz(
                                            baseX + (cellDim >>> 1), baseZ + (cellDim >>> 1))
                                    : waterTintArgb;
                    int translucentSubstrateRgb =
                            MacroOpticalTintHelper.containsStream0TranslucentSolid(
                                            cellStates, vol, descriptors)
                                    ? MacroOpticalTintHelper.resolveTranslucentSolidSubstrateRgb(
                                            haloStates,
                                            cellStates,
                                            baseX,
                                            baseY,
                                            baseZ,
                                            cellDim,
                                            sectionY,
                                            descriptors,
                                            submergedCarrier,
                                            grassTintArgb,
                                            cellWaterTintArgb)
                                    : 0;
                    scratch.accum.pendingTranslucentSubstrateRgb = translucentSubstrateRgb;
                    downsampleCellIntoSoa(
                            scratch.accum,
                            snapshot,
                            baseX,
                            baseY,
                            baseZ,
                            cellStates,
                            cellExposed,
                            aboveStates,
                            cellDim,
                            clampedLod,
                            boundaryMask,
                            descriptors,
                            grassTintArgb,
                            foliageTintArgb,
                            cellWaterTintArgb,
                            waterDepth,
                            seabedRgb,
                            grid,
                            cellIdx);
                    if (grid.isFluid(cellIdx) && grid.hasExposedWaterTop(cellIdx)) {
                        int topSky =
                                sampleWaterTopSky(
                                        snapshot,
                                        haloStates,
                                        descriptors,
                                        baseX,
                                        baseY,
                                        baseZ,
                                        cellDim,
                                        grid.topDrop4(cellIdx));
                        grid.exposedWaterTopSky[cellIdx] = (byte) topSky;
                    }
                    if (grid.isSolid(cellIdx)
                            && !grid.isFluid(cellIdx)
                            && !grid.isGlass(cellIdx)
                            && grid.opacity[cellIdx] >= 0.99f
                            && grid.volumeFill[cellIdx] >= 0.85f
                            && grid.topDrop4(cellIdx) == 0) {
                        macroOpaqueCells[cellIdx] = true;
                        opaqueCellCount++;
                    }
                }
            }
        }
        if (opaqueCellCount == totalCells) {
            grid.visibilityMask = 0;
            grid.allOpaqueBuried =
                    grid.presentProxyMask == 0
                            && areAllOuterFacesOccluded(snapshot, haloStates, descriptors);
        } else {
            grid.visibilityMask =
                    SectionVisibilityBuilder.buildFromCellOpaque(cellsPerAxis, macroOpaqueCells);
        }
        return grid;
    }

    /**
     * Evaluates optical survival, {@code topDrop4}, and flora splatting for a single {@code N×N×N}
     * volume.
     */
    public static MacroVoxelDownsampler.MacroCell downsampleCell(
            int[] stateIds,
            int[] aboveStateIds,
            int cellDim,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb) {
        return downsampleCell(
                stateIds,
                aboveStateIds,
                cellDim,
                lodLevel,
                descriptors,
                grassTintArgb,
                foliageTintArgb,
                waterTintArgb,
                4,
                DEEP_SEABED_FALLBACK_ARGB);
    }

    static MacroVoxelDownsampler.MacroCell downsampleCell(
            int[] stateIds,
            int[] aboveStateIds,
            int cellDim,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            int waterDepthBlocks,
            int seabedRgb) {
        Objects.requireNonNull(stateIds, "stateIds");
        Objects.requireNonNull(descriptors, "descriptors");
        MacroScratch scratch = SCRATCH.get();
        scratch.singleCellScratch.reset(lodLevel, 1, Math.max(1, cellDim));
        int n = Math.max(1, cellDim);
        computeArrayExposure(stateIds, aboveStateIds, n, descriptors, scratch.cellExposed);
        int vol = n * n * n;
        scratch.accum.pendingTranslucentSubstrateRgb =
                MacroOpticalTintHelper.containsStream0TranslucentSolid(
                                stateIds, Math.min(vol, stateIds.length), descriptors)
                        ? MacroOpticalTintHelper.resolveTranslucentSolidSubstrateRgb(
                                null,
                                stateIds,
                                0,
                                0,
                                0,
                                n,
                                0,
                                descriptors,
                                null,
                                grassTintArgb,
                                waterTintArgb)
                        : 0;
        downsampleCellIntoSoa(
                scratch.accum,
                null,
                0,
                0,
                0,
                stateIds,
                scratch.cellExposed,
                aboveStateIds,
                cellDim,
                lodLevel,
                0,
                descriptors,
                grassTintArgb,
                foliageTintArgb,
                waterTintArgb,
                waterDepthBlocks,
                seabedRgb,
                scratch.singleCellScratch,
                0);
        return scratch.singleCellScratch.toRecord(0);
    }

    private static void downsampleCellIntoSoa(
            CellAccum acc,
            VoxelSectionView snapshot,
            int baseX,
            int baseY,
            int baseZ,
            int[] stateIds,
            boolean[] exposedFlags,
            int[] aboveStateIds,
            int cellDim,
            int lodLevel,
            int boundaryMask,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            int waterDepthBlocks,
            int seabedRgb,
            MacroCellGridSoa outGrid,
            int dstIdx) {
        int n = Math.max(1, cellDim);
        acc.reset(n);
        if (stateIds.length < acc.vol) {
            throw new IllegalArgumentException(
                    "stateIds length " + stateIds.length + " < " + acc.vol);
        }
        int proxyMask =
                accumulateInteriorVoxels(
                        acc,
                        snapshot,
                        outGrid.haloStates,
                        baseX,
                        baseY,
                        baseZ,
                        stateIds,
                        exposedFlags,
                        aboveStateIds,
                        lodLevel,
                        boundaryMask,
                        descriptors,
                        grassTintArgb,
                        foliageTintArgb,
                        waterTintArgb);
        outGrid.presentProxyMask |= proxyMask;
        outGrid.hasBeaconEmitter |= acc.sawBeaconEmitter;
        boolean aboveHasFluid =
                accumulateAboveLayer(acc, aboveStateIds, descriptors, grassTintArgb);
        resolveMacroCellIntoSoa(
                acc,
                lodLevel,
                descriptors,
                grassTintArgb,
                foliageTintArgb,
                waterTintArgb,
                aboveHasFluid,
                waterDepthBlocks,
                seabedRgb,
                outGrid,
                dstIdx);
    }

    /**
     * Encodes clean unbaked {@code waterTint} RGB + {@code [7:4] waterDepth4 | [3:0] seabedLuma4}
     * alpha for GPU Beer-Lambert evaluation.
     */
    static int encodeMacroWaterArgb(int waterTintArgb, int seabedRgb, int waterDepthBlocks) {
        int d4 = Math.clamp(waterDepthBlocks, 1, 15);
        int sr = (seabedRgb >>> 16) & 0xFF, sg = (seabedRgb >>> 8) & 0xFF, sb = seabedRgb & 0xFF;
        float lumaNorm = (0.2126f * sr + 0.7152f * sg + 0.0722f * sb) / 255.0f;
        int seabedLuma4 = Math.clamp(Math.round(lumaNorm * 15.0f), 1, 15);
        int encodedAlpha = Math.min(0xFE, (d4 << 4) | seabedLuma4);
        return (encodedAlpha << 24) | (waterTintArgb & 0x00FFFFFF);
    }

    /**
     * Quantizes seabed RGB into 2-bit hue bucket {@code [0..3]} packed in {@code word1[23:22]} for
     * macro water.
     */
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

    /**
     * Computes Beer-Lambert column-attenuated Stream-0 water tint using default vanilla water
     * alpha/luma.
     */
    public static int beerLambertWaterTint(int waterTintArgb, int seabedRgb, int waterDepthBlocks) {
        return beerLambertWaterTint(
                waterTintArgb,
                seabedRgb,
                waterDepthBlocks,
                DEFAULT_FLUID_ALPHA,
                DEFAULT_FLUID_MEAN_LUMA);
    }

    /**
     * Computes Beer-Lambert column-attenuated Stream-0 fluid tint from real baked sprite alpha and
     * mean luma.
     */
    public static int beerLambertWaterTint(
            int waterTintArgb,
            int seabedRgb,
            int waterDepthBlocks,
            float fluidAlpha,
            float fluidMeanLuma) {
        float a = (fluidAlpha > 0.05f && fluidAlpha < 0.98f) ? fluidAlpha : DEFAULT_FLUID_ALPHA;
        float luma =
                Math.clamp(
                        fluidMeanLuma > 0.05f ? fluidMeanLuma : DEFAULT_FLUID_MEAN_LUMA,
                        0.20f,
                        1.0f);
        float seabedAtten =
                (float) Math.exp(-WATER_ABSORPTION_BETA * Math.max(1, waterDepthBlocks));
        float sbScale = ((1.0f - a) * seabedAtten) / luma;
        int tr = (waterTintArgb >>> 16) & 0xFF,
                tg = (waterTintArgb >>> 8) & 0xFF,
                tb = waterTintArgb & 0xFF;
        int sr = (seabedRgb >>> 16) & 0xFF, sg = (seabedRgb >>> 8) & 0xFF, sb = seabedRgb & 0xFF;
        return packRgb(
                Math.round(a * tr + sbScale * sr),
                Math.round(a * tg + sbScale * sg),
                Math.round(a * tb + sbScale * sb));
    }

    private static int sampleWaterTopSky(
            VoxelSectionView snapshot,
            int[] haloStates,
            BlockStateDescriptorTable descriptors,
            int baseX,
            int baseY,
            int baseZ,
            int cellDim,
            int drop4) {
        int dropBlocks = (drop4 * cellDim) >>> 4;
        int sy = Math.clamp(baseY + cellDim - dropBlocks, -1, 16);
        int xStart = Math.max(-1, baseX);
        int xEnd = Math.min(16, baseX + cellDim - 1);
        int zStart = Math.max(-1, baseZ);
        int zEnd = Math.min(16, baseZ + cellDim - 1);
        int yBase = (sy + 1) * VoxelSectionSnapshot.HALO_SLICE;
        int sum = 0;
        int count = 0;
        for (int sz = zStart; sz <= zEnd; sz++) {
            int rowBase = yBase + (sz + 1) * VoxelSectionSnapshot.HALO_DIM;
            for (int sx = xStart; sx <= xEnd; sx++) {
                if (descriptors != null) {
                    int sid =
                            haloStates != null
                                    ? haloStates[rowBase + sx + 1]
                                    : snapshot.blockStateId(sx, sy, sz);
                    if (sid > 0
                            && BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(descriptors.flags(sid))) {
                        continue;
                    }
                }
                sum += (snapshot.packedLight(sx, sy, sz) >>> 4) & 0xF;
                count++;
            }
        }
        return count > 0 ? (sum + (count >> 1)) / count : 0;
    }

    private static boolean isExposedNeighbor(int sid, BlockStateDescriptorTable descriptors) {
        return sid <= 0 || !BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(descriptors.flags(sid));
    }

    private static boolean isSimpleOpaqueTerrain(BlockStateDescriptorTable desc, int sid) {
        if (sid <= 0) {
            return false;
        }
        long f = desc.flags(sid);
        return BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(f)
                && (f & NON_SIMPLE_OPAQUE_MASK) == 0
                && desc.lightEmission(sid) < MacroVoxelDownsampler.NIGHT_VILLAGE_EMISSION_THRESHOLD;
    }

    private static boolean tryFastBuriedAllOpaqueSection(
            VoxelSectionView snapshot,
            SectionVisualIR irView,
            int[] halo,
            BlockStateDescriptorTable desc) {
        if (irView != null
                && irView.octantFullOpaque8Hint() >= 0
                && irView.octantFullOpaque8Hint() != 0xFF) {
            return false;
        }
        if (!areAllOuterFacesOccluded(snapshot, halo, desc)) {
            return false;
        }
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        for (int y = 0; y < 16; y++) {
            int yOff = (y + 1) * dY;
            for (int z = 0; z < 16; z++) {
                int rowOff = yOff + (z + 1) * dZ + 1;
                for (int x = 0; x < 16; x++) {
                    int sid = halo[rowOff + x];
                    if (!isSimpleOpaqueTerrain(desc, sid) || desc.lightEmission(sid) != 0) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean tryWriteSimpleOpaque1x1x1(
            int[] halo,
            int s0,
            int bx,
            int bz,
            int aboveY,
            int boundaryMask,
            BlockStateDescriptorTable desc,
            MacroCellGridSoa out,
            int idx) {
        if (!isSimpleOpaqueTerrain(desc, s0)) {
            return false;
        }
        int a0 =
                (aboveY + 1) * VoxelSectionSnapshot.HALO_SLICE
                        + (bz + 1) * VoxelSectionSnapshot.HALO_DIM
                        + (bx + 1);
        if (!isOpaqueNonEmissiveAbove(desc, halo[a0])) {
            return false;
        }
        writeUniformSimpleOpaqueCell(desc, s0, boundaryMask, false, out, idx);
        return true;
    }

    private static boolean tryWriteUniformSimpleOpaque2x2x2(
            int[] halo,
            int bx,
            int by,
            int bz,
            int aboveY,
            int boundaryMask,
            BlockStateDescriptorTable desc,
            MacroCellGridSoa out,
            int idx) {
        int i0 =
                (by + 1) * VoxelSectionSnapshot.HALO_SLICE
                        + (bz + 1) * VoxelSectionSnapshot.HALO_DIM
                        + (bx + 1);
        int s0 = halo[i0];
        if (!isSimpleOpaqueTerrain(desc, s0)) {
            return false;
        }
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        if (halo[i0 + 1] != s0
                || halo[i0 + dZ] != s0
                || halo[i0 + dZ + 1] != s0
                || halo[i0 + dY] != s0
                || halo[i0 + dY + 1] != s0
                || halo[i0 + dY + dZ] != s0
                || halo[i0 + dY + dZ + 1] != s0) {
            return false;
        }
        int a0 = (aboveY + 1) * dY + (bz + 1) * dZ + (bx + 1);
        if (!isOpaqueNonEmissiveAbove(desc, halo[a0])
                || !isOpaqueNonEmissiveAbove(desc, halo[a0 + 1])
                || !isOpaqueNonEmissiveAbove(desc, halo[a0 + dZ])
                || !isOpaqueNonEmissiveAbove(desc, halo[a0 + dZ + 1])) {
            return false;
        }
        writeUniformSimpleOpaqueCell(desc, s0, boundaryMask, true, out, idx);
        return true;
    }

    private static void writeUniformSimpleOpaqueCell(
            BlockStateDescriptorTable desc,
            int s0,
            int boundaryMask,
            boolean normalizeHorizontalPillar,
            MacroCellGridSoa out,
            int idx) {
        int b = idx * 6;
        long flags = desc.flags(s0);
        for (int d = 0; d < 6; d++) {
            int effDir =
                    (normalizeHorizontalPillar && isHorizontalPillarEndCapFace(desc, s0, flags, d))
                            ? 2
                            : d;
            out.faceMat6[b + d] = resolveDirMat(desc, s0, effDir);
        }
        out.faceTintMask6[idx] = 0;
        int cellFlags =
                FLAG_SOLID
                        | FLAG_TERRAIN_SOLID
                        | (boundaryMask != 0 ? FLAG_BOUNDARY_SOLID_ANCHOR : 0);
        out.setCellMetrics(
                idx,
                cellFlags,
                0xFFFFFFFF,
                0xFFFFFFFF,
                desc.proxyArgb(s0),
                3,
                0,
                0,
                0,
                1.0f,
                0.0f,
                0f,
                0f,
                1.0f,
                1.0f,
                1.0f,
                1.0f,
                0.0f);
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
                int reqMask =
                        switch (dir) {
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

    private static boolean isCardinalBorderFaceOpaque(
            int[] halo, int dir, BlockStateDescriptorTable desc) {
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        for (int a = 0; a < 16; a++) {
            for (int b = 0; b < 16; b++) {
                int hi =
                        switch (dir) {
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
            int[] halo,
            int baseX,
            int baseY,
            int baseZ,
            int cellDim,
            int slice,
            BlockStateDescriptorTable descriptors,
            int[] outStates,
            boolean[] outExposed) {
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
            int[] stateIds,
            int[] aboveStateIds,
            int n,
            BlockStateDescriptorTable descriptors,
            boolean[] outExposed) {
        int slice = n * n;
        for (int y = 0; y < n; y++) {
            for (int z = 0; z < n; z++) {
                for (int x = 0; x < n; x++) {
                    int idx = y * slice + z * n + x;
                    if (stateIds[idx] <= 0) {
                        outExposed[idx] = false;
                        continue;
                    }
                    int upSid =
                            (y + 1 < n)
                                    ? stateIds[(y + 1) * slice + z * n + x]
                                    : (aboveStateIds != null && aboveStateIds.length >= slice
                                            ? aboveStateIds[z * n + x]
                                            : 0);
                    boolean exposed =
                            isExposedNeighbor(upSid, descriptors)
                                    || (y > 0
                                            && isExposedNeighbor(
                                                    stateIds[(y - 1) * slice + z * n + x],
                                                    descriptors))
                                    || (x + 1 < n
                                            && isExposedNeighbor(
                                                    stateIds[y * slice + z * n + (x + 1)],
                                                    descriptors))
                                    || (x > 0
                                            && isExposedNeighbor(
                                                    stateIds[y * slice + z * n + (x - 1)],
                                                    descriptors))
                                    || (z + 1 < n
                                            && isExposedNeighbor(
                                                    stateIds[y * slice + (z + 1) * n + x],
                                                    descriptors))
                                    || (z > 0
                                            && isExposedNeighbor(
                                                    stateIds[y * slice + (z - 1) * n + x],
                                                    descriptors));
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

    private static boolean containsTranslucentFluid(
            int[] stateIds, int len, BlockStateDescriptorTable descriptors) {
        for (int i = 0; i < len; i++) {
            int sid = stateIds[i];
            if (sid > 0) {
                long f = descriptors.flags(sid);
                if (BlockStateFlagBit.FLUID.isSet(f) && BlockStateFlagBit.TRANSLUCENT.isSet(f)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final int SHALLOW_SUBMERGED_FLORA_MAX_DEPTH = 16;

    private static long probeWaterColumnFromHalo(
            int[] halo,
            BlockStateDescriptorTable descriptors,
            int baseX,
            int baseY,
            int baseZ,
            int cellDim) {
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
            long flags = descriptors.flags(sid);
            if (BlockStateFlagBit.SUBMERGED_FLORA.isSet(flags)
                    && depth <= SHALLOW_SUBMERGED_FLORA_MAX_DEPTH) {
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
            } else if (!BlockStateFlagBit.EMISSIVE_FIXTURE.isSet(flags)
                    && !BlockStateFlagBit.BEACON_EMITTER.isSet(flags)
                    && (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                            || descriptors.opaqueRatio(sid) >= 0.45f)) {
                seabed = descriptors.proxyArgb(sid);
                hitFloor = true;
                break;
            }
        }
        int effDepth = Math.max(1, hitFloor ? depth : depth + 8);
        if (floraCount > 0 && floraDepth <= SHALLOW_SUBMERGED_FLORA_MAX_DEPTH) {
            int avgFloraArgb =
                    packRgb(floraR / floraCount, floraG / floraCount, floraB / floraCount);
            float blend = Math.clamp(0.45f + 0.15f * floraCount, 0.45f, 0.85f);
            seabed = MacroVoxelDownsampler.lerpArgb(seabed, avgFloraArgb, blend);
            effDepth = Math.max(1, Math.min(effDepth, floraDepth + 1));
        }
        return (((long) effDepth) << 32) | (seabed & 0xFFFFFFFFL);
    }

    private static int resolveDirMat(BlockStateDescriptorTable descriptors, int sid, int dir) {
        int m = descriptors.faceMat(sid, dir);
        return m != 0 ? m : descriptors.faceMat(sid, 2);
    }

    private static boolean resolveDirTinted(
            BlockStateDescriptorTable descriptors, int sid, long flags, int dir) {
        return descriptors.isFaceTinted(sid, dir)
                || (dir != 3 && BlockStateFlagBit.GRASS_SIDE_OVERLAY.isSet(flags));
    }

    /**
     * Returns {@code true} for top-rimmed soil blocks ({@code grass_block}, {@code mycelium},
     * {@code podzol}, {@code crimson_nylium}, {@code warped_nylium}) whose horizontal side sprite
     * carries a 1 m top rim over a distinct bottom substrate ({@code dirt} / {@code netherrack})
     * that would repeat into zebra stripes across {@code L2+} ({@code >= 4 m}) vertical quads.
     */
    static boolean isTopRimmedSoilState(
            BlockStateDescriptorTable descriptors, int sid, long flags) {
        if (!BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                || BlockStateFlagBit.STRUCTURE.isSet(flags)
                || BlockStateFlagBit.VERTICAL_LOG.isSet(flags)
                || BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)
                || BlockStateFlagBit.FLUID.isSet(flags)
                || BlockStateFlagBit.GLASS_SHELL.isSet(flags)
                || BlockStateFlagBit.VERTICAL_COLUMN.isSet(flags)) {
            return false;
        }
        int downMat = descriptors.faceMat(sid, 3);
        if (downMat == 0) {
            return false;
        }
        return descriptors.faceMat(sid, 0) != downMat && descriptors.faceMat(sid, 2) != downMat;
    }

    /**
     * Returns {@code true} for snowy biome-tinted top-rimmed soil ({@code
     * grass_block[snowy=true]}), whose high-contrast untinted white-rim/brown-dirt side repeats
     * into vertical zebra stripes already at {@code L1 (2 m)}.
     */
    static boolean isSnowyRimmedSoilState(
            BlockStateDescriptorTable descriptors, int sid, long flags) {
        if (!BlockStateFlagBit.BIOME_TINTED.isSet(flags)
                || BlockStateFlagBit.GRASS_SIDE_OVERLAY.isSet(flags)
                || !isTopRimmedSoilState(descriptors, sid, flags)) {
            return false;
        }
        int side = descriptors.faceMat(sid, 0);
        return descriptors.faceMat(sid, 1) == side
                && descriptors.faceMat(sid, 4) == side
                && descriptors.faceMat(sid, 5) == side
                && descriptors.isFaceTinted(sid, 2)
                && !descriptors.isFaceTinted(sid, 0)
                && !descriptors.isFaceTinted(sid, 1)
                && !descriptors.isFaceTinted(sid, 3)
                && !descriptors.isFaceTinted(sid, 4)
                && !descriptors.isFaceTinted(sid, 5);
    }

    /**
     * Returns {@code true} iff {@code dir} is one of the two horizontal cross-section end-cap faces
     * of a horizontal rotated pillar ({@code axis=x} or {@code axis=z} logs/stems/basalt/pillars),
     * whose {@code UP == DOWN == bark} and symmetric opposite sides isolate pillars with zero false
     * positives on directional front-facing blocks (furnaces, dispensers, observers).
     */
    static boolean isHorizontalPillarEndCapFace(
            BlockStateDescriptorTable descriptors, int sid, long flags, int dir) {
        return MacroPillarMaterialPolicy.isHorizontalPillarEndCapFace(descriptors, sid, flags, dir);
    }

    /**
     * Returns {@code true} when a macro-cell's horizontal side material at {@code L2+} should be
     * mapped to its bottom substrate {@code faceMat(DOWN)} to eliminate vertical rim zebra stripes
     * while preserving logs ({@code UP == DOWN} or {@code FLAG_VERTICAL_LOG}) and structures.
     */
    static boolean shouldReplaceRimmedSoilSideWithBottom(
            MacroCellGridSoa grid, int idx, int sideMat) {
        if (grid.isStructure(idx)
                || grid.isCanopy(idx)
                || grid.isFluid(idx)
                || grid.isGlass(idx)
                || grid.isVerticalLog(idx)) {
            return false;
        }
        int downMat = grid.faceMat(idx, 3);
        int upMat = grid.faceMat(idx, 2);
        return downMat != 0 && sideMat != downMat && upMat != downMat && sideMat != upMat;
    }

    private static final class VoteChannel {
        private static final int MAX_DIR_BUCKETS = 8;
        final int[] dirMats = new int[6 * MAX_DIR_BUCKETS];
        final int[] dirWeights = new int[6 * MAX_DIR_BUCKETS];
        final byte[] dirTintFlags = new byte[6 * MAX_DIR_BUCKETS];
        final int[] dirBucketCount = new int[6];
        int samples, topLayerCount, maxY = -1;
        boolean anyTinted, anyGrassSide, anyTranslucent;
        double rSum, gSum, bSum, aSum, rawLumaSum;

        void reset() {
            Arrays.fill(dirBucketCount, 0);
            samples = topLayerCount = 0;
            maxY = -1;
            anyTinted = anyGrassSide = anyTranslucent = false;
            rSum = gSum = bSum = aSum = rawLumaSum = 0.0;
        }

        void resetDirBuckets() {
            Arrays.fill(dirBucketCount, 0);
        }

        void recordSample(
                boolean isTinted,
                boolean hasGrassSide,
                boolean isTranslucent,
                int argb,
                int rawArgb,
                int y,
                boolean topLayer) {
            samples++;
            if (y > maxY) maxY = y;
            if (topLayer) topLayerCount++;
            anyTinted |= isTinted;
            anyGrassSide |= hasGrassSide;
            anyTranslucent |= isTranslucent;
            rSum += (argb >>> 16) & 0xFF;
            gSum += (argb >>> 8) & 0xFF;
            bSum += argb & 0xFF;
            aSum += (rawArgb >>> 24) & 0xFF;
            rawLumaSum +=
                    0.2126 * ((rawArgb >>> 16) & 0xFF)
                            + 0.7152 * ((rawArgb >>> 8) & 0xFF)
                            + 0.0722 * (rawArgb & 0xFF);
        }

        void recordAllDirs(
                BlockStateDescriptorTable descriptors,
                int sid,
                long flags,
                boolean isTinted,
                boolean hasGrassSide,
                boolean isTranslucent,
                int weight,
                int argb,
                int rawArgb,
                int y,
                boolean topLayer) {
            recordSample(isTinted, hasGrassSide, isTranslucent, argb, rawArgb, y, topLayer);
            for (int d = 0; d < 6; d++) {
                recordDirVote(
                        d,
                        resolveDirMat(descriptors, sid, d),
                        weight,
                        resolveDirTinted(descriptors, sid, flags, d),
                        d != 3 && hasGrassSide);
            }
        }

        void recordDirVote(int d, int mat, int weight, boolean isTinted, boolean grassBoost) {
            recordDirVote(d, mat, weight, isTinted, grassBoost, false);
        }

        void recordDirVote(
                int d,
                int mat,
                int weight,
                boolean isTinted,
                boolean grassBoost,
                boolean translucentSolid) {
            int base = d * MAX_DIR_BUCKETS;
            int cnt = dirBucketCount[d];
            for (int i = 0; i < cnt; i++) {
                int slot = base + i;
                if (dirMats[slot] == mat) {
                    dirWeights[slot] += weight;
                    if (isTinted) dirTintFlags[slot] |= 1;
                    if (grassBoost) dirTintFlags[slot] |= 2;
                    if (translucentSolid) dirTintFlags[slot] |= 4;
                    return;
                }
            }
            if (cnt < MAX_DIR_BUCKETS) {
                int slot = base + cnt;
                dirBucketCount[d] = cnt + 1;
                dirMats[slot] = mat;
                dirWeights[slot] = weight;
                dirTintFlags[slot] =
                        (byte)
                                ((isTinted ? 1 : 0)
                                        | (grassBoost ? 2 : 0)
                                        | (translucentSolid ? 4 : 0));
            }
        }

        int resolveIntoGrid(MacroCellGridSoa out, int idx) {
            int dstBase = idx * 6;
            int mask6 = 0;
            for (int d = 0; d < 6; d++) {
                int slot = winSlot(d);
                if (slot >= 0) {
                    out.faceMat6[dstBase + d] = dirMats[slot];
                    if ((dirTintFlags[slot] & 3) != 0) {
                        mask6 |= (1 << d);
                    }
                } else {
                    out.faceMat6[dstBase + d] = 0;
                }
            }
            out.faceTintMask6[idx] = (byte) mask6;
            return mask6;
        }

        int winSlot(int d) {
            int base = d * MAX_DIR_BUCKETS;
            int cnt = dirBucketCount[d];
            int best = -1, bestW = -1;
            for (int i = 0; i < cnt; i++) {
                int slot = base + i;
                int w = dirWeights[slot];
                if (w > bestW
                        || (w == bestW
                                && (dirTintFlags[slot] & 2) != 0
                                && best >= 0
                                && (dirTintFlags[best] & 2) == 0)) {
                    bestW = w;
                    best = slot;
                }
            }
            return best;
        }

        float avgAlphaNorm() {
            return (float) ((aSum / Math.max(1, samples)) / 255.0);
        }

        float avgRawLumaNorm() {
            return (float) ((rawLumaSum / Math.max(1, samples)) / 255.0);
        }

        int avgArgb() {
            int d = Math.max(1, samples);
            return packRgb(
                    (int) Math.round(rSum / d),
                    (int) Math.round(gSum / d),
                    (int) Math.round(bSum / d));
        }
    }

    private static final class CellAccum {
        private static final int MAX_OVERLAY_BUCKETS = 8;
        int n, slice, vol;
        int[] colVerticalCounts = new int[256];
        final float[] transX = new float[256];
        final float[] transY = new float[256];
        final float[] transZ = new float[256];
        final long[] floraColSeen = new long[4];
        final long[] thinOverlayColSeen = new long[4];
        final int[] overlaySids = new int[MAX_OVERLAY_BUCKETS];
        final int[] overlayCounts = new int[MAX_OVERLAY_BUCKETS];
        final int[] solidOuterSid = new int[6 * 256];
        final boolean[] solidOuterExposed = new boolean[6 * 256];
        final VoteChannel solid = new VoteChannel(), fluid = new VoteChannel();
        final VoteChannel canopy = new VoteChannel(), column = new VoteChannel();
        int glassCount,
                portalCount,
                staticBeCount,
                maxEmit,
                maxHaloBlk,
                emissiveCount,
                maxVerticalCol,
                maxSpecialY,
                fluidExposedToAir,
                fluidSideExposedToAir;
        int solidFillCount, maxSolidY, fallbackArgb, aboveFullOpaqueCount, aboveWaterSealCount;
        int floraColCount, thinOverlayColCount, overlayBucketCount;
        final int[] fallbackMats6 = new int[6], specialMats6 = new int[6];
        int fallbackTintMask, fallbackTranslucentMask, specialTintMask;
        int pendingTranslucentSubstrateRgb, translucentSubstrateRgb, translucentSolidSamples;
        long translucentR, translucentG, translucentB, translucentA;
        boolean hasFallbackSolid, hasSpecialMat, hasBoundarySolid, sawBeaconEmitter;
        int naturalLeafSamples, verticalLogCount, structureCount, maxBoundarySolidY;
        int specialArgb;
        double sigmaTotal, trunkSupportSigma, floraWeightedSum, floraR, floraG, floraB, floraColorW;
        double overlayR, overlayG, overlayB;

        void reset(int cellDim) {
            this.n = cellDim;
            this.slice = cellDim * cellDim;
            this.vol = slice * cellDim;
            if (colVerticalCounts.length < slice) colVerticalCounts = new int[slice];
            else Arrays.fill(colVerticalCounts, 0, slice, 0);
            int rayLen = Math.min(slice, 256);
            Arrays.fill(transX, 0, rayLen, 1.0f);
            Arrays.fill(transY, 0, rayLen, 1.0f);
            Arrays.fill(transZ, 0, rayLen, 1.0f);
            for (int d = 0; d < 6; d++) {
                int base = d * 256;
                Arrays.fill(solidOuterSid, base, base + rayLen, 0);
                Arrays.fill(solidOuterExposed, base, base + rayLen, false);
            }
            Arrays.fill(floraColSeen, 0L);
            Arrays.fill(thinOverlayColSeen, 0L);
            Arrays.fill(fallbackMats6, 0);
            Arrays.fill(specialMats6, 0);
            solid.reset();
            fluid.reset();
            canopy.reset();
            column.reset();
            glassCount =
                    portalCount =
                            staticBeCount =
                                    maxEmit =
                                            maxHaloBlk =
                                                    emissiveCount =
                                                            maxVerticalCol =
                                                                    fluidExposedToAir =
                                                                            fluidSideExposedToAir =
                                                                                    0;
            solidFillCount =
                    fallbackTintMask =
                            fallbackTranslucentMask =
                                    specialTintMask =
                                            aboveFullOpaqueCount = aboveWaterSealCount = 0;
            translucentSubstrateRgb = pendingTranslucentSubstrateRgb;
            pendingTranslucentSubstrateRgb = 0;
            translucentSolidSamples = 0;
            translucentR = translucentG = translucentB = translucentA = 0L;
            floraColCount = thinOverlayColCount = overlayBucketCount = 0;
            naturalLeafSamples = verticalLogCount = structureCount = 0;
            maxSolidY = maxSpecialY = maxBoundarySolidY = -1;
            hasFallbackSolid = hasSpecialMat = hasBoundarySolid = sawBeaconEmitter = false;
            fallbackArgb = 0xFFFFFFFF;
            specialArgb = 0xFF99CCFF;
            sigmaTotal =
                    trunkSupportSigma =
                            floraWeightedSum = floraR = floraG = floraB = floraColorW = 0.0;
            overlayR = overlayG = overlayB = 0.0;
        }

        void recordSolidOuter(int dir, int col, int sid, boolean exposed) {
            if (col < 256) {
                int off = dir * 256 + col;
                solidOuterSid[off] = sid;
                solidOuterExposed[off] = exposed;
            }
        }

        void recordSolidOuterFirst(int dir, int col, int sid, boolean exposed) {
            if (col < 256) {
                int off = dir * 256 + col;
                if (solidOuterSid[off] == 0) {
                    solidOuterSid[off] = sid;
                    solidOuterExposed[off] = exposed;
                }
            }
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
                if ((floraColSeen[w] & bit) != 0L) {
                    if (isUpperDouble) {
                        return;
                    }
                } else {
                    floraColSeen[w] |= bit;
                    floraColCount++;
                }
            }
            double term = Math.max(0.12f, height) * Math.max(0.15f, cov);
            floraWeightedSum += term;
            floraR += ((argb >>> 16) & 0xFF) * term;
            floraG += ((argb >>> 8) & 0xFF) * term;
            floraB += (argb & 0xFF) * term;
            floraColorW += term;
        }

        void addThinOverlay(int colIdx, int sid, int argb) {
            if (colIdx >= 0 && colIdx < 256) {
                int w = colIdx >>> 6;
                long bit = 1L << (colIdx & 63);
                if ((thinOverlayColSeen[w] & bit) != 0L) {
                    return;
                }
                thinOverlayColSeen[w] |= bit;
            }
            thinOverlayColCount++;
            overlayR += (argb >>> 16) & 0xFF;
            overlayG += (argb >>> 8) & 0xFF;
            overlayB += argb & 0xFF;
            for (int i = 0; i < overlayBucketCount; i++) {
                if (overlaySids[i] == sid) {
                    overlayCounts[i]++;
                    return;
                }
            }
            if (overlayBucketCount < MAX_OVERLAY_BUCKETS) {
                overlaySids[overlayBucketCount] = sid;
                overlayCounts[overlayBucketCount] = 1;
                overlayBucketCount++;
            }
        }

        int dominantThinOverlaySid() {
            int bestSid = 0;
            int bestCount = 0;
            for (int i = 0; i < overlayBucketCount; i++) {
                if (overlayCounts[i] > bestCount) {
                    bestCount = overlayCounts[i];
                    bestSid = overlaySids[i];
                }
            }
            return bestSid;
        }

        int averageOverlayArgb() {
            int count = Math.max(1, thinOverlayColCount);
            return packRgb(
                    (int) Math.round(overlayR / count),
                    (int) Math.round(overlayG / count),
                    (int) Math.round(overlayB / count));
        }

        void recordTranslucentSolidProxy(int rawArgb) {
            translucentSolidSamples++;
            translucentA += (rawArgb >>> 24) & 0xFF;
            translucentR += (rawArgb >>> 16) & 0xFF;
            translucentG += (rawArgb >>> 8) & 0xFF;
            translucentB += rawArgb & 0xFF;
        }

        int averageTranslucentSolidProxyArgb() {
            if (translucentSolidSamples <= 0) {
                return 0;
            }
            int d = translucentSolidSamples;
            int a = (int) Math.clamp((translucentA + (d >>> 1)) / d, 0L, 255L);
            int r = (int) Math.clamp((translucentR + (d >>> 1)) / d, 0L, 255L);
            int g = (int) Math.clamp((translucentG + (d >>> 1)) / d, 0L, 255L);
            int b = (int) Math.clamp((translucentB + (d >>> 1)) / d, 0L, 255L);
            return (a << 24) | (r << 16) | (g << 8) | b;
        }
    }

    private static boolean isOpaqueThinOverlay(long flags) {
        return BlockStateFlagBit.THIN_OVERLAY.isSet(flags)
                && !BlockStateFlagBit.SURFACE_FLORA.isSet(flags)
                && !BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags);
    }

    private static int accumulateInteriorVoxels(
            CellAccum acc,
            VoxelSectionView snapshot,
            int[] haloStates,
            int baseX,
            int baseY,
            int baseZ,
            int[] stateIds,
            boolean[] exposedFlags,
            int[] aboveStateIds,
            int lodLevel,
            int boundaryMask,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb) {
        boolean checkBoundary = boundaryMask != 0;
        int proxyMask = 0;
        for (int y = 0; y < acc.n; y++) {
            boolean topLayer = (y == acc.n - 1);
            boolean boundY =
                    checkBoundary
                            && (((boundaryMask & 4) != 0 && y == 0)
                                    || ((boundaryMask & 8) != 0 && y == acc.n - 1));
            for (int z = 0; z < acc.n; z++) {
                int zBase = y * acc.slice + z * acc.n;
                boolean boundYZ =
                        boundY
                                || (checkBoundary
                                        && (((boundaryMask & 16) != 0 && z == 0)
                                                || ((boundaryMask & 32) != 0 && z == acc.n - 1)));
                for (int x = 0; x < acc.n; x++) {
                    int idx = zBase + x;
                    int sid = stateIds[idx];
                    if (snapshot != null) {
                        int blkL = snapshot.packedLight(baseX + x, baseY + y, baseZ + z) & 0xF;
                        if (blkL >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD
                                && blkL > acc.maxHaloBlk) {
                            acc.maxHaloBlk = blkL;
                        }
                    }
                    if (sid <= 0) {
                        continue;
                    }
                    long flags = descriptors.flags(sid);
                    if (BlockStateFlagBit.BEACON_EMITTER.isSet(flags)) {
                        acc.sawBeaconEmitter = true;
                    }
                    if (!BlockStateFlagBit.AIR.isSet(flags)) {
                        proxyMask |= proxyCategoryBits(flags);
                        boolean onBoundary =
                                boundYZ
                                        || (checkBoundary
                                                && (((boundaryMask & 1) != 0 && x == 0)
                                                        || ((boundaryMask & 2) != 0
                                                                && x == acc.n - 1)));
                        boolean topAir =
                                isAboveFluidAir(
                                        stateIds,
                                        aboveStateIds,
                                        acc.n,
                                        acc.slice,
                                        y,
                                        z * acc.n + x,
                                        descriptors);
                        if (BlockStateFlagBit.FLUID.isSet(flags)
                                && isSideFluidAir(
                                        haloStates,
                                        stateIds,
                                        baseX,
                                        baseY,
                                        baseZ,
                                        x,
                                        y,
                                        z,
                                        acc.n,
                                        acc.slice,
                                        descriptors)) {
                            acc.fluidSideExposedToAir++;
                        }
                        if (snapshot != null && topAir) {
                            int aboveBlk =
                                    snapshot.packedLight(
                                                    baseX + x,
                                                    Math.min(16, baseY + y + 1),
                                                    baseZ + z)
                                            & 0xF;
                            if (aboveBlk >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD
                                    && aboveBlk > acc.maxHaloBlk) {
                                acc.maxHaloBlk = aboveBlk;
                            }
                        }
                        classifyVoxel(
                                acc,
                                sid,
                                flags,
                                exposedFlags[idx],
                                topAir,
                                onBoundary,
                                x,
                                y,
                                z,
                                topLayer,
                                lodLevel,
                                descriptors,
                                grassTintArgb,
                                foliageTintArgb,
                                waterTintArgb);
                    }
                }
            }
        }
        return proxyMask;
    }

    private static boolean isSideFluidAir(
            int[] haloStates,
            int[] stateIds,
            int baseX,
            int baseY,
            int baseZ,
            int x,
            int y,
            int z,
            int n,
            int slice,
            BlockStateDescriptorTable descriptors) {
        if (haloStates != null) {
            int center =
                    (baseY + y + 1) * VoxelSectionSnapshot.HALO_SLICE
                            + (baseZ + z + 1) * VoxelSectionSnapshot.HALO_DIM
                            + (baseX + x + 1);
            int dZ = VoxelSectionSnapshot.HALO_DIM;
            return isFluidAirNeighbor(haloStates[center + 1], descriptors)
                    || isFluidAirNeighbor(haloStates[center - 1], descriptors)
                    || isFluidAirNeighbor(haloStates[center + dZ], descriptors)
                    || isFluidAirNeighbor(haloStates[center - dZ], descriptors);
        }
        int base = y * slice + z * n + x;
        return (x + 1 < n && isFluidAirNeighbor(stateIds[base + 1], descriptors))
                || (x > 0 && isFluidAirNeighbor(stateIds[base - 1], descriptors))
                || (z + 1 < n && isFluidAirNeighbor(stateIds[base + n], descriptors))
                || (z > 0 && isFluidAirNeighbor(stateIds[base - n], descriptors));
    }

    private static boolean isFluidAirNeighbor(int sid, BlockStateDescriptorTable descriptors) {
        if (sid <= 0) {
            return true;
        }
        long f = descriptors.flags(sid);
        return !BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(f)
                && !BlockStateFlagBit.FLUID.isSet(f)
                && !BlockStateFlagBit.GLASS_SHELL.isSet(f)
                && descriptors.opaqueRatio(sid) < 0.45f;
    }

    private static boolean isAboveFluidAir(
            int[] stateIds,
            int[] aboveStateIds,
            int n,
            int slice,
            int y,
            int colIdx,
            BlockStateDescriptorTable descriptors) {
        int aboveSid =
                (y + 1 < n)
                        ? stateIds[(y + 1) * slice + colIdx]
                        : (aboveStateIds != null && aboveStateIds.length >= slice
                                ? aboveStateIds[colIdx]
                                : 0);
        if (aboveSid <= 0) {
            return true;
        }
        long af = descriptors.flags(aboveSid);
        return !BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(af) && !BlockStateFlagBit.FLUID.isSet(af);
    }

    private static int proxyCategoryBits(long flags) {
        return DecoRoutingPolicy.proxyCategoryBits(flags);
    }

    private static void classifyVoxel(
            CellAccum acc,
            int sid,
            long flags,
            boolean exposed,
            boolean topAir,
            boolean onBoundary,
            int x,
            int y,
            int z,
            boolean topLayer,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb) {
        int colIdx = z * acc.n + x;
        int emit = descriptors.lightEmission(sid);
        if (emit >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD) {
            acc.emissiveCount++;
            if (emit > acc.maxEmit) {
                acc.maxEmit = emit;
            }
        }
        boolean tinted = BlockStateFlagBit.BIOME_TINTED.isSet(flags);
        int rawArgb = descriptors.proxyArgb(sid);

        if (BlockStateFlagBit.VERTICAL_COLUMN.isSet(flags)) {
            acc.maxVerticalCol = Math.max(acc.maxVerticalCol, ++acc.colVerticalCounts[colIdx]);
            acc.column.recordAllDirs(
                    descriptors,
                    sid,
                    flags,
                    tinted,
                    false,
                    false,
                    1,
                    tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, grassTintArgb) : rawArgb,
                    rawArgb,
                    y,
                    topLayer);
        }
        if (BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags)
                || BlockStateFlagBit.GLASS_SHELL.isSet(flags)
                || (BlockStateFlagBit.STATIC_BE_PROXY.isSet(flags) && lodLevel >= 2)) {
            acc.structureCount++;
            acc.recordRayAlpha(x, y, z, BlockStateFlagBit.GLASS_SHELL.isSet(flags) ? 0.65f : 0.90f);
            recordSpecialVoxel(acc, descriptors, sid, flags, rawArgb, y);
        } else if (BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)) {
            float op = Math.clamp(descriptors.opaqueRatio(sid), 0.15f, 0.99f);
            acc.sigmaTotal += -Math.log(1.0 - op);
            if (BlockStateFlagBit.NATURAL_LEAVES.isSet(flags)) {
                acc.naturalLeafSamples++;
            }
            acc.recordRayAlpha(x, y, z, op);
            acc.canopy.recordAllDirs(
                    descriptors,
                    sid,
                    flags,
                    tinted,
                    false,
                    false,
                    1,
                    tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, foliageTintArgb) : rawArgb,
                    rawArgb,
                    y,
                    topLayer);
        } else if (BlockStateFlagBit.FLUID.isSet(flags)) {
            boolean translucent = BlockStateFlagBit.TRANSLUCENT.isSet(flags);
            if (topAir) {
                acc.fluidExposedToAir++;
            }
            acc.recordRayAlpha(x, y, z, translucent ? DEFAULT_FLUID_ALPHA : 1.0f);
            acc.fluid.recordAllDirs(
                    descriptors,
                    sid,
                    flags,
                    tinted,
                    false,
                    translucent,
                    topLayer ? 2 : 1,
                    tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, waterTintArgb) : rawArgb,
                    rawArgb,
                    y,
                    topLayer);
        } else if (isOpaqueThinOverlay(flags)) {
            int overlayArgb =
                    tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, grassTintArgb) : rawArgb;
            acc.addThinOverlay(colIdx, sid, overlayArgb);
        } else if (DecoRoutingPolicy.splatsIntoStream0Surface(flags)) {
            float avgH = descriptors.floraAvgHeightBlocks(sid);
            if (BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(flags)) {
                avgH = Math.max(avgH, 1.0f);
            }
            acc.addFlora(
                    colIdx,
                    BlockStateFlagBit.DOUBLE_PLANT_UPPER.isSet(flags),
                    tinted ? normalizeTintedFloraRgb(rawArgb, grassTintArgb) : rawArgb,
                    descriptors.floraTopCoverage(sid),
                    avgH);
        } else if (!BlockStateFlagBit.EMISSIVE_FIXTURE.isSet(flags)
                && !BlockStateFlagBit.BEACON_EMITTER.isSet(flags)
                && !DecoRoutingPolicy.isLinearInfrastructure(flags)
                && (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                        || descriptors.opaqueRatio(sid) >= 0.45f)) {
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
            acc.recordRayAlpha(
                    x,
                    y,
                    z,
                    BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                            ? 1.0f
                            : Math.clamp(descriptors.opaqueRatio(sid), 0.45f, 1.0f));
            if (y > acc.maxSolidY) {
                acc.maxSolidY = y;
            }
            if (onBoundary) {
                acc.hasBoundarySolid = true;
                if (y > acc.maxBoundarySolidY) {
                    acc.maxBoundarySolidY = y;
                }
            }
            int tintedArgb =
                    tinted ? MacroVoxelDownsampler.multiplyArgb(rawArgb, grassTintArgb) : rawArgb;
            boolean isTransSolid = MacroOpticalTintHelper.isStream0TranslucentSolid(flags);
            if (isTransSolid) {
                acc.recordTranslucentSolidProxy(rawArgb);
            }
            if (!acc.hasFallbackSolid || y >= acc.maxSolidY) {
                acc.hasFallbackSolid = true;
                int fMask = 0;
                for (int d = 0; d < 6; d++) {
                    int effDir = d;
                    if (acc.n >= 2 && d != 2 && d != 3) {
                        if (isSnowyRimmedSoilState(descriptors, sid, flags)) {
                            effDir = 3;
                        } else if (MacroPillarMaterialPolicy.isHorizontalPillarEndCapFace(
                                descriptors, sid, flags, d)) {
                            effDir = 2;
                        }
                    } else if (MacroPillarMaterialPolicy.isVerticalLogEndCapFace(
                            descriptors, sid, flags, d, lodLevel, acc.n)) {
                        effDir = 0;
                    }
                    acc.fallbackMats6[d] = resolveDirMat(descriptors, sid, effDir);
                    if (resolveDirTinted(descriptors, sid, flags, effDir)) {
                        fMask |= (1 << d);
                    }
                }
                acc.fallbackTintMask = fMask;
                acc.fallbackTranslucentMask = isTransSolid ? 0x3F : 0;
                acc.fallbackArgb = tintedArgb;
            }
            int rX = y * acc.n + z;
            int rY = z * acc.n + x;
            int rZ = y * acc.n + x;
            acc.recordSolidOuter(0, rX, sid, exposed);
            acc.recordSolidOuterFirst(1, rX, sid, exposed);
            acc.recordSolidOuter(2, rY, sid, exposed);
            acc.recordSolidOuterFirst(3, rY, sid, exposed);
            acc.recordSolidOuter(4, rZ, sid, exposed);
            acc.recordSolidOuterFirst(5, rZ, sid, exposed);
            if (exposed) {
                boolean grassSide = BlockStateFlagBit.GRASS_SIDE_OVERLAY.isSet(flags);
                acc.solid.recordSample(tinted, grassSide, false, tintedArgb, rawArgb, y, topLayer);
            }
        }
    }

    private static void recordSpecialVoxel(
            CellAccum acc,
            BlockStateDescriptorTable descriptors,
            int sid,
            long flags,
            int rawArgb,
            int y) {
        acc.maxSpecialY = Math.max(acc.maxSpecialY, y);
        boolean isPortal = BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags);
        if (isPortal) {
            acc.portalCount++;
            acc.maxEmit = Math.max(acc.maxEmit, 11);
        } else if (BlockStateFlagBit.GLASS_SHELL.isSet(flags)) {
            acc.glassCount++;
        } else {
            acc.staticBeCount++;
        }
        if (isPortal || !acc.hasSpecialMat) {
            acc.hasSpecialMat = true;
            int sMask = 0;
            for (int d = 0; d < 6; d++) {
                acc.specialMats6[d] = resolveDirMat(descriptors, sid, d);
                if (resolveDirTinted(descriptors, sid, flags, d)) {
                    sMask |= (1 << d);
                }
            }
            acc.specialTintMask = sMask;
            acc.specialArgb = rawArgb;
        }
    }

    private static boolean accumulateAboveLayer(
            CellAccum acc,
            int[] aboveStateIds,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb) {
        if (aboveStateIds == null || aboveStateIds.length < acc.slice) {
            return false;
        }
        boolean anyFluidAbove = false;
        for (int i = 0; i < acc.slice; i++) {
            int sid = aboveStateIds[i];
            if (sid <= 0) {
                continue;
            }
            long flags = descriptors.flags(sid);
            if (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)) {
                acc.aboveFullOpaqueCount++;
                acc.aboveWaterSealCount++;
            } else if (BlockStateFlagBit.GLASS_SHELL.isSet(flags)
                    || (BlockStateFlagBit.BLOCKS_MOTION.isSet(flags)
                            && !BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)
                            && !BlockStateFlagBit.FLUID.isSet(flags)
                            && descriptors.opaqueRatio(sid) >= 0.45f)) {
                acc.aboveWaterSealCount++;
            }
            int emit = descriptors.lightEmission(sid);
            if (emit >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD
                    && !BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                    && !BlockStateFlagBit.FLUID.isSet(flags)) {
                acc.emissiveCount++;
                if (emit > acc.maxHaloBlk) {
                    acc.maxHaloBlk = emit;
                }
            }
            anyFluidAbove |= BlockStateFlagBit.FLUID.isSet(flags);
            if (isOpaqueThinOverlay(flags)) {
                int argb = descriptors.proxyArgb(sid);
                int overlayArgb =
                        BlockStateFlagBit.BIOME_TINTED.isSet(flags)
                                ? MacroVoxelDownsampler.multiplyArgb(argb, grassTintArgb)
                                : argb;
                acc.addThinOverlay(i, sid, overlayArgb);
            } else if (DecoRoutingPolicy.splatsIntoStream0Surface(flags)) {
                int argb = descriptors.proxyArgb(sid);
                // 2-block tall flora carry: upper half sitting on the cell top carries full ribbon
                // height.
                float carryH =
                        BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(flags)
                                ? Math.max(1.5f, descriptors.floraAvgHeightBlocks(sid) * 2.0f)
                                : descriptors.floraAvgHeightBlocks(sid);
                acc.addFlora(
                        i,
                        BlockStateFlagBit.DOUBLE_PLANT_UPPER.isSet(flags),
                        BlockStateFlagBit.BIOME_TINTED.isSet(flags)
                                ? normalizeTintedFloraRgb(argb, grassTintArgb)
                                : argb,
                        descriptors.floraTopCoverage(sid),
                        carryH);
            }
        }
        return anyFluidAbove;
    }

    private static void resolveMacroCellIntoSoa(
            CellAccum acc,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            boolean aboveHasFluid,
            int waterDepthBlocks,
            int seabedRgb,
            MacroCellGridSoa outGrid,
            int dstIdx) {
        resolveMacroCellGeometry(
                acc,
                lodLevel,
                descriptors,
                grassTintArgb,
                foliageTintArgb,
                waterTintArgb,
                aboveHasFluid,
                waterDepthBlocks,
                seabedRgb,
                outGrid,
                dstIdx);
        int clampedEmit = Math.clamp(acc.maxEmit, 0, 15);
        int clampedHalo = Math.clamp(Math.max(clampedEmit, acc.maxHaloBlk), 0, 15);
        if (outGrid.flags[dstIdx] != 0
                || clampedEmit >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD) {
            outGrid.haloBlkLight[dstIdx] = (byte) clampedHalo;
            outGrid.emissiveClusterCount[dstIdx] = (byte) Math.clamp(acc.emissiveCount, 0, 255);
            if (clampedHalo > outGrid.maxHaloBlkLight) {
                outGrid.maxHaloBlkLight = clampedHalo;
            }
        }
    }

    private static void resolveMacroCellGeometry(
            CellAccum acc,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            boolean aboveHasFluid,
            int waterDepthBlocks,
            int seabedRgb,
            MacroCellGridSoa out,
            int idx) {
        int solidTotal = acc.solidFillCount + acc.fluid.samples;
        float solidFill = (float) solidTotal / (float) acc.vol;
        float alphaX = acc.computeAxisAlpha(acc.transX);
        float alphaY = acc.computeAxisAlpha(acc.transY);
        float alphaZ = acc.computeAxisAlpha(acc.transZ);
        float maxDirAlpha = Math.max(Math.max(alphaX, alphaZ), alphaY);

        double effectiveSigma =
                acc.sigmaTotal + (acc.naturalLeafSamples > 0 ? acc.trunkSupportSigma : 0.0);
        float canopySurvival = (float) (1.0 - Math.exp(-effectiveSigma / (double) acc.slice));
        float tau = MacroVoxelDownsampler.canopyThresholdForLod(lodLevel);

        int nonLogSolidCount = Math.max(0, acc.solidFillCount - acc.verticalLogCount);
        double logFillY = (double) acc.verticalLogCount / (double) acc.vol;
        double trunkLimit = Math.pow(acc.n, -1.5);
        boolean denseLogStructure = acc.verticalLogCount > 0 && logFillY >= trunkLimit;
        boolean k1CanopyBeatsSolid =
                acc.naturalLeafSamples > 0
                        && canopySurvival >= tau
                        && nonLogSolidCount == 0
                        && acc.fluid.samples == 0
                        && logFillY < trunkLimit;

        if (k1CanopyBeatsSolid
                || (!denseLogStructure
                        && acc.canopy.samples > 0
                        && canopySurvival >= tau
                        && acc.canopy.samples > solidTotal
                        && !acc.hasBoundarySolid)) {
            writeCanopyCell(
                    acc,
                    descriptors,
                    canopySurvival,
                    (float) effectiveSigma,
                    alphaX,
                    alphaY,
                    alphaZ,
                    grassTintArgb,
                    foliageTintArgb,
                    out,
                    idx);
            return;
        }
        boolean structureSurvives =
                acc.structureCount > 0
                        && maxDirAlpha >= PorterDuffPyramidRollup.STRUCTURE_SURVIVAL_FLOOR;
        boolean dustSpeck =
                !acc.hasBoundarySolid
                        && acc.structureCount == 0
                        && acc.maxEmit < MacroVoxelDownsampler.NIGHT_EMISSIVE_MAX_THRESHOLD
                        && acc.canopy.samples == 0
                        && acc.fluid.samples == 0
                        && solidFill < PorterDuffPyramidRollup.DUST_SPECK_FLOOR
                        && maxDirAlpha < PorterDuffPyramidRollup.STRUCTURE_SURVIVAL_FLOOR;
        if (!dustSpeck
                && (acc.solidFillCount > 0 || acc.fluid.samples > 0)
                && (solidFill >= 0.25f
                        || maxDirAlpha >= 0.25f
                        || acc.hasBoundarySolid
                        || denseLogStructure
                        || (structureSurvives && acc.solidFillCount > 0)
                        || (acc.fluid.samples > 0
                                && (acc.fluidExposedToAir >= acc.n
                                        || acc.fluidSideExposedToAir > 0)))) {
            boolean fluidNotOvertoppedBySolid = acc.fluid.maxY >= acc.maxSolidY;
            boolean exteriorFluidCurtain =
                    (acc.fluidSideExposedToAir >= acc.n && acc.fluid.samples >= acc.n)
                            || (acc.fluidSideExposedToAir > 0 && acc.fluidExposedToAir > 0);
            boolean preferFluid =
                    acc.fluid.samples > 0
                            && ((fluidNotOvertoppedBySolid
                                            && !aboveHasFluid
                                            && (acc.fluidExposedToAir >= acc.n
                                                    || acc.fluid.samples >= acc.solidFillCount
                                                    || acc.fluid.topLayerCount
                                                            > acc.solid.topLayerCount))
                                    || exteriorFluidCurtain);
            if (preferFluid) {
                writeFluidCell(
                        acc,
                        solidFill,
                        lodLevel,
                        waterTintArgb,
                        aboveHasFluid,
                        waterDepthBlocks,
                        seabedRgb,
                        alphaX,
                        alphaY,
                        alphaZ,
                        out,
                        idx);
                return;
            }
            if (acc.solidFillCount > 0) {
                writeSolidCell(
                        acc,
                        lodLevel,
                        descriptors,
                        solidFill,
                        grassTintArgb,
                        alphaX,
                        alphaY,
                        alphaZ,
                        out,
                        idx);
                return;
            }
            if (acc.fluid.samples > 0) {
                writeFluidCell(
                        acc,
                        solidFill,
                        lodLevel,
                        waterTintArgb,
                        aboveHasFluid,
                        waterDepthBlocks,
                        seabedRgb,
                        alphaX,
                        alphaY,
                        alphaZ,
                        out,
                        idx);
                return;
            }
        }
        if (acc.canopy.samples > 0 && canopySurvival >= tau) {
            writeCanopyCell(
                    acc,
                    descriptors,
                    canopySurvival,
                    (float) effectiveSigma,
                    alphaX,
                    alphaY,
                    alphaZ,
                    grassTintArgb,
                    foliageTintArgb,
                    out,
                    idx);
            return;
        }
        if (lodLevel <= 2) {
            float minColDensity = 0.125f;
            float colDensity = (float) acc.column.samples / (float) acc.vol;
            if (acc.maxVerticalCol >= Math.max(1, acc.n / 2)
                    && acc.column.samples > 0
                    && colDensity >= minColDensity) {
                int mask6 = acc.column.resolveIntoGrid(out, idx);
                boolean tinted = acc.column.anyTinted || mask6 != 0;
                int colTint = tinted ? grassTintArgb : 0xFFFFFFFF;
                float op = Math.clamp((float) acc.maxVerticalCol / (float) acc.n, 0.45f, 1.0f);
                int effectiveMaxY = Math.max(acc.column.maxY, acc.maxBoundarySolidY);
                int cellFlags =
                        FLAG_SOLID | (acc.hasBoundarySolid ? FLAG_BOUNDARY_SOLID_ANCHOR : 0);
                out.setCellMetrics(
                        idx,
                        cellFlags,
                        colTint,
                        colTint,
                        acc.column.avgArgb(),
                        2,
                        acc.maxEmit,
                        acc.hasBoundarySolid ? packCellDrop4(acc.n, effectiveMaxY) : 0,
                        0,
                        op,
                        1.0f - op * 0.5f,
                        0f,
                        0f,
                        alphaX,
                        alphaY,
                        alphaZ,
                        colDensity,
                        0.0f);
                return;
            }
        }
        boolean isGlass =
                acc.portalCount == 0
                        && (acc.glassCount >= Math.max(1, acc.slice / 2)
                                || (acc.glassCount > 0
                                        && maxDirAlpha
                                                >= PorterDuffPyramidRollup
                                                        .STRUCTURE_SURVIVAL_FLOOR));
        if (acc.portalCount > 0 || isGlass || acc.staticBeCount >= Math.max(1, acc.vol / 4)) {
            float op = acc.portalCount > 0 ? 0.95f : 0.60f;
            int effectiveMaxY = Math.max(acc.maxSpecialY, acc.maxBoundarySolidY);
            boolean pureP0SeeThrough = acc.solidFillCount == 0 && (isGlass || acc.portalCount > 0);
            int cellFlags =
                    FLAG_SOLID
                            | FLAG_STRUCTURE
                            | (pureP0SeeThrough ? FLAG_GLASS : 0)
                            | (acc.hasBoundarySolid ? FLAG_BOUNDARY_SOLID_ANCHOR : 0);
            float specFill =
                    (float) (acc.portalCount + acc.glassCount + acc.staticBeCount)
                            / (float) acc.vol;
            System.arraycopy(acc.specialMats6, 0, out.faceMat6, idx * 6, 6);
            out.setFaceTintMask(idx, acc.specialTintMask);
            out.setCellMetrics(
                    idx,
                    cellFlags,
                    0xFFFFFFFF,
                    0xFFFFFFFF,
                    acc.specialArgb,
                    3,
                    acc.maxEmit,
                    packCellDrop4(acc.n, effectiveMaxY),
                    0,
                    op,
                    1.0f - op * 0.4f,
                    0f,
                    0f,
                    alphaX,
                    alphaY,
                    alphaZ,
                    specFill,
                    0.0f);
            return;
        }
        // Preserve emissive air / halo cells (emit >= 3 cave glow / lone torches) only if emissive
        // threshold reached.
        if (acc.maxEmit >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD) {
            out.setUniformMats(idx, 0, 0, 0);
            out.setCellMetrics(
                    idx,
                    0,
                    0xFFFFFFFF,
                    0xFFFFFFFF,
                    0xFFFFD88A,
                    3,
                    acc.maxEmit,
                    0,
                    0,
                    0.15f,
                    1.0f,
                    0f,
                    0f,
                    alphaX,
                    alphaY,
                    alphaZ,
                    0.0f,
                    0.0f);
        }
    }

    private static void writeCanopyCell(
            CellAccum acc,
            BlockStateDescriptorTable descriptors,
            float canopySurvival,
            float effectiveSigma,
            float alphaX,
            float alphaY,
            float alphaZ,
            int grassTintArgb,
            int foliageTintArgb,
            MacroCellGridSoa out,
            int idx) {
        int mask6 = acc.canopy.resolveIntoGrid(out, idx);
        int topColor =
                (acc.canopy.anyTinted || (mask6 & (1 << 2)) != 0) ? foliageTintArgb : 0xFFFFFFFF;
        int sideColor =
                (acc.canopy.anyTinted || (mask6 & 0b111011) != 0) ? foliageTintArgb : 0xFFFFFFFF;
        int volumeAlbedo = acc.canopy.avgArgb();
        int topOpenCanopyCols =
                Math.max(
                        1,
                        Math.min(acc.slice, acc.canopy.samples)
                                - Math.min(acc.aboveFullOpaqueCount, Math.max(0, acc.slice - 1)));
        int promotedOverlaySid = resolvePromotedThinOverlaySid(acc, topOpenCanopyCols);
        int promotedOverlayMat =
                promotedOverlaySid > 0 ? resolveDirMat(descriptors, promotedOverlaySid, 2) : 0;
        if (promotedOverlayMat > 0) {
            out.faceMat6[idx * 6 + 2] = promotedOverlayMat;
            boolean ovTinted =
                    resolveDirTinted(
                            descriptors,
                            promotedOverlaySid,
                            descriptors.flags(promotedOverlaySid),
                            2);
            mask6 = ovTinted ? (mask6 | (1 << 2)) : (mask6 & ~(1 << 2));
            out.setFaceTintMask(idx, mask6);
            topColor = ovTinted ? grassTintArgb : 0xFFFFFFFF;
            float ovFrac =
                    Math.clamp(
                            (float) acc.thinOverlayColCount / (float) topOpenCanopyCols,
                            0.5f,
                            1.0f);
            volumeAlbedo =
                    MacroVoxelDownsampler.lerpArgb(volumeAlbedo, acc.averageOverlayArgb(), ovFrac);
        } else if (acc.thinOverlayColCount > 0) {
            float ovFrac =
                    Math.clamp(
                                    (float) acc.thinOverlayColCount / (float) topOpenCanopyCols,
                                    0.0f,
                                    1.0f)
                            * 0.5f;
            volumeAlbedo =
                    MacroVoxelDownsampler.lerpArgb(volumeAlbedo, acc.averageOverlayArgb(), ovFrac);
        }
        int ao = Math.clamp(Math.round((1.0f - canopySurvival * 0.55f) * 3.0f), 1, 3);
        int effectiveMaxY = Math.max(acc.canopy.maxY, acc.maxBoundarySolidY);
        int cellFlags =
                FLAG_SOLID | FLAG_CANOPY | (acc.hasBoundarySolid ? FLAG_BOUNDARY_SOLID_ANCHOR : 0);
        float volFill = (float) (acc.canopy.samples + acc.verticalLogCount) / (float) acc.vol;
        // Store per-column normalized optical depth (effectiveSigma / slice) so 2x2x2 rollup
        // (sum/4) is scale-invariant.
        float perColumnSigma = (float) (effectiveSigma / (double) Math.max(1, acc.slice));
        out.setCellMetrics(
                idx,
                cellFlags,
                topColor,
                sideColor,
                volumeAlbedo,
                ao,
                acc.maxEmit,
                packCellDrop4(acc.n, effectiveMaxY),
                0,
                canopySurvival,
                1.0f - canopySurvival * 0.7f,
                0f,
                0f,
                alphaX,
                alphaY,
                alphaZ,
                volFill,
                perColumnSigma);
    }

    private static void writeFluidCell(
            CellAccum acc,
            float solidFill,
            int lodLevel,
            int waterTintArgb,
            boolean aboveHasFluid,
            int waterDepthBlocks,
            int seabedRgb,
            float alphaX,
            float alphaY,
            float alphaZ,
            MacroCellGridSoa out,
            int idx) {
        int mask6 = acc.fluid.resolveIntoGrid(out, idx);
        boolean tinted = acc.fluid.anyTinted || mask6 != 0;
        boolean translucent = acc.fluid.anyTranslucent;
        boolean sealedAbove = aboveHasFluid || acc.aboveWaterSealCount >= acc.slice;
        boolean exposedTop = (acc.fluid.maxY < acc.n - 1) || !sealedAbove;
        int effectiveMaxY =
                (acc.fluidSideExposedToAir > 0 && acc.fluid.maxY < acc.maxBoundarySolidY)
                        ? acc.fluid.maxY
                        : Math.max(acc.fluid.maxY, acc.maxBoundarySolidY);
        boolean allowFluidInset = exposedTop;
        float alphaNorm = acc.fluid.avgAlphaNorm();
        float lumaNorm = acc.fluid.avgRawLumaNorm();
        int faceTint =
                (tinted && translucent && lodLevel >= 1)
                        ? encodeMacroWaterArgb(waterTintArgb, seabedRgb, waterDepthBlocks)
                        : (tinted ? waterTintArgb : 0xFFFFFFFF);
        int macroWaterHueOrAo =
                (tinted && translucent && lodLevel >= 1) ? quantizeSeabedHue2(seabedRgb) : 3;
        float op = translucent ? Math.clamp(solidFill * 1.15f, 0.55f, 0.95f) : 1.0f;
        int cellFlags =
                FLAG_SOLID
                        | FLAG_FLUID
                        | (translucent ? FLAG_TRANSLUCENT_FLUID : 0)
                        | (exposedTop ? FLAG_EXPOSED_WATER_TOP : 0)
                        | (allowFluidInset ? FLAG_FLUID_INSET : 0)
                        | (acc.fluidSideExposedToAir > 0 ? FLAG_FLUID_SIDE_EXPOSED : 0)
                        | (acc.hasBoundarySolid ? FLAG_BOUNDARY_SOLID_ANCHOR : 0);
        out.setCellMetrics(
                idx,
                cellFlags,
                faceTint,
                faceTint,
                acc.fluid.avgArgb(),
                macroWaterHueOrAo,
                acc.maxEmit,
                packCellDrop4(acc.n, effectiveMaxY),
                0,
                op,
                translucent ? (1.0f - op * 0.5f) : 0.0f,
                alphaNorm,
                lumaNorm,
                alphaX,
                alphaY,
                alphaZ,
                solidFill,
                0.0f);
    }

    private static void writeSolidCell(
            CellAccum acc,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            float solidFill,
            int grassTintArgb,
            float alphaX,
            float alphaY,
            float alphaZ,
            MacroCellGridSoa out,
            int idx) {
        acc.solid.resetDirBuckets();
        int rayLen = Math.min(acc.slice, 256);
        int dstBase = idx * 6;
        int tintMask = 0;
        int translucentFaceMask = 0;
        int exposedTopSolidCols = 0;
        for (int d = 0; d < 6; d++) {
            boolean isHorizontalSide = (d == 0 || d == 1 || d == 4 || d == 5);
            int offBase = d * 256;
            boolean hasExposedRay = false;
            for (int col = 0; col < rayLen; col++) {
                if (acc.solidOuterSid[offBase + col] != 0 && acc.solidOuterExposed[offBase + col]) {
                    hasExposedRay = true;
                    break;
                }
            }
            for (int col = 0; col < rayLen; col++) {
                int sid = acc.solidOuterSid[offBase + col];
                if (sid == 0 || (hasExposedRay && !acc.solidOuterExposed[offBase + col])) {
                    continue;
                }
                if (d == 2) {
                    exposedTopSolidCols++;
                }
                long vf = descriptors.flags(sid);
                boolean isTransSolid = MacroOpticalTintHelper.isStream0TranslucentSolid(vf);
                if (isHorizontalSide
                        && ((lodLevel >= 2 && isTopRimmedSoilState(descriptors, sid, vf))
                                || (acc.n >= 2 && isSnowyRimmedSoilState(descriptors, sid, vf)))) {
                    acc.solid.recordDirVote(
                            d,
                            resolveDirMat(descriptors, sid, 3),
                            2,
                            resolveDirTinted(descriptors, sid, vf, 3),
                            false,
                            isTransSolid);
                } else if (acc.n >= 2
                        && isHorizontalSide
                        && MacroPillarMaterialPolicy.isHorizontalPillarEndCapFace(
                                descriptors, sid, vf, d)) {
                    acc.solid.recordDirVote(
                            d,
                            resolveDirMat(descriptors, sid, 2),
                            2,
                            resolveDirTinted(descriptors, sid, vf, 2),
                            false,
                            isTransSolid);
                } else if (MacroPillarMaterialPolicy.isVerticalLogEndCapFace(
                        descriptors, sid, vf, d, lodLevel, acc.n)) {
                    acc.solid.recordDirVote(
                            d,
                            resolveDirMat(descriptors, sid, 0),
                            2,
                            resolveDirTinted(descriptors, sid, vf, 0),
                            false,
                            isTransSolid);
                } else {
                    boolean gs = BlockStateFlagBit.GRASS_SIDE_OVERLAY.isSet(vf);
                    int w = BlockStateFlagBit.STRUCTURE.isSet(vf) ? 5 : (gs ? 4 : 2);
                    acc.solid.recordDirVote(
                            d,
                            resolveDirMat(descriptors, sid, d),
                            w,
                            resolveDirTinted(descriptors, sid, vf, d),
                            d != 3 && gs,
                            isTransSolid);
                }
            }
            int win = acc.solid.winSlot(d);
            if (win >= 0) {
                out.faceMat6[dstBase + d] = acc.solid.dirMats[win];
                if ((acc.solid.dirTintFlags[win] & 3) != 0) {
                    tintMask |= (1 << d);
                }
                if ((acc.solid.dirTintFlags[win] & 4) != 0) {
                    translucentFaceMask |= (1 << d);
                }
            } else {
                out.faceMat6[dstBase + d] = acc.fallbackMats6[d];
                tintMask |= (acc.fallbackTintMask & (1 << d));
                translucentFaceMask |= (acc.fallbackTranslucentMask & (1 << d));
            }
        }
        boolean hasExposed = acc.solid.samples > 0;
        int volumeAlbedo = hasExposed ? acc.solid.avgArgb() : acc.fallbackArgb;
        int topColor = (tintMask & (1 << 2)) != 0 ? grassTintArgb : 0xFFFFFFFF;
        int sideColor = (tintMask & 0b111011) != 0 ? grassTintArgb : 0xFFFFFFFF;
        boolean splatted = false;

        int topOpenSolidCols =
                Math.max(
                        1,
                        exposedTopSolidCols > acc.aboveFullOpaqueCount
                                ? (exposedTopSolidCols - acc.aboveFullOpaqueCount)
                                : exposedTopSolidCols);
        int promotedOverlaySid = resolvePromotedThinOverlaySid(acc, topOpenSolidCols);
        int promotedOverlayMat =
                promotedOverlaySid > 0 ? resolveDirMat(descriptors, promotedOverlaySid, 2) : 0;
        if (promotedOverlayMat > 0) {
            out.faceMat6[dstBase + 2] = promotedOverlayMat;
            boolean ovTinted =
                    resolveDirTinted(
                            descriptors,
                            promotedOverlaySid,
                            descriptors.flags(promotedOverlaySid),
                            2);
            tintMask = ovTinted ? (tintMask | (1 << 2)) : (tintMask & ~(1 << 2));
            topColor = ovTinted ? grassTintArgb : 0xFFFFFFFF;
            float ovFrac =
                    Math.clamp(
                            (float) acc.thinOverlayColCount / (float) topOpenSolidCols, 0.5f, 1.0f);
            volumeAlbedo =
                    MacroVoxelDownsampler.lerpArgb(volumeAlbedo, acc.averageOverlayArgb(), ovFrac);
        } else {
            if (acc.thinOverlayColCount > 0) {
                float ovFrac =
                        Math.clamp(
                                        (float) acc.thinOverlayColCount / (float) topOpenSolidCols,
                                        0.0f,
                                        1.0f)
                                * 0.5f;
                volumeAlbedo =
                        MacroVoxelDownsampler.lerpArgb(
                                volumeAlbedo, acc.averageOverlayArgb(), ovFrac);
            }
            double normFlora = acc.floraWeightedSum / (double) acc.slice;
            if (normFlora > 1e-4 && acc.floraColorW > 1e-6) {
                float cov =
                        Math.clamp(
                                (float)
                                        (1.0
                                                - Math.exp(
                                                        -MacroVoxelDownsampler.FLORA_SPLAT_KAPPA
                                                                * normFlora)),
                                0.0f,
                                0.75f);
                int fArgb =
                        packRgb(
                                (int) Math.round(acc.floraR / acc.floraColorW),
                                (int) Math.round(acc.floraG / acc.floraColorW),
                                (int) Math.round(acc.floraB / acc.floraColorW));
                volumeAlbedo = MacroVoxelDownsampler.lerpArgb(volumeAlbedo, fArgb, cov);
                if (cov >= 0.08f) {
                    int covAlpha = Math.clamp(Math.round(cov * 255.0f), 1, 191);
                    boolean topTinted = (tintMask & (1 << 2)) != 0;
                    int splatRgb =
                            topTinted
                                    ? MacroVoxelDownsampler.lerpArgb(grassTintArgb, fArgb, cov)
                                    : fArgb;
                    topColor = (covAlpha << 24) | (splatRgb & 0x00FFFFFF);
                    tintMask |= (1 << 2);
                    splatted = true;
                }
            }
        }
        if (translucentFaceMask != 0 && acc.translucentSubstrateRgb != 0) {
            int transTint =
                    MacroOpticalTintHelper.computeTranslucentSolidTintArgb(
                            acc.averageTranslucentSolidProxyArgb(), acc.translucentSubstrateRgb);
            if (transTint != 0xFFFFFFFF) {
                if (promotedOverlayMat == 0
                        && !splatted
                        && (translucentFaceMask & (1 << 2)) != 0
                        && (tintMask & (1 << 2)) == 0) {
                    topColor = transTint;
                    tintMask |= (1 << 2);
                }
                int transSideMask = translucentFaceMask & 0b111011;
                if (transSideMask != 0 && (tintMask & 0b111011) == 0) {
                    sideColor = transTint;
                    tintMask |= transSideMask;
                }
                if (acc.translucentSolidSamples * 2 >= acc.solidFillCount) {
                    volumeAlbedo = MacroVoxelDownsampler.multiplyArgb(volumeAlbedo, transTint);
                }
            }
        }
        out.setFaceTintMask(idx, tintMask);
        float op =
                Math.clamp(
                        Math.max(solidFill * 1.25f, Math.max(Math.max(alphaX, alphaZ), alphaY)),
                        0.5f,
                        1.0f);
        int cellFlags =
                FLAG_SOLID
                        | FLAG_TERRAIN_SOLID
                        | (acc.structureCount > 0 ? FLAG_STRUCTURE : 0)
                        | (acc.verticalLogCount > 0 ? FLAG_VERTICAL_LOG : 0)
                        | (splatted ? FLAG_FLORA_SPLATTED : 0)
                        | (acc.hasBoundarySolid ? FLAG_BOUNDARY_SOLID_ANCHOR : 0);
        // Use acc.maxSolidY (not acc.solid.maxY): an unexposed solid block above exposed lower rock
        // is provably buried beneath solid terrain above, so dropping topDrop4 below acc.maxSolidY
        // would punch a fake 1-block internal slit and emit phantom rock faces inside cave
        // ceilings.
        int maxY = Math.max(acc.maxSolidY, acc.maxBoundarySolidY);
        float skyVis =
                (acc.solidFillCount == acc.vol && acc.aboveFullOpaqueCount == acc.slice)
                        ? 0.0f
                        : (1.0f - op * 0.8f);
        out.setCellMetrics(
                idx,
                cellFlags,
                topColor,
                sideColor,
                volumeAlbedo,
                3,
                acc.maxEmit,
                packCellDrop4(acc.n, maxY),
                0,
                op,
                skyVis,
                0f,
                0f,
                alphaX,
                alphaY,
                alphaZ,
                solidFill,
                0.0f);
    }

    private static int resolvePromotedThinOverlaySid(CellAccum acc, int topOpenSolidCols) {
        if (acc.thinOverlayColCount > 0
                && acc.thinOverlayColCount * 2 >= topOpenSolidCols
                && acc.thinOverlayColCount > acc.floraColCount) {
            return acc.dominantThinOverlaySid();
        }
        return 0;
    }

    private static int packCellDrop4(int cellDim, int maxFilledY) {
        int clampedMax = maxFilledY >= 0 ? Math.min(maxFilledY, cellDim - 1) : (cellDim - 1);
        int dropBlocks = (cellDim - 1) - clampedMax;
        return QuadData.packScaledTopDrop4(dropBlocks, cellDim);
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
        int normSprite =
                packRgb(
                        (int) Math.round(r * scale),
                        (int) Math.round(g * scale),
                        (int) Math.round(b * scale));
        return MacroVoxelDownsampler.multiplyArgb(normSprite, grassTintArgb);
    }

    static int packRgb(int r, int g, int b) {
        return 0xFF000000
                | (Math.clamp(r, 0, 255) << 16)
                | (Math.clamp(g, 0, 255) << 8)
                | Math.clamp(b, 0, 255);
    }
}
