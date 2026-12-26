package dev.voxelc.core.rendergraph;

import dev.voxelc.core.layout.FrameUniformsLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Inclusive 32x32 screen-space tile Region-of-Interest ({@code [minTileX..maxTileX] x
 * [minTileY..maxTileY]}) constraining First-Person Hand sub-frame passes ({@code hand_clear},
 * {@code hand_quad_setup_dynamic}, {@code hand_blit_general}, {@code hand_debug_blit}, and {@code
 * hand_raster_translucent}) inside the {@code Prev} slot of {@code visBufferRing} (Stage 1 Phase 2
 * Task 3).
 *
 * @param minTileX inclusive minimum 32x32 tile X coordinate ({@code >= 0})
 * @param minTileY inclusive minimum 32x32 tile Y coordinate ({@code >= 0})
 * @param maxTileX inclusive maximum 32x32 tile X coordinate ({@code >= minTileX})
 * @param maxTileY inclusive maximum 32x32 tile Y coordinate ({@code >= minTileY})
 */
public record HandTileRoi(int minTileX, int minTileY, int maxTileX, int maxTileY) {

    /** 12 edge pairs connecting the 8 corners of an axis-aligned 3D bounding box. */
    private static final int[] AABB_EDGE_PAIRS = {
        0, 1, 2, 3, 4, 5, 6, 7,
        0, 2, 1, 3, 4, 6, 5, 7,
        0, 4, 1, 5, 2, 6, 3, 7
    };

    public HandTileRoi {
        if (minTileX < 0 || minTileY < 0 || maxTileX < minTileX || maxTileY < minTileY) {
            throw new IllegalArgumentException(
                    "Invalid HandTileRoi: ["
                            + minTileX
                            + ".."
                            + maxTileX
                            + "] x ["
                            + minTileY
                            + ".."
                            + maxTileY
                            + "]");
        }
    }

    /** Returns a conservative full-viewport tile ROI for {@code width x height}. */
    public static HandTileRoi fullScreen(int width, int height) {
        int tilesX = Math.max(1, FrameUniformsLayout.tileCount(Math.max(1, width)));
        int tilesY = Math.max(1, FrameUniformsLayout.tileCount(Math.max(1, height)));
        return new HandTileRoi(0, 0, tilesX - 1, tilesY - 1);
    }

    /**
     * Zero-copy variant of {@link #fromAabb} reading column-major {@code camRelViewProj} directly
     * from {@code frameUniformsBuf} at {@code byteOffset +
     * FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ}.
     */
    public static HandTileRoi fromAabb(
            float minX,
            float minY,
            float minZ,
            float maxX,
            float maxY,
            float maxZ,
            ByteBuffer frameUniformsBuf,
            int byteOffset,
            int width,
            int height,
            float nearEps) {
        if (frameUniformsBuf == null
                || width <= 0
                || height <= 0
                || minX > maxX
                || minY > maxY
                || minZ > maxZ) {
            return fullScreen(width, height);
        }
        if (frameUniformsBuf.order() != ByteOrder.LITTLE_ENDIAN) {
            throw new IllegalArgumentException(
                    "GPU layout buffers must use LITTLE_ENDIAN byte order");
        }
        int base = byteOffset + FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ;
        if (byteOffset < 0 || base > frameUniformsBuf.capacity() - 64) {
            throw new IndexOutOfBoundsException(
                    "Offset "
                            + base
                            + " + size 64 exceeds capacity "
                            + frameUniformsBuf.capacity());
        }
        return fromAabbMatrixElements(
                minX,
                minY,
                minZ,
                maxX,
                maxY,
                maxZ,
                frameUniformsBuf.getFloat(base),
                frameUniformsBuf.getFloat(base + 4),
                frameUniformsBuf.getFloat(base + 12),
                frameUniformsBuf.getFloat(base + 16),
                frameUniformsBuf.getFloat(base + 20),
                frameUniformsBuf.getFloat(base + 28),
                frameUniformsBuf.getFloat(base + 32),
                frameUniformsBuf.getFloat(base + 36),
                frameUniformsBuf.getFloat(base + 44),
                frameUniformsBuf.getFloat(base + 48),
                frameUniformsBuf.getFloat(base + 52),
                frameUniformsBuf.getFloat(base + 60),
                width,
                height,
                nearEps);
    }

