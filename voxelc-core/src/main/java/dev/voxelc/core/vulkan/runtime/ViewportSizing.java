package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.GpuDiagnosticCountersLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.RasterQuadLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.TileWorkItemLayout;
import dev.voxelc.core.layout.VisBuffer64;

/**
 * Pure-Java viewport buffer & Hi-Z mip sizing calculator matching Spec Section 2.8.
 *
 * @param width                    viewport width in pixels
 * @param height                   viewport height in pixels
 * @param numTilesX                horizontal 32x32 tile count
 * @param numTilesY                vertical 32x32 tile count
 * @param totalTiles               total 32x32 tiles
 * @param hiZMipCount              Hi-Z pyramid mipmap level count ({@code >= 1})
 * @param maxSetupQuads            maximum setup/raster quads ({@code <= 4_194_304})
 * @param maxIndicesPerBin         maximum tile quad indices per bin
 * @param maxWorkItemsPerBin       maximum {@code TileWorkItem} entries per bin
 * @param visBufferBytes           64-bit visibility buffer size (padded to full 32x32 tiles)
 * @param tileCountsBytes          dual-bin tile counts size
 * @param tileOffsetsBytes         dual-bin tile offsets size
 * @param tileCursorsBytes         dual-bin tile cursors size
 * @param tileTotalCountsBytes     per-tile total counts size
 * @param tileQuadIndicesBytes     dual-bin tile quad indices size
 * @param activeTileWorkListBytes  dual-bin {@code TileWorkItem} work list size
 * @param rasterQuadsBytes         64B {@code RasterQuad} buffer size
 * @param quadTileRectsBytes       16B {@code quadTileRects} buffer size
 * @param setupCountBufBytes       16B (4-word) setup counters / Phase 1 watermark / Phase 2 Bin-1 flag size
 * @param occludedSectionListBytes occluded section list size
 * @param occludedQuadsBytes       Phase 1 Hi-Z occluded quad {@code primId} list size ({@code 262,144 × 4B})
 * @param sectionOrderBytes        sorted section slot order size
 * @param indirectDispatchArgsBytes indirect dispatch arguments size
 * @param frameUniformsBytes       272B {@code FrameUniforms} size
 * @param shadingUniformsBytes     80B {@code ShadingUniforms} size
 * @param diagCountersBytes        80B {@code GpuDiagnosticCounters} size
 */
public record ViewportSizing(
        int width,
        int height,
        int numTilesX,
        int numTilesY,
        int totalTiles,
        int hiZMipCount,
        int maxSetupQuads,
        int maxIndicesPerBin,
        int maxWorkItemsPerBin,
        long visBufferBytes,
        long tileCountsBytes,
        long tileOffsetsBytes,
        long tileCursorsBytes,
        long tileTotalCountsBytes,
        long tileQuadIndicesBytes,
        long activeTileWorkListBytes,
        long rasterQuadsBytes,
        long quadTileRectsBytes,
        long setupCountBufBytes,
        long occludedSectionListBytes,
        long occludedQuadsBytes,
        long sectionOrderBytes,
        long indirectDispatchArgsBytes,
        long frameUniformsBytes,
        long shadingUniformsBytes,
        long diagCountersBytes
) {

    /** Default heavy-tile chunk threshold used for work-item capacity estimation. */
    public static final int DEFAULT_HEAVY_TILE_CHUNK_QUADS = 256;
    /** Total 32-bit words in {@code occludedQuads} ({@code [0]} = counter, {@code [1..262143]} = primIds). */
    public static final int OCCLUDED_QUADS_WORDS = 262_144;

    /**
     * Computes exact Spec Section 2.8 buffer byte sizes for the given viewport and capacities.
     *
     * @param width            viewport width ({@code >= 1})
     * @param height           viewport height ({@code >= 1})
     * @param maxSetupQuads    setup quad cap in {@code [1, 4_194_304]}
     * @param maxIndicesPerBin per-bin tile quad index cap ({@code >= 1})
     * @return computed {@link ViewportSizing}
     */
    public static ViewportSizing compute(int width, int height, int maxSetupQuads, int maxIndicesPerBin) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Viewport dimensions must be > 0, got " + width + "x" + height);
        }
        if (maxSetupQuads < 1 || maxSetupQuads > FrameUniformsLayout.MAX_RASTER_QUADS) {
            throw new IllegalArgumentException(
                    "maxSetupQuads must be in [1, " + FrameUniformsLayout.MAX_RASTER_QUADS + "], got " + maxSetupQuads);
        }
        if (maxIndicesPerBin < 1) {
            throw new IllegalArgumentException("maxIndicesPerBin must be >= 1, got " + maxIndicesPerBin);
        }

        int numTilesX = FrameUniformsLayout.tileCount(width);
        int numTilesY = FrameUniformsLayout.tileCount(height);
        int totalTiles = numTilesX * numTilesY;
        int maxDim = Math.max(width, height);
        int hiZMipCount = Math.max(1, 32 - Integer.numberOfLeadingZeros(maxDim));
        int maxWorkItemsPerBin = 4 * totalTiles + (maxIndicesPerBin + DEFAULT_HEAVY_TILE_CHUNK_QUADS - 1)
                / DEFAULT_HEAVY_TILE_CHUNK_QUADS;

        return new ViewportSizing(
                width,
                height,
                numTilesX,
                numTilesY,
                totalTiles,
                hiZMipCount,
                maxSetupQuads,
                maxIndicesPerBin,
                maxWorkItemsPerBin,
                (long) totalTiles * 1024L * VisBuffer64.BYTE_SIZE,
                2L * totalTiles * 4L,
                2L * totalTiles * 4L,
                2L * totalTiles * 4L,
                (long) totalTiles * 4L,
                2L * maxIndicesPerBin * 4L,
                2L * maxWorkItemsPerBin * TileWorkItemLayout.BYTE_SIZE,
                (long) maxSetupQuads * RasterQuadLayout.BYTE_SIZE,
                (long) maxSetupQuads * 16L,
                4L * 4L,
                (1L + PrimId.MAX_RESIDENT_SECTIONS) * 4L,
                (long) OCCLUDED_QUADS_WORDS * 4L,
                (long) PrimId.MAX_RESIDENT_SECTIONS * 4L,
                (6L + hiZMipCount) * 16L,
                FrameUniformsLayout.BYTE_SIZE,
                ShadingUniformsLayout.BYTE_SIZE,
                GpuDiagnosticCountersLayout.BYTE_SIZE
        );
    }

    /**
     * Computes mip dimension {@code max(1, dim >> mip)} for Hi-Z level {@code mip}.
     *
     * @param baseDim base dimension
     * @param mip     mip level ({@code >= 0})
     * @return mip dimension ({@code >= 1})
     */
    public static int mipDim(int baseDim, int mip) {
        return Math.max(1, baseDim >> mip);
    }
}
