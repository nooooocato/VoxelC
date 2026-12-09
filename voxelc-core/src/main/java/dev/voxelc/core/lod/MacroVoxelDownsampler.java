package dev.voxelc.core.lod;

import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.streaming.VoxelSectionSnapshot;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import dev.voxelc.core.world.BlockStateFlagBit;
import java.util.Arrays;
import java.util.Objects;

/**
 * Optical non-bald Clipmap macro-voxel downsampler for {@code LOD 1..5} ({@code FR-5}).
 *
 * <p>Downsamples fine {@code N×N×N} block cells ({@code N = 1 << lod}, {@code lod ∈ [1..5]})
 * using {@link BlockStateDescriptorTable} flat SoA optical descriptors:
 * <ol>
 *   <li><b>Anisotropic Beer-Lambert canopy survival</b>: foliage accumulates
 *       {@code sigma_i = -ln(1 - min(alpha_i, 0.99))} with vertical/horizontal survival
 *       {@code A_bar >= tau(L)}, weighted-average canopy color, porosity AO {@code rho ∈ [1..3]},
 *       and {@code LOD 4..5} canopy-to-terrain splat when sparse;</li>
 *   <li><b>Vertical continuity ({@code >= N/2})</b>: tree trunks, bamboo, pillars, and waterfalls
 *       survive whenever any vertical column holds {@code >= max(1, N / 2)} column voxels, while
 *       blocks carrying both {@code FULL_OPAQUE_CUBE} and {@code VERTICAL_COLUMN} (e.g. horizontal
 *       logs) ALSO contribute to solid fill so horizontal roofs/floors never disappear;</li>
 *   <li><b>Coverage-weighted {@code +Y} surface-flora &amp; thin-overlay top-splat</b>:
 *       {@code w = 1 - exp(-kappa * sum(h_k * c_k))} blends wheat/flowers/tall-grass/snow/carpets
 *       into the ground top face and sets {@link QuadData#FLAG_FLORA_SPLAT};</li>
 *   <li><b>Night-village radiance &amp; special proxies</b>: preserves {@code lightEmission >= 4}
 *       emitted light, {@code GLASS_SHELL}, {@code PORTAL_EMISSIVE}, and {@code >64m}
 *       {@code STATIC_BE_PROXY};</li>
 *   <li><b>Shader-aligned material &amp; tint contract</b>: preserves base grass-side material ID
 *       for {@code blit_voxel.slang}'s dual-layer dirt+overlay compositing and sets
 *       {@code biomeTint = true} ONLY on biome-tinted or flora-splatted faces (preventing albedo
 *       double-multiplication on untinted stone/wood/dirt).</li>
 * </ol>
 */
public final class MacroVoxelDownsampler {

    /** Exponential top-splat optical extinction constant {@code kappa} for crops/flowers/tall-grass. */
    public static final float FLORA_SPLAT_KAPPA = 2.4f;

    /** Minimum block light emission preserved into far-field night village glow ({@code FR-5}). */
    public static final int NIGHT_VILLAGE_EMISSION_THRESHOLD = 4;

    private static final int[] DIR_DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DIR_DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DIR_DZ = {0, 0, 0, 0, 1, -1};

    private MacroVoxelDownsampler() {
    }

