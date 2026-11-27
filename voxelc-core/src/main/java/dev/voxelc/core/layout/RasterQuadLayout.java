package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * {@code EdgeEq} (16 bytes) and {@code RasterQuad} (144 bytes, 16-byte aligned, {@code std430})
 * binary layouts matching Spec Section 2.5.
 */
public final class RasterQuadLayout {

    /** Size in bytes of one {@code EdgeEq} struct. */
    public static final int EDGE_EQ_BYTE_SIZE = 16;
    /** Alignment in bytes of {@code EdgeEq}. */
    public static final int EDGE_EQ_ALIGNMENT = 16;
    /** Offset of {@code float3 abc} within {@code EdgeEq}. */
    public static final int EDGE_EQ_OFFSET_ABC = 0;
    /** Offset of {@code uint cornerBits} within {@code EdgeEq}. */
    public static final int EDGE_EQ_OFFSET_CORNER_BITS = 12;

    /** Number of edge equations stored in {@code RasterQuad}. */
    public static final int EDGE_COUNT = 5;

    /** Size in bytes of one {@code RasterQuad} struct. */
    public static final int BYTE_SIZE = 144;
    /** Alignment in bytes of {@code RasterQuad}. */
    public static final int ALIGNMENT = 16;

    /** Offset of {@code EdgeEq[5] edges} (80B). */
    public static final int OFFSET_EDGES = 0;
    /** Offset of {@code float3 invH_row0} (12B). */
    public static final int OFFSET_INV_H_ROW0 = 80;
    /** Offset of {@code uint primId} (4B). */
    public static final int OFFSET_PRIM_ID = 92;
    /** Offset of {@code float3 invH_row1} (12B). */
    public static final int OFFSET_INV_H_ROW1 = 96;
    /** Offset of {@code uint rasterFlags} (4B: {@code [1:0]} renderLayer, {@code [31:2]} materialId). */
    public static final int OFFSET_RASTER_FLAGS = 108;
    /** Offset of {@code float3 invH_row2} (12B). */
    public static final int OFFSET_INV_H_ROW2 = 112;
    /** Offset of {@code float maxNdcZ} (4B). */
    public static final int OFFSET_MAX_NDC_Z = 124;
    /** Offset of {@code float3 depthPlane} (12B). */
    public static final int OFFSET_DEPTH_PLANE = 128;
    /** Offset of {@code uint pad0} (4B, zero). */
    public static final int OFFSET_PAD0 = 140;

    private static final int MAX_RASTER_MATERIAL_ID = 0x3FFF_FFFF;

    private RasterQuadLayout() {
    }

    /**
     * Linear screen-space edge equation {@code a*px + b*py + c >= 0} with precomputed corner bits.
     *
     * @param a          X coefficient
     * @param b          Y coefficient
     * @param c          constant term
     * @param cornerBits bit 0: {@code a > 0}, bit 1: {@code b > 0}
     */
    public record EdgeEq(float a, float b, float c, int cornerBits) {
        /**
         * Creates an {@link EdgeEq} with automatically computed {@code cornerBits}.
         *
         * @param a X coefficient
         * @param b Y coefficient
         * @param c constant term
         * @return constructed {@link EdgeEq}
         */
        public static EdgeEq of(float a, float b, float c) {
            return new EdgeEq(a, b, c, packCornerBits(a, b));
        }
    }

