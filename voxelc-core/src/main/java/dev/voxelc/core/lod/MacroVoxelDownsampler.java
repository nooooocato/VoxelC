package dev.voxelc.core.lod;

import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.streaming.VoxelSectionSnapshot;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import dev.voxelc.core.world.BlockStateFlagBit;
import java.util.Arrays;
import java.util.Objects;

/**
 * Optical non-bald Clipmap macro-voxel downsampler for {@code LOD 1..5} ({@code FR-5}).
 *
 * <p>Downsamples fine {@code N×N×N} block cells ({@code N = 1 << lod}, {@code lod ∈ [1..4]} per
 * single {@code 16×16×16} section) using {@link BlockStateDescriptorTable} flat SoA descriptors:
 * <ol>
 *   <li><b>True per-material mode voting</b>: fixed primitive vote tables pick the true dominant
 *       solid/fluid/canopy/column material with separate {@code top} and {@code side} material IDs
 *       (preserving log bark vs top rings and grass top vs dual-layer grass side);</li>
 *   <li><b>Anisotropic Beer-Lambert canopy survival</b>: leaves accumulate
 *       {@code sigma_i = -ln(1 - min(alpha_i, 0.99))} and win over minority interior logs while
 *       respecting biome-tinted vs untinted leaves (e.g. cherry/azalea);</li>
 *   <li><b>Separate fluid resolution &amp; 3-channel biome tints</b>: grass, foliage, and water
 *       receive independent biome tint resolvers so oceans render crisp biome blue rather than gray
 *       or coastal yellow sand bleed;</li>
 *   <li><b>18×18×18 halo boundary culling &amp; exposed-air light sampling</b>: culls hidden
 *       inter-section solid/fluid seam faces (0 quads + {@code NONE_VISIBLE} for buried underground
 *       rock) while keeping Nether caverns, long underground cave rivers, and epic overhangs fully
 *       visible with accurate exposed sky/block lighting.</li>
 * </ol>
 */
public final class MacroVoxelDownsampler {

    /** Exponential top-splat optical extinction constant {@code kappa} for crops/flowers/tall-grass. */
    public static final float FLORA_SPLAT_KAPPA = 2.4f;

    /** Minimum block light emission preserved into far-field night village glow ({@code FR-5}). */
    public static final int NIGHT_VILLAGE_EMISSION_THRESHOLD = 4;

    /** Default Overworld ocean blue fallback tint when callers omit an explicit water tint. */
    public static final int DEFAULT_WATER_TINT_ARGB = 0xFF3F76E4;

    private static final int[] DIR_DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DIR_DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DIR_DZ = {0, 0, 0, 0, 1, -1};
    private static final int MAX_VOTE_BUCKETS = 16;

    private MacroVoxelDownsampler() {
    }

    /** Optical summary of one downsampled {@code N×N×N} macro-voxel cell. */
    public record MacroCell(
            boolean solid,
            int materialId,
            int sideMaterialId,
            int topArgb,
            int sideArgb,
            boolean topBiomeTinted,
            boolean sideBiomeTinted,
            boolean floraSplatted,
            int porosityAo,
            int emittedLight,
            float opacity,
            float skyVis,
            int volumeAlbedoArgb,
            boolean isFluid
    ) {
        /** Backward-compatible constructor defaulting {@code isFluid = false}. */
        public MacroCell(
                boolean solid, int materialId, int sideMaterialId,
                int topArgb, int sideArgb,
                boolean topBiomeTinted, boolean sideBiomeTinted, boolean floraSplatted,
                int porosityAo, int emittedLight, float opacity, float skyVis, int volumeAlbedoArgb) {
            this(solid, materialId, sideMaterialId, topArgb, sideArgb,
                    topBiomeTinted, sideBiomeTinted, floraSplatted,
                    porosityAo, emittedLight, opacity, skyVis, volumeAlbedoArgb, false);
        }

        public static final MacroCell EMPTY = new MacroCell(
                false, 0, 0, 0xFFFFFFFF, 0xFFFFFFFF, false, false, false, 3, 0, 0.0f, 1.0f, 0, false);

        /** Packs this cell into a single {@code R8G8B8A8_UNORM} {@code ClipmapVolume3D} texel. */
        public int toVolume3DTexelRgba8() {
            if (!solid && opacity <= 0.01f && emittedLight == 0) {
                return 0;
            }
            int r = (volumeAlbedoArgb >>> 16) & 0xFF;
            int g = (volumeAlbedoArgb >>> 8) & 0xFF;
            int b = volumeAlbedoArgb & 0xFF;
            if (emittedLight >= NIGHT_VILLAGE_EMISSION_THRESHOLD) {
                float boost = Math.min(1.0f, emittedLight / 15.0f) * 0.45f;
                r = Math.min(255, Math.round(r + (255 - r) * boost));
                g = Math.min(255, Math.round(g + (225 - g) * boost));
                b = Math.min(255, Math.round(b + (155 - b) * boost));
            }
            int a = Math.clamp(Math.round(Math.max(opacity, solid ? 0.85f : 0.0f) * 255.0f), 0, 255);
            return (a << 24) | (b << 16) | (g << 8) | r;
        }
    }