    /**
     * Projects a camera-relative 3D AABB through column-major {@code camRelViewProj} with exact
     * near-plane ({@code w >= nearEps}) edge clipping and a conservative +1 tile safety margin.
     */
    public static HandTileRoi fromAabb(
            float minX,
            float minY,
            float minZ,
            float maxX,
            float maxY,
            float maxZ,
            float[] camRelViewProj,
            int width,
            int height,
            float nearEps) {
        if (camRelViewProj == null
                || camRelViewProj.length < 16
                || width <= 0
                || height <= 0
                || minX > maxX
                || minY > maxY
                || minZ > maxZ) {
            return fullScreen(width, height);
        }
        return fromAabbMatrixElements(
                minX,
                minY,
                minZ,
                maxX,
                maxY,
                maxZ,
                camRelViewProj[0],
                camRelViewProj[1],
                camRelViewProj[3],
                camRelViewProj[4],
                camRelViewProj[5],
                camRelViewProj[7],
                camRelViewProj[8],
                camRelViewProj[9],
                camRelViewProj[11],
                camRelViewProj[12],
                camRelViewProj[13],
                camRelViewProj[15],
                width,
                height,
                nearEps);
    }

    private static HandTileRoi fromAabbMatrixElements(
            float minX,
            float minY,
            float minZ,
            float maxX,
            float maxY,
            float maxZ,
            float m0,
            float m1,
            float m3,
            float m4,
            float m5,
            float m7,
            float m8,
            float m9,
            float m11,
            float m12,
            float m13,
            float m15,
            int width,
            int height,
            float nearEps) {
        float eps = Math.max(nearEps, 1e-4f);

        float[] cx = new float[8];
        float[] cy = new float[8];
        float[] cw = new float[8];
        for (int i = 0; i < 8; i++) {
            float x = (i & 1) == 0 ? minX : maxX;
            float y = (i & 2) == 0 ? minY : maxY;
            float z = (i & 4) == 0 ? minZ : maxZ;
            cx[i] = m0 * x + m4 * y + m8 * z + m12;
            cy[i] = m1 * x + m5 * y + m9 * z + m13;
            cw[i] = m3 * x + m7 * y + m11 * z + m15;
        }

        float fw = width;
        float fh = height;
        float minPx = Float.POSITIVE_INFINITY;
        float minPy = Float.POSITIVE_INFINITY;
        float maxPx = Float.NEGATIVE_INFINITY;
        float maxPy = Float.NEGATIVE_INFINITY;

        for (int i = 0; i < 8; i++) {
            if (cw[i] >= eps) {
                float invW = 1.0f / cw[i];
                float px = (cx[i] * invW * 0.5f + 0.5f) * fw;
                float py = (cy[i] * invW * 0.5f + 0.5f) * fh;
                if (px < minPx) {
                    minPx = px;
                }
                if (py < minPy) {
                    minPy = py;
                }
                if (px > maxPx) {
                    maxPx = px;
                }
                if (py > maxPy) {
                    maxPy = py;
                }
            }
        }

        for (int e = 0; e < AABB_EDGE_PAIRS.length; e += 2) {
            int a = AABB_EDGE_PAIRS[e];
            int b = AABB_EDGE_PAIRS[e + 1];
            boolean aIn = cw[a] >= eps;
            boolean bIn = cw[b] >= eps;
            if (aIn != bIn) {
                float denom = cw[b] - cw[a];
                float t =
                        Math.abs(denom) > 1e-12f
                                ? Math.max(0.0f, Math.min(1.0f, (eps - cw[a]) / denom))
                                : 0.0f;
                float ix = cx[a] + (cx[b] - cx[a]) * t;
                float iy = cy[a] + (cy[b] - cy[a]) * t;
                float invW = 1.0f / eps;
                float px = (ix * invW * 0.5f + 0.5f) * fw;
                float py = (iy * invW * 0.5f + 0.5f) * fh;
                if (px < minPx) {
                    minPx = px;
                }
                if (py < minPy) {
                    minPy = py;
                }
                if (px > maxPx) {
                    maxPx = px;
                }
                if (py > maxPy) {
                    maxPy = py;
                }
            }
        }

        if (!Float.isFinite(minPx) || maxPx < 0.0f || maxPy < 0.0f || minPx >= fw || minPy >= fh) {
            return new HandTileRoi(0, 0, 0, 0);
        }

        int tilesX = FrameUniformsLayout.tileCount(width);
        int tilesY = FrameUniformsLayout.tileCount(height);
        int px0 = Math.max(0, Math.min(width - 1, (int) Math.floor(minPx)));
        int py0 = Math.max(0, Math.min(height - 1, (int) Math.floor(minPy)));
        int px1 = Math.max(0, Math.min(width - 1, (int) Math.ceil(maxPx)));
        int py1 = Math.max(0, Math.min(height - 1, (int) Math.ceil(maxPy)));

        int tx0 = Math.max(0, (px0 >> 5) - 1);
        int ty0 = Math.max(0, (py0 >> 5) - 1);
        int tx1 = Math.min(tilesX - 1, (px1 >> 5) + 1);
        int ty1 = Math.min(tilesY - 1, (py1 >> 5) + 1);
        return new HandTileRoi(tx0, ty0, Math.max(tx0, tx1), Math.max(ty0, ty1));
    }