    /**
     * Optical summary of one downsampled {@code N×N×N} macro-voxel cell.
     *
     * @param solid             whether this macro-voxel emits opaque/proxy geometry
     * @param materialId        Stream 0 {@code MaterialTable} material ID
     * @param sideMaterialId    horizontal side-face material ID (retains base grass-side material for dual-layer tint)
     * @param topArgb           packed {@code ARGB8} top-face color (pure tint when {@code topBiomeTinted && !floraSplatted},
     *                          blended optical top albedo when {@code floraSplatted}, representative albedo for Volume3D)
     * @param sideArgb          packed {@code ARGB8} horizontal side-face color (pure tint when {@code sideBiomeTinted})
     * @param topBiomeTinted    whether the {@code +Y} face requires {@code QuadData.FLAG_BIOME_TINT}
     * @param sideBiomeTinted   whether horizontal side faces require {@code QuadData.FLAG_BIOME_TINT}
     * @param floraSplatted     {@code true} when {@link QuadData#FLAG_FLORA_SPLAT} must be set on {@code +Y}
     * @param porosityAo        {@code 2}-bit Beer-Lambert canopy porosity AO in {@code [0..3]} ({@code 3} = full lit)
     * @param emittedLight      preserved night-village radiance in {@code [0..15]}
     * @param opacity           integrated optical opacity in {@code [0..1]} for {@code ClipmapVolume3D}
     * @param skyVis            integrated sky visibility in {@code [0..1]} for {@code ClipmapVolume3D}
     * @param volumeAlbedoArgb  true optical RGB albedo for {@code ClipmapVolume3D} texel packing
     */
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
            int volumeAlbedoArgb
    ) {
        public static final MacroCell EMPTY = new MacroCell(
                false, 0, 0, 0xFFFFFFFF, 0xFFFFFFFF, false, false, false, 3, 0, 0.0f, 1.0f, 0);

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
            int[] volume3DTexels
    ) {
    }

    /** Beer-Lambert canopy survival threshold {@code tau(L)} for Clipmap ring {@code lod ∈ [1..5]}. */
    public static float canopyThresholdForLod(int lodLevel) {
        int l = Math.clamp(lodLevel, 1, 5);
        return 0.28f + 0.03f * (l - 1);
    }

    /**
     * Downsamples a complete {@code 18×18×18} {@link VoxelSectionSnapshot} into a single-section
     * Clipmap {@code LOD 1..4} {@link DownsampledSection} (emitting {@code (16 >> lod)^3}
     * macro-voxels whose coordinates match {@code quad_setup.slang}'s {@code 1 << lod} scaling
     * strictly within the {@code 16×16×16} section bounds; {@code LOD 5} requires multi-section
     * {@code 2×2×2} aggregation so single-section downsampling clamps at {@code LOD 4}).
     */
    public static DownsampledSection downsampleSectionSnapshot(
            VoxelSectionSnapshot snapshot,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int biomeTintArgb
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

        for (int my = 0; my < cellsPerAxis; my++) {
            int baseY = my * cellDim;
            int aboveY = Math.min(16, baseY + cellDim);
            for (int mz = 0; mz < cellsPerAxis; mz++) {
                int baseZ = mz * cellDim;
                for (int mx = 0; mx < cellsPerAxis; mx++) {
                    int baseX = mx * cellDim;
                    boolean anyNonAir = false;
                    for (int ly = 0; ly < cellDim; ly++) {
                        int yOff = ly * slice;
                        for (int lz = 0; lz < cellDim; lz++) {
                            int zOff = yOff + lz * cellDim;
                            for (int lx = 0; lx < cellDim; lx++) {
                                int sid = snapshot.blockStateId(baseX + lx, baseY + ly, baseZ + lz);
                                cellStates[zOff + lx] = sid;
                                if (sid > 0) {
                                    anyNonAir = true;
                                }
                            }
                        }
                    }
                    if (!anyNonAir) {
                        continue;
                    }
                    for (int lz = 0; lz < cellDim; lz++) {
                        int zOff = lz * cellDim;
                        for (int lx = 0; lx < cellDim; lx++) {
                            aboveStates[zOff + lx] = snapshot.blockStateId(baseX + lx, aboveY, baseZ + lz);
                        }
                    }
                    grid[(my << 8) | (mz << 4) | mx] =
                            downsampleCell(cellStates, aboveStates, cellDim, lod, descriptors, biomeTintArgb);
                }
            }
        }
        return emitMacroQuads(lod, grid);
    }

    /** Mutable accumulator keeping {@link #downsampleCell} flat and low-NPath. */
    private static final class CellAccum {
        final int n;
        final int slice;
        final int vol;
        final int[] colVerticalCounts;

        int solidCount;
        int fluidCount;
        int canopyCount;
        int glassCount;
        int portalCount;
        int staticBeCount;
        int maxEmit;
        int maxVerticalCol;

        double sigmaTotal;
        double canopyR, canopyG, canopyB;
        int dominantSolidMat;
        int dominantSolidCount;
        boolean dominantSolidBiomeTinted;
        boolean dominantHasGrassSide;
        double solidR, solidG, solidB;

        int dominantCanopyMat;
        int dominantColMat;
        double colR, colG, colB;
        int colVoxelCount;
        int dominantSpecialMat;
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
            int biomeTintArgb
    ) {
        Objects.requireNonNull(stateIds, "stateIds");
        Objects.requireNonNull(descriptors, "descriptors");
        int n = Math.max(1, cellDim);
        CellAccum acc = new CellAccum(n);
        if (stateIds.length < acc.vol) {
            throw new IllegalArgumentException("stateIds length " + stateIds.length + " < " + acc.vol);
        }

        accumulateInteriorVoxels(acc, stateIds, lodLevel, descriptors, biomeTintArgb);
        accumulateAboveLayer(acc, aboveStateIds, lodLevel, descriptors, biomeTintArgb);
        return resolveMacroCell(acc, lodLevel, biomeTintArgb);
    }

    private static void accumulateInteriorVoxels(
            CellAccum acc, int[] stateIds, int lodLevel,
            BlockStateDescriptorTable descriptors, int biomeTintArgb) {
        int n = acc.n;
        int slice = acc.slice;
        for (int y = 0; y < n; y++) {
            int yBase = y * slice;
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
                    classifyVoxel(acc, sid, flags, z * n + x, lodLevel, descriptors, biomeTintArgb);
                }
            }
        }
    }

    private static void classifyVoxel(
            CellAccum acc, int sid, int flags, int colIdx, int lodLevel,
            BlockStateDescriptorTable descriptors, int biomeTintArgb) {
        int emit = descriptors.lightEmission(sid);
        if (emit >= NIGHT_VILLAGE_EMISSION_THRESHOLD && emit > acc.maxEmit) {
            acc.maxEmit = emit;
        }
        int matId = descriptors.lodProxyMaterialId(sid);
        boolean biomeTinted = BlockStateFlagBit.BIOME_TINTED.isSet(flags);
        int rawArgb = descriptors.proxyArgb(sid);
        int shadedArgb = biomeTinted ? multiplyArgb(rawArgb, biomeTintArgb) : rawArgb;

        // Track vertical continuity independently so full-cube logs/pillars ALSO count toward solid fill (B3)!
        if (BlockStateFlagBit.VERTICAL_COLUMN.isSet(flags)) {
            int c = ++acc.colVerticalCounts[colIdx];
            if (c > acc.maxVerticalCol) {
                acc.maxVerticalCol = c;
            }
            acc.dominantColMat = matId;
            acc.colR += (shadedArgb >>> 16) & 0xFF;
            acc.colG += (shadedArgb >>> 8) & 0xFF;
            acc.colB += shadedArgb & 0xFF;
            acc.colVoxelCount++;
        }

        if (BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags)) {
            acc.portalCount++;
            acc.maxEmit = Math.max(acc.maxEmit, 11);
            acc.dominantSpecialMat = matId;
            acc.dominantSpecialArgb = shadedArgb;
        } else if (BlockStateFlagBit.GLASS_SHELL.isSet(flags)) {
            acc.glassCount++;
            if (acc.dominantSpecialMat == 0) {
                acc.dominantSpecialMat = matId;
                acc.dominantSpecialArgb = shadedArgb;
            }
        } else if (BlockStateFlagBit.STATIC_BE_PROXY.isSet(flags) && lodLevel >= 2) {
            acc.staticBeCount++;
            if (acc.dominantSpecialMat == 0) {
                acc.dominantSpecialMat = matId;
                acc.dominantSpecialArgb = shadedArgb;
            }
        } else if (BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)) {
            acc.canopyCount++;
            float alpha = Math.clamp(descriptors.opaqueRatio(sid), 0.15f, 0.99f);
            acc.sigmaTotal += -Math.log(1.0 - alpha);
            acc.dominantCanopyMat = matId;
            acc.canopyR += (shadedArgb >>> 16) & 0xFF;
            acc.canopyG += (shadedArgb >>> 8) & 0xFF;
            acc.canopyB += shadedArgb & 0xFF;
        } else if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags)
                || BlockStateFlagBit.THIN_OVERLAY.isSet(flags)) {
            acc.addFlora(shadedArgb, descriptors.floraTopCoverage(sid), descriptors.floraAvgHeightBlocks(sid));
        } else if (BlockStateFlagBit.FLUID.isSet(flags)) {
            acc.fluidCount++;
            if (acc.dominantSolidMat == 0) {
                acc.dominantSolidMat = matId;
                acc.dominantSolidBiomeTinted = biomeTinted;
            }
            acc.solidR += (shadedArgb >>> 16) & 0xFF;
            acc.solidG += (shadedArgb >>> 8) & 0xFF;
            acc.solidB += shadedArgb & 0xFF;
        } else if (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                || descriptors.opaqueRatio(sid) >= 0.45f) {
            acc.solidCount++;
            if (acc.dominantSolidMat == 0 || BlockStateFlagBit.GRASS_SIDE_OVERLAY.isSet(flags)
                    || acc.solidCount > acc.dominantSolidCount) {
                acc.dominantSolidMat = matId;
                acc.dominantSolidCount = acc.solidCount;
                acc.dominantSolidBiomeTinted = biomeTinted;
            }
            if (BlockStateFlagBit.GRASS_SIDE_OVERLAY.isSet(flags)) {
                acc.dominantHasGrassSide = true;
            }
            acc.solidR += (shadedArgb >>> 16) & 0xFF;
            acc.solidG += (shadedArgb >>> 8) & 0xFF;
            acc.solidB += shadedArgb & 0xFF;
        }
    }

    private static void accumulateAboveLayer(
            CellAccum acc, int[] aboveStateIds, int lodLevel,
            BlockStateDescriptorTable descriptors, int biomeTintArgb) {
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
            if (BlockStateFlagBit.BIOME_TINTED.isSet(flags)) {
                argb = multiplyArgb(argb, biomeTintArgb);
            }
            if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags)
                    || BlockStateFlagBit.THIN_OVERLAY.isSet(flags)) {
                acc.addFlora(argb, descriptors.floraTopCoverage(sid), descriptors.floraAvgHeightBlocks(sid));
            } else if (lodLevel >= 4 && BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)) {
                float alpha = Math.clamp(descriptors.opaqueRatio(sid), 0.15f, 0.99f);
                acc.aboveCanopySigma += -Math.log(1.0 - alpha);
                acc.aboveCanopyR += (argb >>> 16) & 0xFF;
                acc.aboveCanopyG += (argb >>> 8) & 0xFF;
                acc.aboveCanopyB += argb & 0xFF;
                acc.aboveCanopyCount++;
            }
        }
    }

    private static MacroCell resolveMacroCell(CellAccum acc, int lodLevel, int biomeTintArgb) {
        int solidTotal = acc.solidCount + acc.fluidCount;
        float solidFill = (float) solidTotal / (float) acc.vol;
        float canopySurvival = (float) (1.0 - Math.exp(-acc.sigmaTotal / (double) acc.slice));
        float tau = canopyThresholdForLod(lodLevel);
        int verticalMin = Math.max(1, acc.n / 2);

        if (solidFill >= 0.25f) {
            return buildSolidMacroCell(acc, solidTotal, solidFill, lodLevel, biomeTintArgb);
        }
        if (acc.canopyCount > 0 && canopySurvival >= tau) {
            int avgCanopyArgb = packRgb(
                    (int) Math.round(acc.canopyR / acc.canopyCount),
                    (int) Math.round(acc.canopyG / acc.canopyCount),
                    (int) Math.round(acc.canopyB / acc.canopyCount));
            int porosityAo = Math.clamp(Math.round((1.0f - canopySurvival * 0.55f) * 3.0f), 1, 3);
            return new MacroCell(
                    true, acc.dominantCanopyMat, acc.dominantCanopyMat,
                    biomeTintArgb, biomeTintArgb, true, true, false,
                    porosityAo, acc.maxEmit, canopySurvival, 1.0f - canopySurvival * 0.7f, avgCanopyArgb);
        }
        if (acc.maxVerticalCol >= verticalMin && acc.colVoxelCount > 0) {
            int avgColArgb = packRgb(
                    (int) Math.round(acc.colR / acc.colVoxelCount),
                    (int) Math.round(acc.colG / acc.colVoxelCount),
                    (int) Math.round(acc.colB / acc.colVoxelCount));
            float vOpacity = Math.clamp((float) acc.maxVerticalCol / (float) acc.n, 0.45f, 1.0f);
            return new MacroCell(
                    true, acc.dominantColMat, acc.dominantColMat,
                    0xFFFFFFFF, 0xFFFFFFFF, false, false, false,
                    2, acc.maxEmit, vOpacity, 1.0f - vOpacity * 0.5f, avgColArgb);
        }
        boolean specialSurvives = acc.portalCount > 0
                || acc.glassCount >= Math.max(1, acc.slice / 2)
                || acc.staticBeCount >= Math.max(1, acc.vol / 4);
        if (specialSurvives) {
            float sOpacity = acc.portalCount > 0 ? 0.95f : 0.60f;
            return new MacroCell(
                    true, acc.dominantSpecialMat, acc.dominantSpecialMat,
                    0xFFFFFFFF, 0xFFFFFFFF, false, false, false,
                    3, acc.maxEmit, sOpacity, 1.0f - sOpacity * 0.4f, acc.dominantSpecialArgb);
        }
        if (acc.maxEmit >= NIGHT_VILLAGE_EMISSION_THRESHOLD) {
            return new MacroCell(
                    false, 0, 0, 0xFFFFFFFF, 0xFFFFFFFF, false, false, false,
                    3, acc.maxEmit, 0.15f, 1.0f, 0xFFFFD88A);
        }
        return MacroCell.EMPTY;
    }

    private static MacroCell buildSolidMacroCell(
            CellAccum acc, int solidTotal, float solidFill, int lodLevel, int biomeTintArgb) {
        int avgSolidArgb = packRgb(
                (int) Math.round(acc.solidR / solidTotal),
                (int) Math.round(acc.solidG / solidTotal),
                (int) Math.round(acc.solidB / solidTotal));
        int volumeAlbedo = avgSolidArgb;

        // Shader-aligned tint contract (B3): non-tinted faces keep white (biomeTint=false),
        // biome-tinted / grass-side faces carry pure biomeTintArgb (never double-multiplied albedo!).
        boolean topTinted = acc.dominantSolidBiomeTinted || acc.dominantHasGrassSide;
        boolean sideTinted = acc.dominantSolidBiomeTinted || acc.dominantHasGrassSide;
        int topColor = topTinted ? biomeTintArgb : 0xFFFFFFFF;
        int sideColor = sideTinted ? biomeTintArgb : 0xFFFFFFFF;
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
                topTinted = true; // blit_voxel.slang reads biomeRgba as flora-splat target color when FLAG_FLORA_SPLAT is set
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

        // Retain dominantSolidMat on side faces so blit_voxel.slang's TINT_GRASS_SIDE composites dirt + overlay cleanly!
        float opacity = Math.clamp(solidFill * 1.25f, 0.5f, 1.0f);
        return new MacroCell(
                true, acc.dominantSolidMat, acc.dominantSolidMat,
                topColor, sideColor, topTinted, sideTinted, splatted,
                3, acc.maxEmit, opacity, 1.0f - opacity * 0.8f, volumeAlbedo);
    }

    /**
     * Emits packed 8-byte {@link QuadData} Stream-0 quads (2 ints per quad) for a {@code 16×16×16}
     * grid of {@link MacroCell}s, honoring {@code topBiomeTinted}/{@code sideBiomeTinted} and
     * setting {@link QuadData#FLAG_FLORA_SPLAT} strictly on {@code +Y} flora-splatted faces.
     */
    public static DownsampledSection emitMacroQuads(int lodLevel, MacroCell[] cells16x16x16) {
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

        // Emit faces grouped by canonical QuadDirection (0..5) so Stream0LayoutHints dirEnds works identically to GreedyMesher.
        for (int d = 0; d < 6; d++) {
            QuadDirection dir = dirs[d];
            boolean isTop = dir == QuadDirection.UP;
            boolean isBottom = dir == QuadDirection.DOWN;
            int dx = DIR_DX[d];
            int dy = DIR_DY[d];
            int dz = DIR_DZ[d];
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        MacroCell cell = cells16x16x16[(y << 8) | (z << 4) | x];
                        if (cell == null || !cell.solid()
                                || isNeighborSolid(cells16x16x16, x + dx, y + dy, z + dz)) {
                            continue;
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
        return new DownsampledSection(
                lodLevel,
                Arrays.copyOf(quads, quadCount * 2),
                quadCount,
                palette,
                paletteCount,
                maxEmit,
                volTexels);
    }

    private static boolean isNeighborSolid(MacroCell[] grid, int nx, int ny, int nz) {
        if ((nx | ny | nz) < 0 || nx >= 16 || ny >= 16 || nz >= 16) {
            return false;
        }
        MacroCell nb = grid[(ny << 8) | (nz << 4) | nx];
        return nb != null && nb.solid();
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