    /** Downsampled macro-section output ready for Arena V3 upload, {@code ClipmapVolume3D}, or {@code .vclod} cache. */
    public record DownsampledSection(
            int lodLevel,
            int[] packedVoxelQuads,
            int quadCount,
            int[] biomePalette,
            int biomePaletteCount,
            int maxEmittedLight,
            int[] volume3DTexels,
            byte uniformLight,
            short visibilityMask
    ) {
        /** Backward-compatible constructor defaulting daylight uniform light and {@code ALL_VISIBLE}. */
        public DownsampledSection(
                int lodLevel, int[] packedVoxelQuads, int quadCount,
                int[] biomePalette, int biomePaletteCount, int maxEmittedLight, int[] volume3DTexels) {
            this(lodLevel, packedVoxelQuads, quadCount, biomePalette, biomePaletteCount,
                    maxEmittedLight, volume3DTexels,
                    (byte) (0xF0 | (maxEmittedLight & 0xF)), SectionVisibilityBuilder.ALL_VISIBLE);
        }
    }

    /** Beer-Lambert canopy survival threshold {@code tau(L)} for Clipmap ring {@code lod ∈ [1..5]}. */
    public static float canopyThresholdForLod(int lodLevel) {
        int l = Math.clamp(lodLevel, 1, 5);
        return 0.28f + 0.03f * (l - 1);
    }

    /** Convenience overload sharing {@code biomeTintArgb} for grass/foliage and default water tint. */
    public static DownsampledSection downsampleSectionSnapshot(
            VoxelSectionSnapshot snapshot,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int biomeTintArgb
    ) {
        return downsampleSectionSnapshot(
                snapshot, lodLevel, descriptors, biomeTintArgb, biomeTintArgb, DEFAULT_WATER_TINT_ARGB);
    }

