package dev.voxelc.core.lod;

import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.QuadDirection;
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
 *       {@code A_bar >= tau(L)}, porosity AO {@code rho ∈ [0..3]}, and {@code LOD 4..5}
 *       canopy-to-terrain splat when sparse;</li>
 *   <li><b>Vertical continuity ({@code >= N/2})</b>: tree trunks, bamboo, pillars, and waterfalls
 *       survive whenever any vertical column holds {@code >= max(1, N / 2)} column voxels;</li>
 *   <li><b>Coverage-weighted {@code +Y} surface-flora &amp; thin-overlay top-splat</b>:
 *       {@code w = 1 - exp(-kappa * sum(h_k * c_k))} blends wheat/flowers/tall-grass/snow/carpets
 *       into the ground top face and sets {@link QuadData#FLAG_FLORA_SPLAT};</li>
 *   <li><b>Night-village radiance &amp; special proxies</b>: preserves {@code lightEmission >= 4}
 *       emitted light, {@code GLASS_SHELL}, {@code PORTAL_EMISSIVE}, and {@code >64m}
 *       {@code STATIC_BE_PROXY};</li>
 *   <li><b>Dual-layer grass-side biome composite</b>: blends grass-side biome overlay into
 *       horizontal side faces when {@link BlockStateFlagBit#GRASS_SIDE_OVERLAY} is set.</li>
 * </ol>
 */
public final class MacroVoxelDownsampler {

    /** Exponential top-splat optical extinction constant {@code kappa} for crops/flowers/tall-grass. */
    public static final float FLORA_SPLAT_KAPPA = 2.4f;

    /** Minimum block light emission preserved into far-field night village glow ({@code FR-5}). */
    public static final int NIGHT_VILLAGE_EMISSION_THRESHOLD = 4;

    private MacroVoxelDownsampler() {
    }

    /**
     * Optical summary of one downsampled {@code N×N×N} macro-voxel cell.
     *
     * @param solid              whether this macro-voxel emits opaque/proxy geometry
     * @param materialId         Stream 0 {@code MaterialTable} material ID
     * @param sideMaterialId     horizontal side-face material ID (dual-layer grass-side composite when distinct)
     * @param topArgb            packed {@code ARGB8} top-face color (includes flora/overlay/canopy top-splat)
     * @param sideArgb           packed {@code ARGB8} horizontal side-face color
     * @param floraSplatted      {@code true} when {@link QuadData#FLAG_FLORA_SPLAT} must be set on {@code +Y}
     * @param porosityAo         {@code 2}-bit Beer-Lambert canopy porosity AO in {@code [0..3]} ({@code 3} = full lit)
     * @param emittedLight       preserved night-village radiance in {@code [0..15]}
     * @param opacity            integrated optical opacity in {@code [0..1]} for {@code ClipmapVolume3D}
     * @param skyVis             integrated sky visibility in {@code [0..1]} for {@code ClipmapVolume3D}
     */
    public record MacroCell(
            boolean solid,
            int materialId,
            int sideMaterialId,
            int topArgb,
            int sideArgb,
            boolean floraSplatted,
            int porosityAo,
            int emittedLight,
            float opacity,
            float skyVis
    ) {
        public static final MacroCell EMPTY = new MacroCell(
                false, 0, 0, 0, 0, false, 3, 0, 0.0f, 1.0f);

        /** Packs this cell into a single {@code R8G8B8A8_UNORM} {@code ClipmapVolume3D} texel. */
        public int toVolume3DTexelRgba8() {
            if (!solid && opacity <= 0.01f && emittedLight == 0) {
                return 0;
            }
            int r = (topArgb >>> 16) & 0xFF;
            int g = (topArgb >>> 8) & 0xFF;
            int b = topArgb & 0xFF;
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

    /** Downsampled {@code 16×16×16} macro-section output ready for Arena V3 upload or `.vclod` cache. */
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
     * Evaluates optical survival and surface-flora / overlay / canopy splatting for a single
     * {@code cellDim × cellDim × cellDim} block volume ({@code cellDim = 1 << lodLevel}, indexed as
     * {@code (y * cellDim + z) * cellDim + x}).
     *
     * @param stateIds       dense {@code blockStateId} array of length {@code cellDim^3}
     * @param aboveStateIds  optional top-cap layer ({@code cellDim^2}, indexed {@code z * cellDim + x})
     *                       sitting immediately above the cell for {@code +Y} flora/overlay/canopy splat
     * @param cellDim        cell dimension {@code N = 1 << lodLevel} ({@code 2..32})
     * @param lodLevel       target Clipmap LOD ({@code 1..5})
     * @param descriptors    compiled {@link BlockStateDescriptorTable}
     * @param biomeTintArgb  representative biome tint color ({@code 0xFFRRGGBB}) for grass/foliage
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
        int slice = n * n;
        int vol = slice * n;
        if (stateIds.length < vol) {
            throw new IllegalArgumentException("stateIds length " + stateIds.length + " < " + vol);
        }

        int solidCount = 0;
        int fluidCount = 0;
        int canopyCount = 0;
        int glassCount = 0;
        int portalCount = 0;
        int staticBeCount = 0;
        int maxEmit = 0;

        double sigmaTotal = 0.0;
        int[] colVerticalCounts = new int[slice];
        int maxVerticalCol = 0;

        int dominantSolidMat = 0;
        int dominantSolidOverlayMat = 0;
        boolean dominantHasGrassSide = false;
        int dominantSolidArgb = 0xFF808080;

        int dominantCanopyMat = 0;
        int dominantCanopyArgb = 0xFF3A7D32;

        int dominantColMat = 0;
        int dominantColArgb = 0xFF6B5133;

        int dominantSpecialMat = 0;
        int dominantSpecialArgb = 0xFF99CCFF;

        double floraWeightedSum = 0.0;
        double floraR = 0.0;
        double floraG = 0.0;
        double floraB = 0.0;
        double floraColorW = 0.0;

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

                    int emit = descriptors.lightEmission(sid);
                    if (emit >= NIGHT_VILLAGE_EMISSION_THRESHOLD && emit > maxEmit) {
                        maxEmit = emit;
                    }

                    int matId = descriptors.lodProxyMaterialId(sid);
                    int argb = descriptors.proxyArgb(sid);
                    if (BlockStateFlagBit.BIOME_TINTED.isSet(flags)) {
                        argb = multiplyArgb(argb, biomeTintArgb);
                    }

                    if (BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags)) {
                        portalCount++;
                        maxEmit = Math.max(maxEmit, 11);
                        dominantSpecialMat = matId;
                        dominantSpecialArgb = argb;
                    } else if (BlockStateFlagBit.GLASS_SHELL.isSet(flags)) {
                        glassCount++;
                        if (dominantSpecialMat == 0) {
                            dominantSpecialMat = matId;
                            dominantSpecialArgb = argb;
                        }
                    } else if (BlockStateFlagBit.STATIC_BE_PROXY.isSet(flags) && lodLevel >= 2) {
                        staticBeCount++;
                        if (dominantSpecialMat == 0) {
                            dominantSpecialMat = matId;
                            dominantSpecialArgb = argb;
                        }
                    } else if (BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)) {
                        canopyCount++;
                        float alpha = Math.clamp(descriptors.opaqueRatio(sid), 0.15f, 0.99f);
                        sigmaTotal += -Math.log(1.0 - alpha);
                        dominantCanopyMat = matId;
                        dominantCanopyArgb = argb;
                    } else if (BlockStateFlagBit.VERTICAL_COLUMN.isSet(flags)) {
                        int colIdx = z * n + x;
                        int c = ++colVerticalCounts[colIdx];
                        if (c > maxVerticalCol) {
                            maxVerticalCol = c;
                        }
                        dominantColMat = matId;
                        dominantColArgb = argb;
                    } else if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags)
                            || BlockStateFlagBit.THIN_OVERLAY.isSet(flags)) {
                        float cov = Math.max(0.15f, descriptors.floraTopCoverage(sid));
                        float h = Math.max(0.12f, descriptors.floraAvgHeightBlocks(sid));
                        double term = h * cov;
                        floraWeightedSum += term;
                        floraR += ((argb >>> 16) & 0xFF) * term;
                        floraG += ((argb >>> 8) & 0xFF) * term;
                        floraB += (argb & 0xFF) * term;
                        floraColorW += term;
                    } else if (BlockStateFlagBit.FLUID.isSet(flags)) {
                        fluidCount++;
                        if (dominantSolidMat == 0) {
                            dominantSolidMat = matId;
                            dominantSolidArgb = argb;
                        }
                    } else if (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                            || descriptors.opaqueRatio(sid) >= 0.45f) {
                        solidCount++;
                        dominantSolidMat = matId;
                        dominantSolidArgb = argb;
                        if (BlockStateFlagBit.GRASS_SIDE_OVERLAY.isSet(flags)) {
                            dominantHasGrassSide = true;
                            dominantSolidOverlayMat = descriptors.overlayMaterialId(sid);
                        }
                    }
                }
            }
        }

        // Also sample optional immediately-above layer for wheat/flowers/snow/canopy sitting atop this cell.
        double aboveCanopySigma = 0.0;
        int aboveCanopyArgb = 0;
        if (aboveStateIds != null && aboveStateIds.length >= slice) {
            for (int i = 0; i < slice; i++) {
                int sid = aboveStateIds[i];
                if (sid <= 0) {
                    continue;
                }
                int flags = descriptors.flags(sid);
                int emit = descriptors.lightEmission(sid);
                if (emit >= NIGHT_VILLAGE_EMISSION_THRESHOLD && emit > maxEmit) {
                    maxEmit = emit;
                }
                int argb = descriptors.proxyArgb(sid);
                if (BlockStateFlagBit.BIOME_TINTED.isSet(flags)) {
                    argb = multiplyArgb(argb, biomeTintArgb);
                }
                if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags)
                        || BlockStateFlagBit.THIN_OVERLAY.isSet(flags)) {
                    float cov = Math.max(0.15f, descriptors.floraTopCoverage(sid));
                    float h = Math.max(0.12f, descriptors.floraAvgHeightBlocks(sid));
                    double term = h * cov;
                    floraWeightedSum += term;
                    floraR += ((argb >>> 16) & 0xFF) * term;
                    floraG += ((argb >>> 8) & 0xFF) * term;
                    floraB += (argb & 0xFF) * term;
                    floraColorW += term;
                } else if (lodLevel >= 4 && BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)) {
                    float alpha = Math.clamp(descriptors.opaqueRatio(sid), 0.15f, 0.99f);
                    aboveCanopySigma += -Math.log(1.0 - alpha);
                    aboveCanopyArgb = argb;
                }
            }
        }

        // 1. Solid / Fluid ground survival
        float solidFill = (float) (solidCount + fluidCount) / (float) vol;
        float canopySurvival = (float) (1.0 - Math.exp(-sigmaTotal / (double) slice));
        float tau = canopyThresholdForLod(lodLevel);
        int verticalMin = Math.max(1, n / 2);
        boolean verticalSurvives = maxVerticalCol >= verticalMin;
        boolean canopySurvives = canopyCount > 0 && canopySurvival >= tau;
        boolean portalOrGlassOrBeSurvives = portalCount > 0 || glassCount >= Math.max(1, slice / 2)
                || staticBeCount >= Math.max(1, vol / 4);

        if (solidFill >= 0.25f) {
            int topArgb = dominantSolidArgb;
            int sideArgb = dominantSolidArgb;
            int sideMat = dominantSolidMat;
            boolean splatted = false;

            // Dual-layer grass-side biome composite on horizontal side faces
            if (dominantHasGrassSide) {
                sideArgb = lerpArgb(dominantSolidArgb, multiplyArgb(0xFFFFFFFF, biomeTintArgb), 0.45f);
                if (dominantSolidOverlayMat > 0) {
                    sideMat = dominantSolidOverlayMat;
                }
            }

            // Coverage-weighted surface-flora & thin-overlay top-splat: w = 1 - exp(-kappa * sum(h_k * c_k) / slice)
            double normFlora = floraWeightedSum / (double) slice;
            if (normFlora > 1e-4 && floraColorW > 1e-6) {
                float w = (float) (1.0 - Math.exp(-FLORA_SPLAT_KAPPA * normFlora));
                int fArgb = packRgb(
                        (int) Math.round(floraR / floraColorW),
                        (int) Math.round(floraG / floraColorW),
                        (int) Math.round(floraB / floraColorW));
                topArgb = lerpArgb(topArgb, fArgb, Math.clamp(w, 0.0f, 0.95f));
                splatted = w >= 0.08f;
            }

            // LOD 4..5 sparse canopy-to-terrain splat (prevents bald hills when sparse canopies fall below tau)
            if (lodLevel >= 4 && aboveCanopySigma > 0.0 && aboveCanopyArgb != 0) {
                float canopyW = (float) (1.0 - Math.exp(-aboveCanopySigma / (double) slice));
                topArgb = lerpArgb(topArgb, aboveCanopyArgb, Math.clamp(canopyW * 0.85f, 0.0f, 0.90f));
                splatted = true;
            }

            float opacity = Math.clamp(solidFill * 1.25f, 0.5f, 1.0f);
            return new MacroCell(
                    true, dominantSolidMat, sideMat, topArgb, sideArgb,
                    splatted, 3, maxEmit, opacity, 1.0f - opacity * 0.8f);
        }

        // 2. Anisotropic Beer-Lambert canopy survival with porosity AO rho in [0..3]
        if (canopySurvives) {
            int porosityAo = Math.clamp(Math.round((1.0f - canopySurvival * 0.55f) * 3.0f), 1, 3);
            return new MacroCell(
                    true, dominantCanopyMat, dominantCanopyMat, dominantCanopyArgb, dominantCanopyArgb,
                    false, porosityAo, maxEmit, canopySurvival, 1.0f - canopySurvival * 0.7f);
        }

        // 3. Vertical continuity survival (>= N/2) for trunks, bamboo, pillars, waterfalls
        if (verticalSurvives) {
            float vOpacity = Math.clamp((float) maxVerticalCol / (float) n, 0.45f, 1.0f);
            return new MacroCell(
                    true, dominantColMat, dominantColMat, dominantColArgb, dominantColArgb,
                    false, 2, maxEmit, vOpacity, 1.0f - vOpacity * 0.5f);
        }

        // 4. Special optical proxies (portal, glass shell, >64m static BE)
        if (portalOrGlassOrBeSurvives) {
            float sOpacity = portalCount > 0 ? 0.95f : 0.60f;
            return new MacroCell(
                    true, dominantSpecialMat, dominantSpecialMat, dominantSpecialArgb, dominantSpecialArgb,
                    false, 3, maxEmit, sOpacity, 1.0f - sOpacity * 0.4f);
        }

        // Sub-threshold cell: still preserve night-village radiance for ClipmapVolume3D if lit
        if (maxEmit >= NIGHT_VILLAGE_EMISSION_THRESHOLD) {
            return new MacroCell(
                    false, 0, 0, 0xFFFFD88A, 0xFFFFD88A,
                    false, 3, maxEmit, 0.15f, 1.0f);
        }
        return MacroCell.EMPTY;
    }

    /**
     * Emits packed 8-byte {@link QuadData} Stream-0 quads (2 ints per quad) for a {@code 16×16×16}
     * grid of {@link MacroCell}s (indexed {@code (y * 16 + z) * 16 + x}), setting
     * {@link QuadData#FLAG_FLORA_SPLAT} on top ({@code +Y}) faces of flora-splatted cells and
     * packing the biome/proxy color palette cleanly.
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

        int[] dx = {1, -1, 0, 0, 0, 0};
        int[] dy = {0, 0, 1, -1, 0, 0};
        int[] dz = {0, 0, 0, 0, 1, -1};
        QuadDirection[] dirs = QuadDirection.values();

        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int idx = (y << 8) | (z << 4) | x;
                    MacroCell cell = cells16x16x16[idx];
                    if (cell == null) {
                        continue;
                    }
                    if (cell.emittedLight() > maxEmit) {
                        maxEmit = cell.emittedLight();
                    }
                    volTexels[idx] = cell.toVolume3DTexelRgba8();
                    if (!cell.solid()) {
                        continue;
                    }

                    int ao = cell.porosityAo() & 0x3;
                    for (int d = 0; d < 6; d++) {
                        int nx = x + dx[d];
                        int ny = y + dy[d];
                        int nz = z + dz[d];
                        boolean neighborSolid = false;
                        if ((nx | ny | nz) >= 0 && nx < 16 && ny < 16 && nz < 16) {
                            MacroCell nb = cells16x16x16[(ny << 8) | (nz << 4) | nx];
                            neighborSolid = nb != null && nb.solid();
                        }
                        if (neighborSolid) {
                            continue;
                        }
                        boolean isTop = dirs[d] == QuadDirection.UP;
                        int matId = isTop ? cell.materialId() : cell.sideMaterialId();
                        int faceArgb = isTop ? cell.topArgb() : cell.sideArgb();
                        int biomeIdx = internColor(palette, paletteCount, faceArgb);
                        if (biomeIdx == paletteCount && paletteCount < 256) {
                            palette[paletteCount++] = faceArgb;
                        }
                        boolean floraSplat = isTop && cell.floraSplatted();
                        QuadData q = new QuadData(
                                x, y, z, 1, 1, dirs[d],
                                ao, ao, ao, ao,
                                true, matId, false, biomeIdx, floraSplat);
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
