package dev.voxelc.core.lod;

import dev.voxelc.core.streaming.VoxelSectionSnapshot;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import java.util.Objects;

/**
 * Optical Clipmap macro-voxel downsampler facade for {@code LOD 1..3} ({@code FR-5}).
 *
 * <p>Delegates per-cell optical aggregation to {@link MacroCellAggregator} and canonical 6-direction
 * greedy Stream-0 / {@code LOD 1} Stream-1 translucent meshing to {@link MacroSectionMesher}.
 */
public final class MacroVoxelDownsampler {

    /** Exponential top-splat optical extinction constant {@code kappa} for crops/flowers/tall-grass. */
    public static final float FLORA_SPLAT_KAPPA = 2.4f;

    /** Minimum block light emission preserved into far-field night village glow ({@code FR-5}). */
    public static final int NIGHT_VILLAGE_EMISSION_THRESHOLD = 4;

    /** Default Overworld ocean blue fallback tint when callers omit an explicit water tint. */
    public static final int DEFAULT_WATER_TINT_ARGB = 0xFF3F76E4;

    private MacroVoxelDownsampler() {
    }

    /** Optional atlas UV lookup {@code [u0, v0, u1, v1]} for {@code LOD 1} Stream-1 translucent sheets. */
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
            boolean isGlass
    ) {
        /** Backward-compatible constructor defaulting {@code isFluid = false, topDrop4 = 0, isGlass = false}. */
        public MacroCell(
                boolean solid, int materialId, int sideMaterialId,
                int topArgb, int sideArgb,
                boolean topBiomeTinted, boolean sideBiomeTinted, boolean floraSplatted,
                int porosityAo, int emittedLight, float opacity, float skyVis, int volumeAlbedoArgb) {
            this(solid, materialId, sideMaterialId, topArgb, sideArgb,
                    topBiomeTinted, sideBiomeTinted, floraSplatted,
                    porosityAo, emittedLight, opacity, skyVis, volumeAlbedoArgb, false, false, 0, false);
        }

        /** Backward-compatible constructor defaulting {@code isTranslucentFluid = isFluid, topDrop4 = 0, isGlass = false}. */
        public MacroCell(
                boolean solid, int materialId, int sideMaterialId,
                int topArgb, int sideArgb,
                boolean topBiomeTinted, boolean sideBiomeTinted, boolean floraSplatted,
                int porosityAo, int emittedLight, float opacity, float skyVis, int volumeAlbedoArgb,
                boolean isFluid) {
            this(solid, materialId, sideMaterialId, topArgb, sideArgb,
                    topBiomeTinted, sideBiomeTinted, floraSplatted,
                    porosityAo, emittedLight, opacity, skyVis, volumeAlbedoArgb, isFluid, isFluid, 0, false);
        }

        /** Backward-compatible constructor defaulting {@code isTranslucentFluid = isFluid}. */
        public MacroCell(
                boolean solid, int materialId, int sideMaterialId,
                int topArgb, int sideArgb,
                boolean topBiomeTinted, boolean sideBiomeTinted, boolean floraSplatted,
                int porosityAo, int emittedLight, float opacity, float skyVis, int volumeAlbedoArgb,
                boolean isFluid, int topDrop4, boolean isGlass) {
            this(solid, materialId, sideMaterialId, topArgb, sideArgb,
                    topBiomeTinted, sideBiomeTinted, floraSplatted,
                    porosityAo, emittedLight, opacity, skyVis, volumeAlbedoArgb, isFluid, isFluid, topDrop4, isGlass);
        }

        public static final MacroCell EMPTY = new MacroCell(
                false, 0, 0, 0xFFFFFFFF, 0xFFFFFFFF, false, false, false, 3, 0, 0.0f, 1.0f, 0, false, false, 0, false);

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
            short visibilityMask,
            Stream1QuadList generalQuads
    ) {
        public DownsampledSection {
            generalQuads = generalQuads != null ? generalQuads : Stream1QuadList.EMPTY;
        }

        /** Backward-compatible constructor defaulting daylight uniform light, {@code ALL_VISIBLE}, and no Stream-1 quads. */
        public DownsampledSection(
                int lodLevel, int[] packedVoxelQuads, int quadCount,
                int[] biomePalette, int biomePaletteCount, int maxEmittedLight, int[] volume3DTexels) {
            this(lodLevel, packedVoxelQuads, quadCount, biomePalette, biomePaletteCount,
                    maxEmittedLight, volume3DTexels,
                    (byte) (0xF0 | (maxEmittedLight & 0xF)), SectionVisibilityBuilder.ALL_VISIBLE, Stream1QuadList.EMPTY);
        }

        /** Backward-compatible constructor defaulting empty {@code generalQuads}. */
        public DownsampledSection(
                int lodLevel, int[] packedVoxelQuads, int quadCount,
                int[] biomePalette, int biomePaletteCount, int maxEmittedLight, int[] volume3DTexels,
                byte uniformLight, short visibilityMask) {
            this(lodLevel, packedVoxelQuads, quadCount, biomePalette, biomePaletteCount,
                    maxEmittedLight, volume3DTexels, uniformLight, visibilityMask, Stream1QuadList.EMPTY);
        }
    }

    /** Beer-Lambert canopy survival threshold {@code tau(L)} for Clipmap ring {@code lod ∈ [1..3]}. */
    public static float canopyThresholdForLod(int lodLevel) {
        int l = Math.clamp(lodLevel, 1, 3);
        return 0.28f + 0.03f * (l - 1);
    }

    /** Convenience overload sharing {@code biomeTintArgb} for grass/foliage and default water tint. */
    public static DownsampledSection downsampleSectionSnapshot(
            VoxelSectionSnapshot snapshot, int lodLevel, BlockStateDescriptorTable descriptors, int biomeTintArgb) {
        return downsampleSectionSnapshot(
                snapshot, lodLevel, descriptors, biomeTintArgb, biomeTintArgb, DEFAULT_WATER_TINT_ARGB, null);
    }

    /** Downsamples a {@code 18×18×18} {@link VoxelSectionSnapshot} into Clipmap {@code LOD 1..3}. */
    public static DownsampledSection downsampleSectionSnapshot(
            VoxelSectionSnapshot snapshot, int lodLevel, BlockStateDescriptorTable descriptors,
            int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        return downsampleSectionSnapshot(
                snapshot, lodLevel, descriptors, grassTintArgb, foliageTintArgb, waterTintArgb, null);
    }

    /** Downsamples a {@code 18×18×18} {@link VoxelSectionSnapshot} into Clipmap {@code LOD 1..3} with atlas UV lookup. */
    public static DownsampledSection downsampleSectionSnapshot(
            VoxelSectionSnapshot snapshot, int lodLevel, BlockStateDescriptorTable descriptors,
            int grassTintArgb, int foliageTintArgb, int waterTintArgb, MaterialUvLookup uvLookup) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(descriptors, "descriptors");
        int lod = Math.clamp(lodLevel, 1, 3);
        MacroCellAggregator.GridBuildResult built = MacroCellAggregator.buildGrid(
                snapshot, lod, descriptors, grassTintArgb, foliageTintArgb, waterTintArgb);
        return MacroSectionMesher.emitMacroSection(
                lod, built.grid(), built.cellsPerAxis(), built.cellDim(),
                snapshot, descriptors, uvLookup, built.visibilityMask());
    }

    /** Convenience overload sharing {@code biomeTintArgb} for grass/foliage and default water tint. */
    public static MacroCell downsampleCell(
            int[] stateIds, int[] aboveStateIds, int cellDim, int lodLevel,
            BlockStateDescriptorTable descriptors, int biomeTintArgb) {
        return MacroCellAggregator.downsampleCell(
                stateIds, aboveStateIds, cellDim, lodLevel, descriptors,
                biomeTintArgb, biomeTintArgb, DEFAULT_WATER_TINT_ARGB);
    }

    /** Evaluates optical survival, {@code topDrop4}, and flora splatting for one {@code N×N×N} block volume. */
    public static MacroCell downsampleCell(
            int[] stateIds, int[] aboveStateIds, int cellDim, int lodLevel,
            BlockStateDescriptorTable descriptors, int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        return MacroCellAggregator.downsampleCell(
                stateIds, aboveStateIds, cellDim, lodLevel, descriptors,
                grassTintArgb, foliageTintArgb, waterTintArgb);
    }

    /** Emits greedy Stream-0 {@link QuadData} quads for a {@code 16×16×16} macro-cell grid (unit tests). */
    public static DownsampledSection emitMacroQuads(int lodLevel, MacroCell[] cells16x16x16) {
        return MacroSectionMesher.emitMacroQuads(lodLevel, cells16x16x16);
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
