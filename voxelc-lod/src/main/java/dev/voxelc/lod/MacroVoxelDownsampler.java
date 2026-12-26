package dev.voxelc.lod;

import dev.voxelc.schema.streaming.VoxelSectionView;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Optical Clipmap macro-voxel downsampler facade for {@code LOD 1..3} ({@code FR-5}).
 *
 * <p>Delegates per-cell optical aggregation to {@link MacroCellAggregator} and canonical
 * 6-direction greedy Stream-0 / {@code LOD 1} Stream-1 translucent meshing to {@link
 * MacroSectionMesher}.
 */
public final class MacroVoxelDownsampler {

    /**
     * Exponential top-splat optical extinction constant {@code kappa} for crops/flowers/tall-grass
     * (Revised K4).
     */
    public static final float FLORA_SPLAT_KAPPA = 1.45f;

    /** Minimum block light emission preserved into near-field night village glow. */
    public static final int NIGHT_VILLAGE_EMISSION_THRESHOLD = 4;

    /**
     * Minimum block-light halo / cave-glow emission preserved across {@code LOD 1..4} ({@code
     * GOAL-5}).
     */
    public static final int NIGHT_HALO_EMISSION_THRESHOLD = 3;

    /**
     * Minimum block light emission propagated via pure {@code MAX} across {@code LOD 1..4} rollup
     * ({@code FR-2}).
     */
    public static final int NIGHT_EMISSIVE_MAX_THRESHOLD = 8;

    /** Default Overworld ocean blue fallback tint when callers omit an explicit water tint. */
    public static final int DEFAULT_WATER_TINT_ARGB = 0xFF3F76E4;

    private MacroVoxelDownsampler() {}

    /**
     * Optional atlas UV lookup {@code [u0, v0, u1, v1]} for {@code LOD 1} Stream-1 translucent
     * sheets.
     */
    @FunctionalInterface
    public interface MaterialUvLookup {
        boolean resolveAtlasUv(int materialId, float[] outUvMinMax4);
    }