    /**
     * Immutable CPU mirror of the 144-byte {@code RasterQuad} GPU struct.
     *
     * @param edges       5 screen-space edge equations
     * @param invH00      {@code invH_row0.x}
     * @param invH01      {@code invH_row0.y}
     * @param invH02      {@code invH_row0.z}
     * @param primId      32-bit {@link PrimId}
     * @param invH10      {@code invH_row1.x}
     * @param invH11      {@code invH_row1.y}
     * @param invH12      {@code invH_row1.z}
     * @param rasterFlags packed {@code renderLayer} and 30-bit {@code materialId}
     * @param invH20      {@code invH_row2.x}
     * @param invH21      {@code invH_row2.y}
     * @param invH22      {@code invH_row2.z}
     * @param maxNdcZ     conservative maximum Reversed-Z over clipped vertices
     * @param depthPlaneX {@code depthPlane.x}
     * @param depthPlaneY {@code depthPlane.y}
     * @param depthPlaneZ {@code depthPlane.z}
     */
    public record RasterQuad(
            EdgeEq[] edges,
            float invH00, float invH01, float invH02,
            int primId,
            float invH10, float invH11, float invH12,
            int rasterFlags,
            float invH20, float invH21, float invH22,
            float maxNdcZ,
            float depthPlaneX, float depthPlaneY, float depthPlaneZ
    ) {
        /** Validates {@code edges} length and clones defensively. */
        public RasterQuad {
            Objects.requireNonNull(edges, "edges");
            if (edges.length != EDGE_COUNT) {
                throw new IllegalArgumentException("edges length must be " + EDGE_COUNT + ", got " + edges.length);
            }
            edges = edges.clone();
            for (int i = 0; i < EDGE_COUNT; i++) {
                Objects.requireNonNull(edges[i], "edges[" + i + "]");
            }
        }

        @Override
        public EdgeEq[] edges() {
            return edges.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof RasterQuad other
                    && Arrays.equals(edges, other.edges)
                    && Float.compare(invH00, other.invH00) == 0
                    && Float.compare(invH01, other.invH01) == 0
                    && Float.compare(invH02, other.invH02) == 0
                    && primId == other.primId
                    && Float.compare(invH10, other.invH10) == 0
                    && Float.compare(invH11, other.invH11) == 0
                    && Float.compare(invH12, other.invH12) == 0
                    && rasterFlags == other.rasterFlags
                    && Float.compare(invH20, other.invH20) == 0
                    && Float.compare(invH21, other.invH21) == 0
                    && Float.compare(invH22, other.invH22) == 0
                    && Float.compare(maxNdcZ, other.maxNdcZ) == 0
                    && Float.compare(depthPlaneX, other.depthPlaneX) == 0
                    && Float.compare(depthPlaneY, other.depthPlaneY) == 0
                    && Float.compare(depthPlaneZ, other.depthPlaneZ) == 0;
        }

        @Override
        public int hashCode() {
            int result = Arrays.hashCode(edges);
            result = 31 * result + Objects.hash(
                    invH00, invH01, invH02, primId,
                    invH10, invH11, invH12, rasterFlags,
                    invH20, invH21, invH22, maxNdcZ,
                    depthPlaneX, depthPlaneY, depthPlaneZ);
            return result;
        }
    }

    /**
     * Packs 2-bit {@code cornerBits} for 8x4 subblock trivial accept/reject tests.
     *
     * @param a edge X coefficient
     * @param b edge Y coefficient
     * @return bit 0 = {@code a > 0.0}, bit 1 = {@code b > 0.0}
     */
    public static int packCornerBits(float a, float b) {
        return (a > 0.0f ? 1 : 0) | (b > 0.0f ? 2 : 0);
    }

    /**
     * Packs {@code rasterFlags} from {@code renderLayer} ({@code [1:0]}) and 30-bit {@code materialId} ({@code [31:2]}).
     *
     * @param renderLayer render layer in {@code [0, 3]}
     * @param materialId  30-bit material ID in {@code [0, 0x3FFFFFFF]}
     * @return packed {@code rasterFlags}
     */
    public static int packRasterFlags(int renderLayer, int materialId) {
        LayoutBuffers.requireRange("renderLayer", renderLayer, 0, 3);
        LayoutBuffers.requireRange("materialId", materialId, 0, MAX_RASTER_MATERIAL_ID);
        return renderLayer | (materialId << 2);
    }

    /** @param rasterFlags packed word @return 2-bit {@code renderLayer}. */
    public static int unpackRenderLayer(int rasterFlags) {
        return rasterFlags & 0x3;
    }

    /** @param rasterFlags packed word @return 30-bit {@code materialId}. */
    public static int unpackMaterialId(int rasterFlags) {
        return rasterFlags >>> 2;
    }