    /** Clamps this ROI to the tile grid of {@code width x height}. */
    public HandTileRoi clampToViewport(int width, int height) {
        int maxTxLimit = Math.max(1, FrameUniformsLayout.tileCount(Math.max(1, width))) - 1;
        int maxTyLimit = Math.max(1, FrameUniformsLayout.tileCount(Math.max(1, height))) - 1;
        int tx0 = Math.min(minTileX, maxTxLimit);
        int ty0 = Math.min(minTileY, maxTyLimit);
        int tx1 = Math.max(tx0, Math.min(maxTileX, maxTxLimit));
        int ty1 = Math.max(ty0, Math.min(maxTileY, maxTyLimit));
        if (tx0 == minTileX && ty0 == minTileY && tx1 == maxTileX && ty1 == maxTileY) {
            return this;
        }
        return new HandTileRoi(tx0, ty0, tx1, ty1);
    }

    /**
     * @return number of 32x32 tiles horizontally in this ROI.
     */
    public int tileWidth() {
        return maxTileX - minTileX + 1;
    }

    /**
     * @return number of 32x32 tiles vertically in this ROI.
     */
    public int tileHeight() {
        return maxTileY - minTileY + 1;
    }

    /**
     * @return total 32x32 tile count in this ROI.
     */
    public int tileCount() {
        return tileWidth() * tileHeight();
    }

    /**
     * Returns the 64-wide workgroup count for ROI-scoped {@code hand_clear}, covering both {@code
     * tileCount() * 1024} visibility entries and {@code totalTiles * 2} tile-count metadata.
     */
    public int clearWorkgroups(int totalTiles) {
        long visEntries = (long) tileCount() * 1024L;
        long metaEntries = Math.max(64L, (long) totalTiles * 2L);
        long count = Math.max(visEntries, metaEntries);
        return Math.max(1, (int) ((count + 63L) / 64L));
    }

    /**
     * @return 8x8 compute workgroups along X covering this ROI ({@code tileWidth() * 4}).
     */
    public int blit8x8WorkgroupsX() {
        return tileWidth() * 4;
    }

    /**
     * @return 8x8 compute workgroups along Y covering this ROI ({@code tileHeight() * 4}).
     */
    public int blit8x8WorkgroupsY() {
        return tileHeight() * 4;
    }

    /**
     * @return packed {@code (minTileY << 16) | minTileX} for {@code
     *     FrameUniforms.camSectionAndSlots.x}.
     */
    public int packedMin() {
        return ((minTileY & 0xFFFF) << 16) | (minTileX & 0xFFFF);
    }

    /**
     * @return packed {@code (maxTileY << 16) | maxTileX} for {@code
     *     FrameUniforms.camSectionAndSlots.y}.
     */
    public int packedMax() {
        return ((maxTileY & 0xFFFF) << 16) | (maxTileX & 0xFFFF);
    }
}