    /**
     * Downsamples a complete {@code 18×18×18} {@link VoxelSectionSnapshot} into a single-section
     * Clipmap {@code LOD 1..4} {@link DownsampledSection} with 3-channel biome tints, halo seam
     * culling, exposed-air uniform lighting, and conservative cave visibility classification.
     */
    public static DownsampledSection downsampleSectionSnapshot(
            VoxelSectionSnapshot snapshot,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb
    ) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(descriptors, "descriptors");
        int lod = Math.clamp(lodLevel, 1, 4);
        int cellDim = 1 << lod;
        int cellsPerAxis = 16 / cellDim;
        int slice = cellDim * cellDim;
        int[] cellStates = new int[slice * cellDim];
        int[] aboveStates = new int[slice];
        MacroCell[] grid = new MacroCell[4096];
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
                    MacroCell cell = downsampleCell(
                            cellStates, aboveStates, cellDim, lod, descriptors,
                            grassTintArgb, foliageTintArgb, waterTintArgb);
                    grid[(my << 8) | (mz << 4) | mx] = cell;
                    if (cell.solid() && !cell.isFluid() && cell.opacity() >= 0.99f) {
                        fullyOpaqueSolidCells++;
                    }
                }
            }
        }
        int totalCells = cellsPerAxis * cellsPerAxis * cellsPerAxis;
        short visMask = (fullyOpaqueSolidCells == totalCells)
                ? SectionVisibilityBuilder.NONE_VISIBLE
                : SectionVisibilityBuilder.ALL_VISIBLE;
        return emitMacroQuadsInternal(lod, grid, cellsPerAxis, cellDim, snapshot, descriptors, visMask);
    }

    private static boolean copyCellStates(
            VoxelSectionSnapshot snapshot, int baseX, int baseY, int baseZ,
            int cellDim, int slice, int[] outStates) {
        boolean anyNonAir = false;
        for (int ly = 0; ly < cellDim; ly++) {
            int yOff = ly * slice;
            for (int lz = 0; lz < cellDim; lz++) {
                int zOff = yOff + lz * cellDim;
                for (int lx = 0; lx < cellDim; lx++) {
                    int sid = snapshot.blockStateId(baseX + lx, baseY + ly, baseZ + lz);
                    outStates[zOff + lx] = sid;
                    if (sid > 0) {
                        anyNonAir = true;
                    }
                }
            }
        }
        return anyNonAir;
    }

    private static void copyAboveStates(
            VoxelSectionSnapshot snapshot, int baseX, int aboveY, int baseZ, int cellDim, int[] outAbove) {
        for (int lz = 0; lz < cellDim; lz++) {
            int zOff = lz * cellDim;
            for (int lx = 0; lx < cellDim; lx++) {
                outAbove[zOff + lx] = snapshot.blockStateId(baseX + lx, aboveY, baseZ + lz);
            }
        }
    }

    /** Zero-allocation fixed-size mode voting table for material IDs within one macro-voxel cell. */
    private static final class MatVoteTable {
        final int[] topMats = new int[MAX_VOTE_BUCKETS];
        final int[] sideMats = new int[MAX_VOTE_BUCKETS];
        final int[] weights = new int[MAX_VOTE_BUCKETS];
        final boolean[] biomeTinted = new boolean[MAX_VOTE_BUCKETS];
        final boolean[] grassSide = new boolean[MAX_VOTE_BUCKETS];
        int count;

        void vote(int topMat, int sideMat, boolean tinted, boolean hasGrassSide, int weight) {
            for (int i = 0; i < count; i++) {
                if (topMats[i] == topMat && sideMats[i] == sideMat) {
                    weights[i] += weight;
                    biomeTinted[i] |= tinted;
                    grassSide[i] |= hasGrassSide;
                    return;
                }
            }
            if (count < MAX_VOTE_BUCKETS) {
                int idx = count++;
                topMats[idx] = topMat;
                sideMats[idx] = sideMat;
                weights[idx] = weight;
                biomeTinted[idx] = tinted;
                grassSide[idx] = hasGrassSide;
            }
        }

        int winnerIndex() {
            int bestIdx = -1;
            int bestW = -1;
            for (int i = 0; i < count; i++) {
                if (weights[i] > bestW || (weights[i] == bestW && grassSide[i] && bestIdx >= 0 && !grassSide[bestIdx])) {
                    bestW = weights[i];
                    bestIdx = i;
                }
            }
            return bestIdx;
        }
    }

    /** Mutable accumulator keeping {@link #downsampleCell} flat and low-NPath. */
    private static final class CellAccum {
        final int n;
        final int slice;
        final int vol;
        final int[] colVerticalCounts;

        final MatVoteTable solidVotes = new MatVoteTable();
        final MatVoteTable fluidVotes = new MatVoteTable();
        final MatVoteTable canopyVotes = new MatVoteTable();
        final MatVoteTable colVotes = new MatVoteTable();

        int solidCount;
        int topLayerSolidCount;
        int fluidCount;
        int topLayerFluidCount;
        int canopyCount;
        int glassCount;
        int portalCount;
        int staticBeCount;
        int maxEmit;
        int maxVerticalCol;

        double sigmaTotal;
        double canopyR, canopyG, canopyB;
        double solidR, solidG, solidB;
        double fluidR, fluidG, fluidB;
        double colR, colG, colB;
        int colVoxelCount;

        int dominantSpecialTopMat;
        int dominantSpecialSideMat;
        int dominantSpecialArgb = 0xFF99CCFF;

        double floraWeightedSum;
        double floraR, floraG, floraB, floraColorW;

        double aboveCanopySigma;
        double aboveCanopyR, aboveCanopyG, aboveCanopyB;
        int aboveCanopyCount;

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

    /** Convenience overload sharing {@code biomeTintArgb} for grass/foliage and default water tint. */
    public static MacroCell downsampleCell(
            int[] stateIds,
            int[] aboveStateIds,
            int cellDim,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int biomeTintArgb
    ) {
        return downsampleCell(
                stateIds, aboveStateIds, cellDim, lodLevel, descriptors,
                biomeTintArgb, biomeTintArgb, DEFAULT_WATER_TINT_ARGB);
    }

    /**
     * Evaluates optical survival and surface-flora / overlay / canopy splatting for a single
     * {@code cellDim × cellDim × cellDim} block volume ({@code cellDim = 1 << lodLevel}).
     */
    public static MacroCell downsampleCell(
            int[] stateIds,
            int[] aboveStateIds,
            int cellDim,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb
    ) {
        Objects.requireNonNull(stateIds, "stateIds");
        Objects.requireNonNull(descriptors, "descriptors");
        int n = Math.max(1, cellDim);
        CellAccum acc = new CellAccum(n);
        if (stateIds.length < acc.vol) {
            throw new IllegalArgumentException("stateIds length " + stateIds.length + " < " + acc.vol);
        }

        accumulateInteriorVoxels(acc, stateIds, lodLevel, descriptors, grassTintArgb, foliageTintArgb, waterTintArgb);
        accumulateAboveLayer(acc, aboveStateIds, lodLevel, descriptors, grassTintArgb, foliageTintArgb);
        return resolveMacroCell(acc, lodLevel, grassTintArgb, foliageTintArgb, waterTintArgb);
    }

    private static void accumulateInteriorVoxels(
            CellAccum acc, int[] stateIds, int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        int n = acc.n;
        int slice = acc.slice;
        for (int y = 0; y < n; y++) {
            int yBase = y * slice;
            boolean isTopLayer = (y == n - 1);
            for (int z = 0; z < n; z++) {
                int zBase = yBase + z * n;
                for (int x = 0; x < n; x++) {
                    int sid = stateIds[zBase + x];
                    if (sid <= 0) {
                        continue;
                    }
                    int flags = descriptors.flags(sid);
                    if (BlockStateFlagBit.AIR.isSet(flags)) {
                        continue;
                    }
                    classifyVoxel(acc, sid, flags, z * n + x, isTopLayer, lodLevel,
                            descriptors, grassTintArgb, foliageTintArgb, waterTintArgb);
                }
            }
        }
    }

    private static void classifyVoxel(
            CellAccum acc, int sid, int flags, int colIdx, boolean isTopLayer, int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        int emit = descriptors.lightEmission(sid);
        if (emit >= NIGHT_VILLAGE_EMISSION_THRESHOLD && emit > acc.maxEmit) {
            acc.maxEmit = emit;
        }
        int topMatId = descriptors.lodProxyMaterialId(sid);
        int sideMatId = descriptors.sideProxyMaterialId(sid);
        if (sideMatId == 0) {
            sideMatId = topMatId;
        }
        boolean biomeTinted = BlockStateFlagBit.BIOME_TINTED.isSet(flags);
        int rawArgb = descriptors.proxyArgb(sid);

        // Track vertical continuity independently so full-cube logs/pillars ALSO count toward solid fill!
        if (BlockStateFlagBit.VERTICAL_COLUMN.isSet(flags)) {
            int c = ++acc.colVerticalCounts[colIdx];
            if (c > acc.maxVerticalCol) {
                acc.maxVerticalCol = c;
            }
            int colArgb = biomeTinted ? multiplyArgb(rawArgb, grassTintArgb) : rawArgb;
            acc.colVotes.vote(topMatId, sideMatId, biomeTinted, false, 1);
            acc.colR += (colArgb >>> 16) & 0xFF;
            acc.colG += (colArgb >>> 8) & 0xFF;
            acc.colB += colArgb & 0xFF;
            acc.colVoxelCount++;
        }

        if (BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags)) {
            acc.portalCount++;
            acc.maxEmit = Math.max(acc.maxEmit, 11);
            acc.dominantSpecialTopMat = topMatId;
            acc.dominantSpecialSideMat = sideMatId;
            acc.dominantSpecialArgb = rawArgb;
        } else if (BlockStateFlagBit.GLASS_SHELL.isSet(flags)) {
            acc.glassCount++;
            if (acc.dominantSpecialTopMat == 0) {
                acc.dominantSpecialTopMat = topMatId;
                acc.dominantSpecialSideMat = sideMatId;
                acc.dominantSpecialArgb = rawArgb;
            }
        } else if (BlockStateFlagBit.STATIC_BE_PROXY.isSet(flags) && lodLevel >= 2) {
            acc.staticBeCount++;
            if (acc.dominantSpecialTopMat == 0) {
                acc.dominantSpecialTopMat = topMatId;
                acc.dominantSpecialSideMat = sideMatId;
                acc.dominantSpecialArgb = rawArgb;
            }
        } else if (BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)) {
            acc.canopyCount++;
            float alpha = Math.clamp(descriptors.opaqueRatio(sid), 0.15f, 0.99f);
            acc.sigmaTotal += -Math.log(1.0 - alpha);
            int leafArgb = biomeTinted ? multiplyArgb(rawArgb, foliageTintArgb) : rawArgb;
            acc.canopyVotes.vote(topMatId, sideMatId, biomeTinted, false, 1);
            acc.canopyR += (leafArgb >>> 16) & 0xFF;
            acc.canopyG += (leafArgb >>> 8) & 0xFF;
            acc.canopyB += leafArgb & 0xFF;
        } else if (BlockStateFlagBit.FLUID.isSet(flags)) {
            acc.fluidCount++;
            if (isTopLayer) {
                acc.topLayerFluidCount++;
            }
            int fluidArgb = biomeTinted ? multiplyArgb(rawArgb, waterTintArgb) : rawArgb;
            acc.fluidVotes.vote(topMatId, sideMatId, biomeTinted, false, isTopLayer ? 2 : 1);
            acc.fluidR += (fluidArgb >>> 16) & 0xFF;
            acc.fluidG += (fluidArgb >>> 8) & 0xFF;
            acc.fluidB += fluidArgb & 0xFF;
        } else if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags)
                || BlockStateFlagBit.THIN_OVERLAY.isSet(flags)) {
            int floraArgb = biomeTinted ? multiplyArgb(rawArgb, grassTintArgb) : rawArgb;
            acc.addFlora(floraArgb, descriptors.floraTopCoverage(sid), descriptors.floraAvgHeightBlocks(sid));
        } else if (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                || descriptors.opaqueRatio(sid) >= 0.45f) {
            acc.solidCount++;
            if (isTopLayer) {
                acc.topLayerSolidCount++;
            }
            boolean hasGrassSide = BlockStateFlagBit.GRASS_SIDE_OVERLAY.isSet(flags);
            int voteWeight = (isTopLayer && hasGrassSide) ? 2 : 1;
            int solidArgb = biomeTinted ? multiplyArgb(rawArgb, grassTintArgb) : rawArgb;
            acc.solidVotes.vote(topMatId, sideMatId, biomeTinted, hasGrassSide, voteWeight);
            acc.solidR += (solidArgb >>> 16) & 0xFF;
            acc.solidG += (solidArgb >>> 8) & 0xFF;
            acc.solidB += solidArgb & 0xFF;
        }
    }

    private static void accumulateAboveLayer(
            CellAccum acc, int[] aboveStateIds, int lodLevel,
            BlockStateDescriptorTable descriptors, int grassTintArgb, int foliageTintArgb) {
        if (aboveStateIds == null || aboveStateIds.length < acc.slice) {
            return;
        }
        for (int i = 0; i < acc.slice; i++) {
            int sid = aboveStateIds[i];
            if (sid <= 0) {
                continue;
            }
            int flags = descriptors.flags(sid);
            int emit = descriptors.lightEmission(sid);
            if (emit >= NIGHT_VILLAGE_EMISSION_THRESHOLD && emit > acc.maxEmit) {
                acc.maxEmit = emit;
            }
            int argb = descriptors.proxyArgb(sid);
            boolean tinted = BlockStateFlagBit.BIOME_TINTED.isSet(flags);
            if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags)
                    || BlockStateFlagBit.THIN_OVERLAY.isSet(flags)) {
                acc.addFlora(tinted ? multiplyArgb(argb, grassTintArgb) : argb,
                        descriptors.floraTopCoverage(sid), descriptors.floraAvgHeightBlocks(sid));
            } else if (lodLevel >= 4 && BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)) {
                int leafArgb = tinted ? multiplyArgb(argb, foliageTintArgb) : argb;
                float alpha = Math.clamp(descriptors.opaqueRatio(sid), 0.15f, 0.99f);
                acc.aboveCanopySigma += -Math.log(1.0 - alpha);
                acc.aboveCanopyR += (leafArgb >>> 16) & 0xFF;
                acc.aboveCanopyG += (leafArgb >>> 8) & 0xFF;
                acc.aboveCanopyB += leafArgb & 0xFF;
                acc.aboveCanopyCount++;
            }
        }
    }

    private static MacroCell resolveMacroCell(
            CellAccum acc, int lodLevel, int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        int solidTotal = acc.solidCount + acc.fluidCount;
        float solidFill = (float) solidTotal / (float) acc.vol;
        float canopySurvival = (float) (1.0 - Math.exp(-acc.sigmaTotal / (double) acc.slice));
        float tau = canopyThresholdForLod(lodLevel);
        int verticalMin = Math.max(1, acc.n / 2);

        // Canopy wins over minority interior tree logs (e.g. 6 leaves + 2 logs in a 2x2x2 crown).
        if (acc.canopyCount > 0 && canopySurvival >= tau && acc.canopyCount > solidTotal) {
            return buildCanopyMacroCell(acc, canopySurvival, foliageTintArgb);
        }
        if (solidFill >= 0.25f) {
            if (acc.fluidCount > 0
                    && (acc.fluidCount >= acc.solidCount || acc.topLayerFluidCount > acc.topLayerSolidCount)) {
                return buildFluidMacroCell(acc, solidFill, waterTintArgb);
            }
            return buildSolidMacroCell(acc, solidFill, lodLevel, grassTintArgb);
        }
        if (acc.canopyCount > 0 && canopySurvival >= tau) {
            return buildCanopyMacroCell(acc, canopySurvival, foliageTintArgb);
        }
        if (acc.maxVerticalCol >= verticalMin && acc.colVoxelCount > 0) {
            return buildColumnMacroCell(acc);
        }
        return resolveSpecialOrEmptyCell(acc);
    }

    private static MacroCell buildCanopyMacroCell(CellAccum acc, float canopySurvival, int foliageTintArgb) {
        int w = acc.canopyVotes.winnerIndex();
        int topMat = w >= 0 ? acc.canopyVotes.topMats[w] : 0;
        int sideMat = w >= 0 ? acc.canopyVotes.sideMats[w] : topMat;
        boolean tinted = w >= 0 && acc.canopyVotes.biomeTinted[w];
        int avgCanopyArgb = packRgb(
                (int) Math.round(acc.canopyR / acc.canopyCount),
                (int) Math.round(acc.canopyG / acc.canopyCount),
                (int) Math.round(acc.canopyB / acc.canopyCount));
        int porosityAo = Math.clamp(Math.round((1.0f - canopySurvival * 0.55f) * 3.0f), 1, 3);
        int faceTint = tinted ? foliageTintArgb : 0xFFFFFFFF;
        return new MacroCell(
                true, topMat, sideMat, faceTint, faceTint, tinted, tinted, false,
                porosityAo, acc.maxEmit, canopySurvival, 1.0f - canopySurvival * 0.7f, avgCanopyArgb, false);
    }

    private static MacroCell buildFluidMacroCell(CellAccum acc, float solidFill, int waterTintArgb) {
        int w = acc.fluidVotes.winnerIndex();
        int topMat = w >= 0 ? acc.fluidVotes.topMats[w] : 0;
        int sideMat = w >= 0 ? acc.fluidVotes.sideMats[w] : topMat;
        boolean tinted = w >= 0 && acc.fluidVotes.biomeTinted[w];
        int avgFluidArgb = packRgb(
                (int) Math.round(acc.fluidR / acc.fluidCount),
                (int) Math.round(acc.fluidG / acc.fluidCount),
                (int) Math.round(acc.fluidB / acc.fluidCount));
        int faceTint = tinted ? waterTintArgb : 0xFFFFFFFF;
        float opacity = Math.clamp(solidFill * 1.15f, 0.55f, 0.95f);
        return new MacroCell(
                true, topMat, sideMat, faceTint, faceTint, tinted, tinted, false,
                3, acc.maxEmit, opacity, 1.0f - opacity * 0.5f, avgFluidArgb, true);
    }

    private static MacroCell buildColumnMacroCell(CellAccum acc) {
        int w = acc.colVotes.winnerIndex();
        int topMat = w >= 0 ? acc.colVotes.topMats[w] : 0;
        int sideMat = w >= 0 ? acc.colVotes.sideMats[w] : topMat;
        int avgColArgb = packRgb(
                (int) Math.round(acc.colR / acc.colVoxelCount),
                (int) Math.round(acc.colG / acc.colVoxelCount),
                (int) Math.round(acc.colB / acc.colVoxelCount));
        float vOpacity = Math.clamp((float) acc.maxVerticalCol / (float) acc.n, 0.45f, 1.0f);
        return new MacroCell(
                true, topMat, sideMat, 0xFFFFFFFF, 0xFFFFFFFF, false, false, false,
                2, acc.maxEmit, vOpacity, 1.0f - vOpacity * 0.5f, avgColArgb, false);
    }

    private static MacroCell resolveSpecialOrEmptyCell(CellAccum acc) {
        boolean specialSurvives = acc.portalCount > 0
                || acc.glassCount >= Math.max(1, acc.slice / 2)
                || acc.staticBeCount >= Math.max(1, acc.vol / 4);
        if (specialSurvives) {
            float sOpacity = acc.portalCount > 0 ? 0.95f : 0.60f;
            return new MacroCell(
                    true, acc.dominantSpecialTopMat, acc.dominantSpecialSideMat,
                    0xFFFFFFFF, 0xFFFFFFFF, false, false, false,
                    3, acc.maxEmit, sOpacity, 1.0f - sOpacity * 0.4f, acc.dominantSpecialArgb, false);
        }
        if (acc.maxEmit >= NIGHT_VILLAGE_EMISSION_THRESHOLD) {
            return new MacroCell(
                    false, 0, 0, 0xFFFFFFFF, 0xFFFFFFFF, false, false, false,
                    3, acc.maxEmit, 0.15f, 1.0f, 0xFFFFD88A, false);
        }
        return MacroCell.EMPTY;
    }

    private static MacroCell buildSolidMacroCell(
            CellAccum acc, float solidFill, int lodLevel, int grassTintArgb) {
        int wIdx = acc.solidVotes.winnerIndex();
        int topMat = wIdx >= 0 ? acc.solidVotes.topMats[wIdx] : 0;
        int sideMat = wIdx >= 0 ? acc.solidVotes.sideMats[wIdx] : topMat;
        boolean domTinted = wIdx >= 0 && acc.solidVotes.biomeTinted[wIdx];
        boolean domGrassSide = wIdx >= 0 && acc.solidVotes.grassSide[wIdx];

        int avgSolidArgb = packRgb(
                (int) Math.round(acc.solidR / Math.max(1, acc.solidCount)),
                (int) Math.round(acc.solidG / Math.max(1, acc.solidCount)),
                (int) Math.round(acc.solidB / Math.max(1, acc.solidCount)));
        int volumeAlbedo = avgSolidArgb;

        // Shader-aligned tint contract: non-tinted faces keep white (biomeTint=false),
        // biome-tinted / grass-side faces carry pure grassTintArgb (never double-multiplied albedo!).
        boolean topTinted = domTinted || domGrassSide;
        boolean sideTinted = domTinted || domGrassSide;
        int topColor = topTinted ? grassTintArgb : 0xFFFFFFFF;
        int sideColor = sideTinted ? grassTintArgb : 0xFFFFFFFF;
        boolean splatted = false;

        // Coverage-weighted surface-flora & thin-overlay top-splat: w = 1 - exp(-kappa * sum(h_k * c_k) / slice)
        double normFlora = acc.floraWeightedSum / (double) acc.slice;
        if (normFlora > 1e-4 && acc.floraColorW > 1e-6) {
            float w = (float) (1.0 - Math.exp(-FLORA_SPLAT_KAPPA * normFlora));
            int fArgb = packRgb(
                    (int) Math.round(acc.floraR / acc.floraColorW),
                    (int) Math.round(acc.floraG / acc.floraColorW),
                    (int) Math.round(acc.floraB / acc.floraColorW));
            volumeAlbedo = lerpArgb(volumeAlbedo, fArgb, Math.clamp(w, 0.0f, 0.95f));
            if (w >= 0.08f) {
                topColor = volumeAlbedo;
                topTinted = true;
                splatted = true;
            }
        }

        // LOD 4..5 sparse canopy-to-terrain top-splat
        if (lodLevel >= 4 && acc.aboveCanopySigma > 0.0 && acc.aboveCanopyCount > 0) {
            int avgAboveCanopy = packRgb(
                    (int) Math.round(acc.aboveCanopyR / acc.aboveCanopyCount),
                    (int) Math.round(acc.aboveCanopyG / acc.aboveCanopyCount),
                    (int) Math.round(acc.aboveCanopyB / acc.aboveCanopyCount));
            float canopyW = (float) (1.0 - Math.exp(-acc.aboveCanopySigma / (double) acc.slice));
            volumeAlbedo = lerpArgb(volumeAlbedo, avgAboveCanopy, Math.clamp(canopyW * 0.85f, 0.0f, 0.90f));
            topColor = volumeAlbedo;
            topTinted = true;
            splatted = true;
        }

        float opacity = Math.clamp(solidFill * 1.25f, 0.5f, 1.0f);
        return new MacroCell(
                true, topMat, sideMat,
                topColor, sideColor, topTinted, sideTinted, splatted,
                3, acc.maxEmit, opacity, 1.0f - opacity * 0.8f, volumeAlbedo, false);
    }

    /**
     * Emits packed 8-byte {@link QuadData} Stream-0 quads (2 ints per quad) for a {@code 16×16×16}
     * grid of {@link MacroCell}s without halo neighbor culling (for direct unit testing).
     */
    public static DownsampledSection emitMacroQuads(int lodLevel, MacroCell[] cells16x16x16) {
        return emitMacroQuadsInternal(
                lodLevel, cells16x16x16, 16, 1 << Math.clamp(lodLevel, 1, 4),
                null, null, SectionVisibilityBuilder.ALL_VISIBLE);
    }

    private static DownsampledSection emitMacroQuadsInternal(
            int lodLevel,
            MacroCell[] cells16x16x16,
            int activeDim,
            int cellDim,
            VoxelSectionSnapshot snapshot,
            BlockStateDescriptorTable descriptors,
            short visibilityMask) {
        Objects.requireNonNull(cells16x16x16, "cells16x16x16");
        if (cells16x16x16.length != 4096) {
            throw new IllegalArgumentException("Expected 4096 macro cells, got " + cells16x16x16.length);
        }
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        int paletteCount = 1;

        int[] quads = new int[1024];
        int quadCount = 0;
        int maxEmit = 0;
        int[] volTexels = new int[4096];
        QuadDirection[] dirs = QuadDirection.values();

        for (int idx = 0; idx < 4096; idx++) {
            MacroCell cell = cells16x16x16[idx];
            if (cell == null) {
                continue;
            }
            if (cell.emittedLight() > maxEmit) {
                maxEmit = cell.emittedLight();
            }
            volTexels[idx] = cell.toVolume3DTexelRgba8();
        }

        long skySum = 0L;
        long skyWeight = 0L;
        long blkSum = 0L;
        long blkWeight = 0L;

        // Emit faces grouped by canonical QuadDirection (0..5) so Stream0LayoutHints dirEnds works identically to GreedyMesher.
        for (int d = 0; d < 6; d++) {
            QuadDirection dir = dirs[d];
            boolean isTop = dir == QuadDirection.UP;
            boolean isBottom = dir == QuadDirection.DOWN;
            int dx = DIR_DX[d];
            int dy = DIR_DY[d];
            int dz = DIR_DZ[d];
            int faceLightW = isTop ? 2 : 1;
            for (int y = 0; y < activeDim; y++) {
                for (int z = 0; z < activeDim; z++) {
                    for (int x = 0; x < activeDim; x++) {
                        MacroCell cell = cells16x16x16[(y << 8) | (z << 4) | x];
                        if (cell == null || !cell.solid()) {
                            continue;
                        }
                        if (isFaceOccluded(cells16x16x16, cell, x, y, z, dx, dy, dz,
                                activeDim, cellDim, snapshot, descriptors)) {
                            continue;
                        }
                        if (snapshot != null) {
                            int packedL = sampleExposedNeighborLight(snapshot, x, y, z, dx, dy, dz, cellDim);
                            int sL = (packedL >>> 4) & 0xF;
                            int bL = packedL & 0xF;
                            if (sL > 0) {
                                skySum += (long) sL * faceLightW;
                                skyWeight += faceLightW;
                            }
                            if (bL > 0) {
                                blkSum += (long) bL * faceLightW;
                                blkWeight += faceLightW;
                            }
                        }
                        int ao = cell.porosityAo() & 0x3;
                        int matId = isTop ? cell.materialId() : cell.sideMaterialId();
                        boolean biomeTint = isTop ? cell.topBiomeTinted() : (!isBottom && cell.sideBiomeTinted());
                        int faceArgb = isTop ? cell.topArgb() : cell.sideArgb();
                        int biomeIdx = 0;
                        if (biomeTint) {
                            biomeIdx = internColor(palette, paletteCount, faceArgb);
                            if (biomeIdx == paletteCount && paletteCount < 256) {
                                palette[paletteCount++] = faceArgb;
                            }
                        }
                        boolean floraSplat = isTop && cell.floraSplatted();
                        QuadData q = new QuadData(
                                x, y, z, 1, 1, dir,
                                ao, ao, ao, ao,
                                biomeTint, matId, false, biomeIdx, floraSplat);
                        if ((quadCount + 1) * 2 > quads.length) {
                            quads = Arrays.copyOf(quads, quads.length * 2);
                        }
                        quads[quadCount * 2] = q.packWord0();
                        quads[quadCount * 2 + 1] = q.packWord1();
                        quadCount++;
                    }
                }
            }
        }

        byte uniformLight = resolveSectionUniformLight(snapshot, skySum, skyWeight, blkSum, blkWeight, maxEmit);
        return new DownsampledSection(
                lodLevel,
                Arrays.copyOf(quads, quadCount * 2),
                quadCount,
                palette,
                paletteCount,
                maxEmit,
                volTexels,
                uniformLight,
                visibilityMask);
    }

    private static boolean isFaceOccluded(
            MacroCell[] grid, MacroCell self, int x, int y, int z, int dx, int dy, int dz,
            int activeDim, int cellDim, VoxelSectionSnapshot snapshot, BlockStateDescriptorTable descriptors) {
        int nx = x + dx;
        int ny = y + dy;
        int nz = z + dz;
        if (nx >= 0 && nx < activeDim && ny >= 0 && ny < activeDim && nz >= 0 && nz < activeDim) {
            MacroCell nb = grid[(ny << 8) | (nz << 4) | nx];
            return nb != null && nb.solid();
        }
        if (snapshot == null || descriptors == null) {
            return false;
        }
        return isHaloBoundaryOccluded(snapshot, descriptors, self.isFluid(), x, y, z, dx, dy, dz, cellDim);
    }

    private static boolean isHaloBoundaryOccluded(
            VoxelSectionSnapshot snapshot, BlockStateDescriptorTable descriptors,
            boolean selfIsFluid, int mx, int my, int mz, int dx, int dy, int dz, int cellDim) {
        int baseX = mx * cellDim;
        int baseY = my * cellDim;
        int baseZ = mz * cellDim;
        int x0 = dx > 0 ? 16 : (dx < 0 ? -1 : baseX);
        int x1 = dx != 0 ? x0 : baseX + cellDim - 1;
        int y0 = dy > 0 ? 16 : (dy < 0 ? -1 : baseY);
        int y1 = dy != 0 ? y0 : baseY + cellDim - 1;
        int z0 = dz > 0 ? 16 : (dz < 0 ? -1 : baseZ);
        int z1 = dz != 0 ? z0 : baseZ + cellDim - 1;

        for (int ly = y0; ly <= y1; ly++) {
            for (int lz = z0; lz <= z1; lz++) {
                for (int lx = x0; lx <= x1; lx++) {
                    int sid = snapshot.blockStateId(lx, ly, lz);
                    if (sid <= 0) {
                        return false;
                    }
                    int flags = descriptors.flags(sid);
                    boolean occludes = BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                            || (selfIsFluid && BlockStateFlagBit.FLUID.isSet(flags));
                    if (!occludes) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static int sampleExposedNeighborLight(
            VoxelSectionSnapshot snapshot, int mx, int my, int mz, int dx, int dy, int dz, int cellDim) {
        int half = cellDim >> 1;
        int sx = dx > 0 ? (mx + 1) * cellDim : (dx < 0 ? mx * cellDim - 1 : mx * cellDim + half);
        int sy = dy > 0 ? (my + 1) * cellDim : (dy < 0 ? my * cellDim - 1 : my * cellDim + half);
        int sz = dz > 0 ? (mz + 1) * cellDim : (dz < 0 ? mz * cellDim - 1 : mz * cellDim + half);
        int cx = Math.clamp(sx, -1, 16);
        int cy = Math.clamp(sy, -1, 16);
        int cz = Math.clamp(sz, -1, 16);
        return snapshot.packedLight(cx, cy, cz);
    }

    private static byte resolveSectionUniformLight(
            VoxelSectionSnapshot snapshot,
            long skySum, long skyWeight, long blkSum, long blkWeight, int maxEmit) {
        if (snapshot == null) {
            return (byte) (0xF0 | (maxEmit & 0xF));
        }
        int sky = skyWeight > 0L ? Math.clamp((int) Math.round((double) skySum / skyWeight), 1, 15) : 0;
        int blk = blkWeight > 0L ? Math.clamp((int) Math.round((double) blkSum / blkWeight), 0, 15) : 0;
        blk = Math.max(blk, maxEmit & 0xF);
        return (byte) ((sky << 4) | (blk & 0xF));
    }

    private static int internColor(int[] palette, int count, int argb) {
        for (int i = 0; i < count; i++) {
            if (palette[i] == argb) {
                return i;
            }
        }
        return count < palette.length ? count : (count - 1);
    }

    static int multiplyArgb(int baseArgb, int tintArgb) {
        int a = (baseArgb >>> 24) & 0xFF;
        int r = (((baseArgb >>> 16) & 0xFF) * ((tintArgb >>> 16) & 0xFF)) / 255;
        int g = (((baseArgb >>> 8) & 0xFF) * ((tintArgb >>> 8) & 0xFF)) / 255;
        int b = ((baseArgb & 0xFF) * (tintArgb & 0xFF)) / 255;
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    static int lerpArgb(int a, int b, float t) {
        float u = Math.clamp(t, 0.0f, 1.0f);
        float inv = 1.0f - u;
        int ar = (a >>> 16) & 0xFF, ag = (a >>> 8) & 0xFF, ab = a & 0xFF;
        int br = (b >>> 16) & 0xFF, bg = (b >>> 8) & 0xFF, bb = b & 0xFF;
        return packRgb(
                Math.round(ar * inv + br * u),
                Math.round(ag * inv + bg * u),
                Math.round(ab * inv + bb * u));
    }

    private static int packRgb(int r, int g, int b) {
        return 0xFF000000
                | (Math.clamp(r, 0, 255) << 16)
                | (Math.clamp(g, 0, 255) << 8)
                | Math.clamp(b, 0, 255);
    }
}
