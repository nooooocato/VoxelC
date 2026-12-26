package dev.voxelc.core.rendergraph.resource;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.GpuDiagnosticCountersLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.RasterQuadLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.TileMetaLayout;
import dev.voxelc.core.layout.TileWorkItemLayout;
import dev.voxelc.core.layout.VisBuffer64;

/** Pure-Java viewport buffer &amp; Hi-Z mip sizing calculator matching Spec Section 2.8. */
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
        long tileMetaBytes,
        long rasterQuadsBytes,
        long quadTileRectsBytes,
        long setupCountBufBytes,
        long occludedSectionListBytes,
        long occludedQuadsBytes,
        long sectionOrderBytes,
        long indirectDispatchArgsBytes,
        long frameUniformsBytes,
        long shadingUniformsBytes,
        long diagCountersBytes) {

    /** Maximum Hi-Z mip levels supported by merged 2-stage SPD ({@code 5 + 7 = 12}). */
    public static final int MAX_HIZ_MIP_COUNT = 12;

    /** Default heavy-tile chunk threshold used for work-item capacity estimation. */
    public static final int DEFAULT_HEAVY_TILE_CHUNK_QUADS = 256;

    /**
     * Total {@code uint2} entries in {@code occludedQuads} ({@code [0].x} = counter, {@code
     * [1..262143]} = 40-bit payloads).
     */
    public static final int OCCLUDED_QUADS_ENTRIES = 262_144;

    /** Legacy alias for {@link #OCCLUDED_QUADS_ENTRIES}. */
    public static final int OCCLUDED_QUADS_WORDS = OCCLUDED_QUADS_ENTRIES;

    /**
     * Computes exact Spec Section 2.8 buffer byte sizes for the given viewport and capacities using
     * the Stage-1 runtime resident section capacity ({@link PrimId#MAX_RESIDENT_SECTIONS}).
     */
    public static ViewportSizing compute(
            int width, int height, int maxSetupQuads, int maxIndicesPerBin) {
        return compute(
                width, height, maxSetupQuads, maxIndicesPerBin, PrimId.MAX_RESIDENT_SECTIONS);
    }

    /**
     * Computes exact Spec Section 2.8 buffer byte sizes for the given viewport, capacities, and
     * explicit runtime resident-section capacity (decoupled from 22-bit ABI ceiling).
     */
    public static ViewportSizing compute(
            int width,
            int height,
            int maxSetupQuads,
            int maxIndicesPerBin,
            int maxResidentSections) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Viewport dimensions must be > 0, got " + width + "x" + height);
        }
        if (maxSetupQuads < 1 || maxSetupQuads > FrameUniformsLayout.MAX_RASTER_QUADS) {
            throw new IllegalArgumentException(
                    "maxSetupQuads must be in [1, "
                            + FrameUniformsLayout.MAX_RASTER_QUADS
                            + "], got "
                            + maxSetupQuads);
        }
        if (maxIndicesPerBin < 1) {
            throw new IllegalArgumentException(
                    "maxIndicesPerBin must be >= 1, got " + maxIndicesPerBin);
        }
        if (maxResidentSections < 1 || maxResidentSections > PrimId.ABI_MAX_OWNER_SLOTS) {
            throw new IllegalArgumentException(
                    "maxResidentSections must be in [1, "
                            + PrimId.ABI_MAX_OWNER_SLOTS
                            + "], got "
                            + maxResidentSections);
        }

        int numTilesX = FrameUniformsLayout.tileCount(width);
        int numTilesY = FrameUniformsLayout.tileCount(height);
        int totalTiles = numTilesX * numTilesY;
        int maxDim = Math.max(width, height);
        int hiZMipCount =
                Math.clamp(32 - Integer.numberOfLeadingZeros(maxDim), 1, MAX_HIZ_MIP_COUNT);
        int maxWorkItemsPerBin =
                4 * totalTiles
                        + (maxIndicesPerBin + DEFAULT_HEAVY_TILE_CHUNK_QUADS - 1)
                                / DEFAULT_HEAVY_TILE_CHUNK_QUADS;
        long totalTiles8x8 = (long) ((width + 7) >>> 3) * (long) ((height + 7) >>> 3);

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
                Math.max(2L * maxIndicesPerBin, 8L * totalTiles) * 4L,
                2L * maxWorkItemsPerBin * TileWorkItemLayout.BYTE_SIZE,
                2L * totalTiles8x8 * TileMetaLayout.BYTE_SIZE,
                (long) maxSetupQuads * RasterQuadLayout.BYTE_SIZE,
                (long) maxSetupQuads * 16L,
                6L * 4L,
                (1L + maxResidentSections) * 4L,
                (long) OCCLUDED_QUADS_ENTRIES * 8L,
                (long) maxResidentSections * 4L,
                (9L + hiZMipCount) * 16L,
                FrameUniformsLayout.BYTE_SIZE,
                ShadingUniformsLayout.BYTE_SIZE,
                GpuDiagnosticCountersLayout.BYTE_SIZE);
    }

    /** Computes mip dimension {@code max(1, dim >> mip)} for Hi-Z level {@code mip}. */
    public static int mipDim(int baseDim, int mip) {
        return Math.max(1, baseDim >> mip);
    }
}
