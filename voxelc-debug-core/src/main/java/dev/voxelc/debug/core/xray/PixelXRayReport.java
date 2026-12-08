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
        String markdownSummary
) {

    /** One entry in the {@code 3x3} visibility window centered at {@code (pixelX, pixelY)}. */
    public record NeighborSample(
            int dx, int dy, boolean isSky, float revZ, long primId, int streamType, int ownerSlot, int localOrDynamicIndex) {
    }

    public PixelXRayReport {
        errorCode = Objects.requireNonNullElse(errorCode, "");
        error = Objects.requireNonNullElse(error, "");
        tierInfo = Objects.requireNonNullElse(tierInfo, "");
        neighborhood3x3 = neighborhood3x3 != null ? List.copyOf(neighborhood3x3) : List.of();
        stageColors = stageColors != null ? Map.copyOf(stageColors) : Map.of();
        markdownSummary = Objects.requireNonNullElse(markdownSummary, "");
    }

    /** Creates an error report (e.g. {@code VIEWPORT_MISMATCH} or {@code COORDINATE_OUT_OF_BOUNDS}). */
    public static PixelXRayReport error(
            String errorCode, String error, int pixelX, int pixelY, int viewportWidth, int viewportHeight) {
        return new PixelXRayReport(
                false, errorCode, error,
                pixelX, pixelY, pixelX >> 5, pixelY >> 5, viewportWidth, viewportHeight,
                true, 0L, 0.0f, 0L, -1, -1, -1,
                0, 0, 0, 0.0, 0.0, 0.0,
                0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
                -1, -1, 0, 0, 0, 0, 0, 0, 0, -1, -1,
                MacroMaskHeaderLayout.MaskClassification.INDETERMINATE,
                "", List.of(), Map.of(),
                "### Pixel X-Ray Error (" + errorCode + ")\n" + error);
    }
}