    /** Optical and geometric summary of one downsampled {@code N×N×N} macro-voxel cell. */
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
            boolean isFluid,
            boolean isTranslucentFluid,
            int topDrop4,
            boolean isGlass) {
        public static final MacroCell EMPTY =
                new MacroCell(
                        false,
                        0,
                        0,
                        0xFFFFFFFF,
                        0xFFFFFFFF,
                        false,
                        false,
                        false,
                        3,
                        0,
                        0.0f,
                        1.0f,
                        0,
                        false,
                        false,
                        0,
                        false);
    }

    /** Section-local sky-unobstructed beacon emitter detected during {@code LOD 1} downsampling. */
    public record LocalBeacon(int localX, int localY, int localZ, int rgb) {}

    /** Downsampled macro-section output ready for Arena V3 upload or {@code .vclod} cache. */
    public record DownsampledSection(
            int lodLevel,
            int[] packedVoxelQuads,
            int quadCount,
            int[] biomePalette,
            int biomePaletteCount,
            int maxEmittedLight,
            byte uniformLight,
            short visibilityMask,
            Stream1QuadList generalQuads,
            int[] macroCards16,
            byte[] volumetricSidecar,
            List<LocalBeacon> localBeacons) {
        private static final byte[] EMPTY_BYTES = new byte[0];

        public DownsampledSection {
            generalQuads = generalQuads != null ? generalQuads : Stream1QuadList.EMPTY;
            macroCards16 = macroCards16 != null ? macroCards16 : new int[0];
            volumetricSidecar = volumetricSidecar != null ? volumetricSidecar : EMPTY_BYTES;
            localBeacons = localBeacons != null ? List.copyOf(localBeacons) : List.of();
        }

        /**
         * Resolves section-local beacons into world-space {@link VclodV5Codec.PageBeacon} records.
         */
        public List<VclodV5Codec.PageBeacon> beaconsForSection(
                int sectionX, int sectionY, int sectionZ) {
            if (localBeacons.isEmpty()) {
                return List.of();
            }
            ArrayList<VclodV5Codec.PageBeacon> out = new ArrayList<>(localBeacons.size());
            int baseX = sectionX << 4;
            int baseY = sectionY << 4;
            int baseZ = sectionZ << 4;
            for (LocalBeacon lb : localBeacons) {
                out.add(
                        new VclodV5Codec.PageBeacon(
                                baseX + lb.localX(),
                                baseY + lb.localY(),
                                baseZ + lb.localZ(),
                                lb.rgb()));
            }
            return List.copyOf(out);
        }
    }

    /** Paired {@code LOD 1} live section and L1d-folded Stream-0 {@code LOD 2} archive section. */
    public record Lod1WithLod2Fold(DownsampledSection lod1, DownsampledSection lod2) {}

    /**
     * Monotonic Beer-Lambert canopy survival threshold {@code tau(L)} for Clipmap ring {@code lod ∈
     * [1..3]} satisfying {@code 1 - tau(k) <= (1 - tau(k-1))^2} so surviving canopies at {@code LOD
     * k} always survive at {@code LOD k-1}.
     */
    public static float canopyThresholdForLod(int lodLevel) {
        return switch (Math.clamp(lodLevel, 1, 4)) {
            case 1 -> 0.22f;
            case 2 -> 0.18f;
            case 3 -> 0.14f;
            default -> 0.10f;
        };
    }

    /**
     * Convenience overload sharing {@code biomeTintArgb} for grass/foliage and default water tint.
     */
    public static DownsampledSection downsampleSectionSnapshot(
            VoxelSectionView snapshot,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int biomeTintArgb) {
        return downsampleSectionSnapshot(
                snapshot,
                lodLevel,
                descriptors,
                biomeTintArgb,
                biomeTintArgb,
                DEFAULT_WATER_TINT_ARGB,
                null);
    }

    /**
     * Downsamples a {@code 18×18×18} {@link VoxelSectionSnapshot} into Clipmap {@code LOD 1..3}.
     */
    public static DownsampledSection downsampleSectionSnapshot(
            VoxelSectionView snapshot,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb) {
        return downsampleSectionSnapshot(
                snapshot,
                lodLevel,
                descriptors,
                grassTintArgb,
                foliageTintArgb,
                waterTintArgb,
                null);
    }

    /**
     * Downsamples a {@code 18×18×18} {@link VoxelSectionSnapshot} into Clipmap {@code LOD 1..4}
     * with atlas UV lookup.
     */
    public static DownsampledSection downsampleSectionSnapshot(
            VoxelSectionView snapshot,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            MaterialUvLookup uvLookup) {
        return downsampleSectionSnapshot(
                snapshot,
                lodLevel,
                descriptors,
                grassTintArgb,
                foliageTintArgb,
                waterTintArgb,
                uvLookup,
                null,
                0);
    }

    /**
     * Downsamples a {@code 18×18×18} {@link VoxelSectionView} into Clipmap {@code LOD 1..4} using
     * an optional {@code 2.5 KB} bottom-up {@link SubmergedColumnCarrier} for cross-section
     * kelp/seabed optics.
     */
    public static DownsampledSection downsampleSectionSnapshot(
            VoxelSectionView snapshot,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            MaterialUvLookup uvLookup,
            SubmergedColumnCarrier submergedCarrier,
            int sectionY) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(descriptors, "descriptors");
        int lod = Math.clamp(lodLevel, 1, 4);
        MacroCellAggregator.MacroCellGridSoa grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snapshot,
                        lod,
                        descriptors,
                        grassTintArgb,
                        foliageTintArgb,
                        waterTintArgb,
                        submergedCarrier,
                        sectionY);
        return MacroSectionMesher.emitMacroSectionSoa(
                lod, grid, snapshot, descriptors, uvLookup, grassTintArgb, foliageTintArgb);
    }

    /**
     * Downsamples canonical {@code LOD 1} strictly for {@code .vclod} archival (retaining exact
     * Stream-0 quads and {@link MacroCard16} proxies without expanding wasted Stream-1 {@code
     * GeneralQuad} objects).
     */
    public static DownsampledSection downsampleLod1ForArchive(
            VoxelSectionView snapshot,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb) {
        return downsampleLod1ForArchive(
                snapshot, descriptors, grassTintArgb, foliageTintArgb, waterTintArgb, null, 0);
    }

    /**
     * Downsamples canonical {@code LOD 1} strictly for {@code .vclod} archival using an optional
     * {@link SubmergedColumnCarrier} bottom-up column optical state without expanding Stream-1
     * quads.
     */
    public static DownsampledSection downsampleLod1ForArchive(
            VoxelSectionView snapshot,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            SubmergedColumnCarrier submergedCarrier,
            int sectionY) {
        return downsampleLod1ForArchive(
                snapshot,
                descriptors,
                grassTintArgb,
                foliageTintArgb,
                waterTintArgb,
                submergedCarrier,
                sectionY,
                false);
    }

    /**
     * Downsamples canonical {@code LOD 1} strictly for {@code .vclod} archival, optionally emitting
     * a {@code 16^3} ({@code 1 m}) grid when thin-shell detection qualifies ({@code Track U3.1
     * FR-3.2}).
     */
    public static DownsampledSection downsampleLod1ForArchive(
            VoxelSectionView snapshot,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            SubmergedColumnCarrier submergedCarrier,
            int sectionY,
            boolean fine1m) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(descriptors, "descriptors");
        MacroCellAggregator.MacroCellGridSoa lod1Grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snapshot,
                        1,
                        descriptors,
                        grassTintArgb,
                        foliageTintArgb,
                        waterTintArgb,
                        submergedCarrier,
                        sectionY,
                        fine1m);
        return MacroSectionMesher.emitMacroSectionSoa(
                1, lod1Grid, snapshot, descriptors, null, grassTintArgb, foliageTintArgb, false);
    }

    /**
     * Downsamples {@code LOD 1 (8^3)} and optionally {@code LOD 2 (4^3)} using the single unified
     * {@link MacroCellAggregator#buildGridSoaIntoScratch} builder for strict consistency.
     */
    public static Lod1WithLod2Fold downsampleLod1WithLod2Fold(
            VoxelSectionView snapshot,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            MaterialUvLookup uvLookup,
            boolean alsoBuildLod2) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(descriptors, "descriptors");
        MacroCellAggregator.MacroCellGridSoa lod1Grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snapshot, 1, descriptors, grassTintArgb, foliageTintArgb, waterTintArgb);
        DownsampledSection lod1 =
                MacroSectionMesher.emitMacroSectionSoa(
                        1,
                        lod1Grid,
                        snapshot,
                        descriptors,
                        uvLookup,
                        grassTintArgb,
                        foliageTintArgb);
        DownsampledSection lod2 = null;
        if (alsoBuildLod2) {
            MacroCellAggregator.MacroCellGridSoa lod2Grid =
                    MacroCellAggregator.buildGridSoaIntoScratch(
                            snapshot,
                            2,
                            descriptors,
                            grassTintArgb,
                            foliageTintArgb,
                            waterTintArgb);
            lod2 =
                    MacroSectionMesher.emitMacroSectionSoa(
                            2,
                            lod2Grid,
                            snapshot,
                            descriptors,
                            uvLookup,
                            grassTintArgb,
                            foliageTintArgb);
        }
        return new Lod1WithLod2Fold(lod1, lod2);
    }

    /**
     * Convenience overload sharing {@code biomeTintArgb} for grass/foliage and default water tint.
     */
    public static MacroCell downsampleCell(
            int[] stateIds,
            int[] aboveStateIds,
            int cellDim,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int biomeTintArgb) {
        return MacroCellAggregator.downsampleCell(
                stateIds,
                aboveStateIds,
                cellDim,
                lodLevel,
                descriptors,
                biomeTintArgb,
                biomeTintArgb,
                DEFAULT_WATER_TINT_ARGB);
    }

    /**
     * Evaluates optical survival, {@code topDrop4}, and flora splatting for one {@code N×N×N} block
     * volume.
     */
    public static MacroCell downsampleCell(
            int[] stateIds,
            int[] aboveStateIds,
            int cellDim,
            int lodLevel,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb) {
        return MacroCellAggregator.downsampleCell(
                stateIds,
                aboveStateIds,
                cellDim,
                lodLevel,
                descriptors,
                grassTintArgb,
                foliageTintArgb,
                waterTintArgb);
    }

    /**
     * Emits greedy Stream-0 {@link QuadData} quads for a {@code 16×16×16} macro-cell grid (unit
     * tests).
     */
    public static DownsampledSection emitMacroQuads(int lodLevel, MacroCell[] cells16x16x16) {
        return MacroSectionMesher.emitMacroQuads(lodLevel, cells16x16x16);
    }

    /**
     * Authoritative fluid-winner surface elevation tie-break predicate used across {@code L1 -> L4}
     * pyramid rollups: fluid wins whenever exposed surface fluid sits at or above solid terrain
     * (preventing submerged riverbed solids from dragging water surfaces down across LOD
     * transitions).
     */
    public static boolean shouldFluidWinSurface(
            boolean hasFluid,
            int fluidMaxTopY16,
            int solidMaxTopY16,
            int exposedFluidChildren,
            int fluidChildren,
            int nonFluidSolidChildren) {
        return shouldFluidWinSurface(
                hasFluid,
                fluidMaxTopY16,
                solidMaxTopY16,
                exposedFluidChildren,
                fluidChildren,
                nonFluidSolidChildren,
                0);
    }

    /**
     * Authoritative fluid-winner predicate across {@code L1 -> L4} pyramid rollups: preserves both
     * exposed surface water over submerged beds and exterior air-facing waterfalls/cascades hugging
     * cliffs.
     */
    public static boolean shouldFluidWinSurface(
            boolean hasFluid,
            int fluidMaxTopY16,
            int solidMaxTopY16,
            int exposedFluidChildren,
            int fluidChildren,
            int nonFluidSolidChildren,
            int sideExposedFluidChildren) {
        if (!hasFluid) {
            return false;
        }
        boolean surfaceTieBreak =
                fluidMaxTopY16 >= solidMaxTopY16
                        && (exposedFluidChildren > 0 || fluidChildren >= nonFluidSolidChildren);
        boolean exteriorWaterfall =
                sideExposedFluidChildren >= 2
                        || (sideExposedFluidChildren > 0 && exposedFluidChildren > 0);
        return surfaceTieBreak || exteriorWaterfall;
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
        return MacroCellAggregator.packRgb(
                Math.round(((a >>> 16) & 0xFF) * inv + ((b >>> 16) & 0xFF) * u),
                Math.round(((a >>> 8) & 0xFF) * inv + ((b >>> 8) & 0xFF) * u),
                Math.round((a & 0xFF) * inv + (b & 0xFF) * u));
    }
}