    /**
     * Writes a {@link RasterQuad} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param quad       quad to serialize
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(RasterQuad quad, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(quad, "quad");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        for (int i = 0; i < EDGE_COUNT; i++) {
            int eo = byteOffset + OFFSET_EDGES + i * EDGE_EQ_BYTE_SIZE;
            EdgeEq edge = quad.edges[i];
            buf.putFloat(eo + EDGE_EQ_OFFSET_ABC, edge.a());
            buf.putFloat(eo + EDGE_EQ_OFFSET_ABC + 4, edge.b());
            buf.putFloat(eo + EDGE_EQ_OFFSET_ABC + 8, edge.c());
            buf.putInt(eo + EDGE_EQ_OFFSET_CORNER_BITS, edge.cornerBits());
        }
        buf.putFloat(byteOffset + OFFSET_INV_H_ROW0, quad.invH00());
        buf.putFloat(byteOffset + OFFSET_INV_H_ROW0 + 4, quad.invH01());
        buf.putFloat(byteOffset + OFFSET_INV_H_ROW0 + 8, quad.invH02());
        buf.putInt(byteOffset + OFFSET_PRIM_ID, quad.primId());
        buf.putFloat(byteOffset + OFFSET_INV_H_ROW1, quad.invH10());
        buf.putFloat(byteOffset + OFFSET_INV_H_ROW1 + 4, quad.invH11());
        buf.putFloat(byteOffset + OFFSET_INV_H_ROW1 + 8, quad.invH12());
        buf.putInt(byteOffset + OFFSET_RASTER_FLAGS, quad.rasterFlags());
        buf.putFloat(byteOffset + OFFSET_INV_H_ROW2, quad.invH20());
        buf.putFloat(byteOffset + OFFSET_INV_H_ROW2 + 4, quad.invH21());
        buf.putFloat(byteOffset + OFFSET_INV_H_ROW2 + 8, quad.invH22());
        buf.putFloat(byteOffset + OFFSET_MAX_NDC_Z, quad.maxNdcZ());
        buf.putFloat(byteOffset + OFFSET_DEPTH_PLANE, quad.depthPlaneX());
        buf.putFloat(byteOffset + OFFSET_DEPTH_PLANE + 4, quad.depthPlaneY());
        buf.putFloat(byteOffset + OFFSET_DEPTH_PLANE + 8, quad.depthPlaneZ());
        buf.putInt(byteOffset + OFFSET_PAD0, 0);
    }

    /**
     * Reads a {@link RasterQuad} from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf        source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link RasterQuad}
     */
    public static RasterQuad readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        EdgeEq[] edges = new EdgeEq[EDGE_COUNT];
        for (int i = 0; i < EDGE_COUNT; i++) {
            int eo = byteOffset + OFFSET_EDGES + i * EDGE_EQ_BYTE_SIZE;
            edges[i] = new EdgeEq(
                    buf.getFloat(eo + EDGE_EQ_OFFSET_ABC),
                    buf.getFloat(eo + EDGE_EQ_OFFSET_ABC + 4),
                    buf.getFloat(eo + EDGE_EQ_OFFSET_ABC + 8),
                    buf.getInt(eo + EDGE_EQ_OFFSET_CORNER_BITS)
            );
        }
        return new RasterQuad(
                edges,
                buf.getFloat(byteOffset + OFFSET_INV_H_ROW0),
                buf.getFloat(byteOffset + OFFSET_INV_H_ROW0 + 4),
                buf.getFloat(byteOffset + OFFSET_INV_H_ROW0 + 8),
                buf.getInt(byteOffset + OFFSET_PRIM_ID),
                buf.getFloat(byteOffset + OFFSET_INV_H_ROW1),
                buf.getFloat(byteOffset + OFFSET_INV_H_ROW1 + 4),
                buf.getFloat(byteOffset + OFFSET_INV_H_ROW1 + 8),
                buf.getInt(byteOffset + OFFSET_RASTER_FLAGS),
                buf.getFloat(byteOffset + OFFSET_INV_H_ROW2),
                buf.getFloat(byteOffset + OFFSET_INV_H_ROW2 + 4),
                buf.getFloat(byteOffset + OFFSET_INV_H_ROW2 + 8),
                buf.getFloat(byteOffset + OFFSET_MAX_NDC_Z),
                buf.getFloat(byteOffset + OFFSET_DEPTH_PLANE),
                buf.getFloat(byteOffset + OFFSET_DEPTH_PLANE + 4),
                buf.getFloat(byteOffset + OFFSET_DEPTH_PLANE + 8)
        );
    }
}
