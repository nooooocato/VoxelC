package dev.voxelc.debug.core.lod;

import dev.voxelc.lod.VclodCodec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;

/**
 * Pure read-only decoder extracting exact GPU-matching surface/water {@code +Y} elevations and
 * quad/light metadata from {@link VclodCodec.RegionEntry} payloads. Shared by both live column
 * inspection ({@code FR-3}) and the offline {@code .vclod5} analyzer ({@code FR-4}).
 */
public final class MacroElevationExtractor {

    private static final int UP_DIR = QuadDirection.UP.dir();

    /** Topmost surface and water world-Y elevations decoded from a single section entry. */
    public record ElevationSummary(
            double topSurfaceY,
            double topWaterY,
            int upQuadCount,
            int waterQuadCount,
            boolean anyMacroFluidInset) {
        public static final ElevationSummary NONE =
                new ElevationSummary(Double.NaN, Double.NaN, 0, 0, false);
    }

    private MacroElevationExtractor() {}

    /**
     * Decodes {@code +Y} voxel quads in {@code entry} using exact GPU {@code PixelXRayAnalyzer}
     * math. When both {@code targetChunkX} and {@code targetChunkZ} are {@code !=
     * Integer.MIN_VALUE}, restricts super-node ({@code nodeShift > 0}) quads to macro cells
     * overlapping that chunk column.
     */
    public static ElevationSummary extractFromRegionEntry(
            VclodCodec.RegionEntry entry, int targetChunkX, int targetChunkZ) {
        if (entry == null || entry.packedVoxelQuads().length < 2) {
            return ElevationSummary.NONE;
        }
        int lod = Math.clamp(entry.lodLevel() & 0xFF, 0, 4);
        boolean fine1m = entry.fine1m() && lod == 1;
        int cellShift = fine1m ? 0 : lod;
        double lodScale = 1 << cellShift;
        long nk = entry.sectionKey();
        int ox = PackedNodeKey.originSectionX(nk);
        int oy = PackedNodeKey.originSectionY(nk);
        int oz = PackedNodeKey.originSectionZ(nk);
        int spanChunks = 1 << PackedNodeKey.nodeShift(nk);

        double localMinX = (targetChunkX - ox) * 16.0;
        double localMaxX = localMinX + 16.0;
        double localMinZ = (targetChunkZ - oz) * 16.0;
        double localMaxZ = localMinZ + 16.0;
        boolean filterChunk =
                spanChunks > 1
                        && targetChunkX != Integer.MIN_VALUE
                        && targetChunkZ != Integer.MIN_VALUE;

        int[] quads = entry.packedVoxelQuads();
        double maxSurf = Double.NaN;
        double maxWater = Double.NaN;
        int upCount = 0;
        int waterCount = 0;
        boolean anyFluid = false;

        for (int i = 0; i + 1 < quads.length; i += 2) {
            int w0 = quads[i];
            if (QuadData.unpackDirectionDir(w0) != UP_DIR) {
                continue;
            }
            int qx = w0 & 0xF;
            int qy = (w0 >>> 4) & 0xF;
            int qz = (w0 >>> 8) & 0xF;
            int width = ((w0 >>> 12) & 0xF) + 1;
            int height = ((w0 >>> 16) & 0xF) + 1;
            if (filterChunk) {
                double qMinX = qx * lodScale;
                double qMaxX = (qx + width) * lodScale;
                double qMinZ = qz * lodScale;
                double qMaxZ = (qz + height) * lodScale;
                if (qMaxX <= localMinX
                        || qMinX >= localMaxX
                        || qMaxZ <= localMinZ
                        || qMinZ >= localMaxZ) {
                    continue;
                }
            }
            upCount++;
            int w1 = quads[i + 1];
            boolean fluidInset = (w1 & QuadData.FLAG_MACRO_FLUID_INSET) != 0;
            int topDrop4 = (w1 >>> QuadData.TOP_DROP4_SHIFT) & QuadData.TOP_DROP4_MASK;
            double dropMeters = QuadData.macroTopDropMeters(lod, fine1m, topDrop4, fluidInset);
            double topY = (oy * 16.0) + ((qy + 1) * lodScale) - dropMeters;
            if (fluidInset) {
                anyFluid = true;
                waterCount++;
                maxWater = Double.isNaN(maxWater) ? topY : Math.max(maxWater, topY);
            } else {
                maxSurf = Double.isNaN(maxSurf) ? topY : Math.max(maxSurf, topY);
            }
        }
        if (upCount == 0) {
            return ElevationSummary.NONE;
        }
        return new ElevationSummary(maxSurf, maxWater, upCount, waterCount, anyFluid);
    }
}
