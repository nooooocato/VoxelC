package dev.voxelc.debug.core.xray;

import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Structured GPU forward-unpack report produced by {@link PixelXRayAnalyzer} for top-left screen
 * coordinate {@code (x, y)}.
 */
public record PixelXRayReport(
        boolean ok,
        String errorCode,
        String error,
        int pixelX,
        int pixelY,
        int tileX,
        int tileY,
        int viewportWidth,
        int viewportHeight,
        boolean isSky,
        long rawVis64,
        float revZ,
        long primId,
        int streamType,
        int ownerSlot,
        int localOrDynamicIndex,
        int sectionX,
        int sectionY,
        int sectionZ,
        double worldX,
        double worldY,
        double worldZ,
        float planeU,
        float planeV,
        float texU,
        float texV,
        float duDx,
        float dvDx,
        float duDy,
        float dvDy,
        int materialId,
        int variantIndex,
        int tintType,
        int biomeTintArgb,
        int blockLight,
        int skyLight,
        int renderLayer,
        int lodProfileId,
        int cutoutMaskId,
        int cutoutMaskCellX,
        int cutoutMaskCellY,
        MacroMaskHeaderLayout.MaskClassification cutoutMaskClassification,
        String tierInfo,
        List<NeighborSample> neighborhood3x3,
        Map<String, float[]> stageColors,
        LodProbe lodProbe,
        String markdownSummary) {

    /**
     * Quantitative material texture Mip LOD diagnostic matching {@code
     * debug_blit.slang::DEBUG_MODE_TEXTURE_MIP_LOD} ({@code FR-4.2}).
     *
     * @param computedMipLod isotropic upper-bound texel mip LOD ({@code NaN} when unresolved)
     * @param mipCount number of mip levels in the sampled texture
     * @param texelWidth base mip texel width
     * @param texelHeight base mip texel height
     * @param mipBand band classification ({@code MAGNIFIED}, {@code MIP_0..N}, {@code
     *     EXHAUSTED_ALIASING}, or {@code NONE})
     * @param clipmapLod geometry clipmap LOD ring ({@code 0..3} for static Stream 0/1 sections, or
     *     {@code -1} for sky / Stream 2)
     */
    public record LodProbe(
            float computedMipLod,
            int mipCount,
            int texelWidth,
            int texelHeight,
            String mipBand,
            int clipmapLod) {
        /** Sentinel probe for sky pixels or unresolved textures. */
        public static final LodProbe NONE = new LodProbe(Float.NaN, 0, 0, 0, "NONE", -1);

        public LodProbe {
            mipBand = Objects.requireNonNullElse(mipBand, "NONE");
        }

        /**
         * Classifies an isotropic mip LOD into {@code MAGNIFIED}, {@code MIP_0..N}, or {@code
         * EXHAUSTED_ALIASING}.
         */
        public static String classifyMipBand(float lod, int mipCount) {
            if (!Float.isFinite(lod) || mipCount <= 0) {
                return "NONE";
            }
            if (lod < 0.0f) {
                return "MAGNIFIED";
            }
            int maxMip = Math.max(0, mipCount - 1);
            if (lod > maxMip) {
                return "EXHAUSTED_ALIASING";
            }
            int bandIdx = Math.min((int) Math.floor(lod), maxMip);
            return "MIP_" + bandIdx;
        }

        /** Computes isotropic upper-bound mip LOD {@code 0.5 * log2(max(|dTx|^2, |dTy|^2))}. */
        public static LodProbe compute(
                float duDx,
                float dvDx,
                float duDy,
                float dvDy,
                int texelWidth,
                int texelHeight,
                int mipCount) {
            return compute(duDx, dvDx, duDy, dvDy, texelWidth, texelHeight, mipCount, -1);
        }

        /**
         * Computes isotropic upper-bound mip LOD with an explicit Clipmap geometry LOD ({@code
         * 0..5} or {@code -1}).
         */
        public static LodProbe compute(
                float duDx,
                float dvDx,
                float duDy,
                float dvDy,
                int texelWidth,
                int texelHeight,
                int mipCount,
                int clipmapLod) {
            if (texelWidth <= 0 || texelHeight <= 0 || mipCount <= 0) {
                return clipmapLod >= 0
                        ? new LodProbe(Float.NaN, 0, 0, 0, "NONE", clipmapLod)
                        : NONE;
            }
            double dTxX = (double) duDx * texelWidth;
            double dTxY = (double) dvDx * texelHeight;
            double dTyX = (double) duDy * texelWidth;
            double dTyY = (double) dvDy * texelHeight;
            double rhoSq = Math.max(dTxX * dTxX + dTxY * dTxY, dTyX * dTyX + dTyY * dTyY);
            float lod = (float) (0.5 * (Math.log(Math.max(rhoSq, 1.0e-12)) / Math.log(2.0)));
            return new LodProbe(
                    lod,
                    mipCount,
                    texelWidth,
                    texelHeight,
                    classifyMipBand(lod, mipCount),
                    clipmapLod);
        }
    }

    /** One entry in the {@code 3x3} visibility window centered at {@code (pixelX, pixelY)}. */
    public record NeighborSample(
            int dx,
            int dy,
            boolean isSky,
            float revZ,
            long primId,
            int streamType,
            int ownerSlot,
            int localOrDynamicIndex) {}

    public PixelXRayReport {
        errorCode = Objects.requireNonNullElse(errorCode, "");
        error = Objects.requireNonNullElse(error, "");
        tierInfo = Objects.requireNonNullElse(tierInfo, "");
        neighborhood3x3 = neighborhood3x3 != null ? List.copyOf(neighborhood3x3) : List.of();
        stageColors = stageColors != null ? Map.copyOf(stageColors) : Map.of();
        lodProbe = Objects.requireNonNullElse(lodProbe, LodProbe.NONE);
        markdownSummary = Objects.requireNonNullElse(markdownSummary, "");
    }

    /**
     * Creates an error report (e.g. {@code VIEWPORT_MISMATCH} or {@code COORDINATE_OUT_OF_BOUNDS}).
     */
    public static PixelXRayReport error(
            String errorCode,
            String error,
            int pixelX,
            int pixelY,
            int viewportWidth,
            int viewportHeight) {
        return new PixelXRayReport(
                false,
                errorCode,
                error,
                pixelX,
                pixelY,
                pixelX >> 5,
                pixelY >> 5,
                viewportWidth,
                viewportHeight,
                true,
                0L,
                0.0f,
                0L,
                -1,
                -1,
                -1,
                0,
                0,
                0,
                0.0,
                0.0,
                0.0,
                0.0f,
                0.0f,
                0.0f,
                0.0f,
                0.0f,
                0.0f,
                0.0f,
                0.0f,
                -1,
                -1,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                -1,
                -1,
                MacroMaskHeaderLayout.MaskClassification.INDETERMINATE,
                "",
                List.of(),
                Map.of(),
                LodProbe.NONE,
                "### Pixel X-Ray Error (" + errorCode + ")\n" + error);
    }
}
