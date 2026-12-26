package dev.voxelc.core.layout;

import dev.voxelc.schema.layout.LayoutBuffers;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Compact {@code RasterQuad} (64 bytes = 4 x float4, 16-byte aligned, {@code std430}) binary layout
 * matching FR-3.
 */
public final class RasterQuadLayout {

    /** Number of screen-space edge corner masks packed into {@code edgeCornerBits}. */
    public static final int EDGE_COUNT = 5;

    /** Size in bytes of one compact {@code RasterQuad} struct. */
    public static final int BYTE_SIZE = 64;

    /** Alignment in bytes of {@code RasterQuad}. */
    public static final int ALIGNMENT = 16;

    /** Offset of {@code float3 invH_row0} (12B). */
    public static final int OFFSET_INV_H_ROW0 = 0;

    /** Offset of {@code uint primId} (4B). */
    public static final int OFFSET_PRIM_ID = 12;

    /** Offset of {@code float3 invH_row1} (12B). */
    public static final int OFFSET_INV_H_ROW1 = 16;

    /**
     * Offset of {@code uint rasterFlags} (4B: {@code [1:0]} renderLayer, {@code [2]} isTriangle,
     * {@code [31:3]} materialId).
     */
    public static final int OFFSET_RASTER_FLAGS = 28;

    /** Offset of {@code float3 invH_row2} (12B). */
    public static final int OFFSET_INV_H_ROW2 = 32;

    /** Offset of {@code float maxNdcZ} (4B). */
    public static final int OFFSET_MAX_NDC_Z = 44;

    /** Offset of {@code float3 depthPlane} (12B). */
    public static final int OFFSET_DEPTH_PLANE = 48;

    /**
     * Offset of {@code uint edgeCornerBits} (4B: {@code [9:0]} edge corner bits, {@code [31:24]}
     * payloadHi8).
     */
    public static final int OFFSET_EDGE_CORNER_BITS = 60;

    /** Flag bit 2 within {@code rasterFlags}: primitive is a 3-vertex triangle. */
    public static final int FLAG_TRIANGLE = 1 << 2;

    private static final int MAX_RASTER_MATERIAL_ID = 0x1FFF_FFFF;

    private RasterQuadLayout() {}

    /**
     * Immutable CPU mirror of the 64-byte compact {@code RasterQuad} GPU struct.
     *
     * @param invH00 {@code invH_row0.x}
     * @param invH01 {@code invH_row0.y}
     * @param invH02 {@code invH_row0.z}
     * @param primId 32-bit {@link PrimId}
     * @param invH10 {@code invH_row1.x}
     * @param invH11 {@code invH_row1.y}
     * @param invH12 {@code invH_row1.z}
     * @param rasterFlags packed {@code renderLayer}, {@code isTriangle}, and 29-bit {@code
     *     materialId}
     * @param invH20 {@code invH_row2.x}
     * @param invH21 {@code invH_row2.y}
     * @param invH22 {@code invH_row2.z}
     * @param maxNdcZ conservative maximum Reversed-Z over clipped vertices
     * @param depthPlaneX {@code depthPlane.x}
     * @param depthPlaneY {@code depthPlane.y}
     * @param depthPlaneZ {@code depthPlane.z}
     * @param edgeCornerBits {@code [9:0]} packed 2-bit corner bits for edges {@code 0..4}
     */
    public record RasterQuad(
            float invH00,
            float invH01,
            float invH02,
            int primId,
            float invH10,
            float invH11,
            float invH12,
            int rasterFlags,
            float invH20,
            float invH21,
            float invH22,
            float maxNdcZ,
            float depthPlaneX,
            float depthPlaneY,
            float depthPlaneZ,
            int edgeCornerBits) {}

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
     * Packs 2-bit corner masks for edges {@code 0..4} into bits {@code [9:0]}.
     *
     * @param c0 edge 0 corner bits ({@code 0..3})
     * @param c1 edge 1 corner bits ({@code 0..3})
     * @param c2 edge 2 corner bits ({@code 0..3})
     * @param c3 edge 3 corner bits ({@code 0..3})
     * @param c4 edge 4 corner bits ({@code 0..3})
     * @return packed 10-bit {@code edgeCornerBits} word
     */
    public static int packEdgeCornerBits(int c0, int c1, int c2, int c3, int c4) {
        return packEdgeCornerBits(c0, c1, c2, c3, c4, 0);
    }

    /**
     * Packs 2-bit corner masks for edges {@code 0..4} into bits {@code [9:0]} and 8-bit {@code
     * payloadHi8} ({@code VisPayload[39:32]}) into bits {@code [31:24]}.
     *
     * @param c0 edge 0 corner bits ({@code 0..3})
     * @param c1 edge 1 corner bits ({@code 0..3})
     * @param c2 edge 2 corner bits ({@code 0..3})
     * @param c3 edge 3 corner bits ({@code 0..3})
     * @param c4 edge 4 corner bits ({@code 0..3})
     * @param payloadHi8 high 8 bits of 40-bit {@code VisPayload} ({@code 0..255})
     * @return packed {@code edgeCornerBits} word
     */
    public static int packEdgeCornerBits(int c0, int c1, int c2, int c3, int c4, int payloadHi8) {
        return (c0 & 0x3)
                | ((c1 & 0x3) << 2)
                | ((c2 & 0x3) << 4)
                | ((c3 & 0x3) << 6)
                | ((c4 & 0x3) << 8)
                | ((payloadHi8 & 0xFF) << 24);
    }

    /**
     * Unpacks the high 8 bits of 40-bit {@code VisPayload} from {@code edgeCornerBits[31:24]}.
     *
     * @param edgeCornerBits packed {@code edgeCornerBits} word
     * @return {@code payloadHi8} in {@code [0, 255]}
     */
    public static int unpackPayloadHi8(int edgeCornerBits) {
        return (edgeCornerBits >>> 24) & 0xFF;
    }

    /**
     * Reconstructs the full 40-bit {@code VisPayload} from {@code quad.primId()} and {@code
     * quad.edgeCornerBits()[31:24]}.
     */
    public static long unpackPayload40(RasterQuad quad) {
        Objects.requireNonNull(quad, "quad");
        return PrimId.fromLo32Hi8(quad.primId(), unpackPayloadHi8(quad.edgeCornerBits()));
    }

    /**
     * Unpacks the 2-bit corner mask for {@code edgeIndex} ({@code 0..4}).
     *
     * @param edgeCornerBits packed {@code edgeCornerBits} word
     * @param edgeIndex edge ordinal in {@code [0, 4]}
     * @return 2-bit corner mask
     */
    public static int unpackEdgeCornerBits(int edgeCornerBits, int edgeIndex) {
        LayoutBuffers.requireRange("edgeIndex", edgeIndex, 0, EDGE_COUNT - 1);
        return (edgeCornerBits >>> (edgeIndex * 2)) & 0x3;
    }

    /**
     * Packs {@code rasterFlags} for a quad ({@code isTriangle = false}) from {@code renderLayer}
     * and {@code materialId}.
     *
     * @param renderLayer render layer in {@code [0, 3]}
     * @param materialId 29-bit material ID in {@code [0, 0x1FFFFFFF]}
     * @return packed {@code rasterFlags}
     */
    public static int packRasterFlags(int renderLayer, int materialId) {
        return packRasterFlags(renderLayer, false, materialId);
    }

    /**
     * Packs {@code rasterFlags} from {@code renderLayer} ({@code [1:0]}), {@code isTriangle}
     * ({@code [2]}), and 29-bit {@code materialId} ({@code [31:3]}).
     *
     * @param renderLayer render layer in {@code [0, 3]}
     * @param isTriangle whether primitive is a triangle
     * @param materialId 29-bit material ID in {@code [0, 0x1FFFFFFF]}
     * @return packed {@code rasterFlags}
     */
    public static int packRasterFlags(int renderLayer, boolean isTriangle, int materialId) {
        LayoutBuffers.requireRange("renderLayer", renderLayer, 0, 3);
        LayoutBuffers.requireRange("materialId", materialId, 0, MAX_RASTER_MATERIAL_ID);
        return renderLayer | (isTriangle ? FLAG_TRIANGLE : 0) | (materialId << 3);
    }

    /**
     * @param rasterFlags packed word @return 2-bit {@code renderLayer}.
     */
    public static int unpackRenderLayer(int rasterFlags) {
        return rasterFlags & 0x3;
    }

    /**
     * @param rasterFlags packed word @return {@code true} if triangle bit {@code [2]} is set.
     */
    public static boolean isTriangle(int rasterFlags) {
        return (rasterFlags & FLAG_TRIANGLE) != 0;
    }

    /**
     * @param rasterFlags packed word @return 29-bit {@code materialId}.
     */
    public static int unpackMaterialId(int rasterFlags) {
        return rasterFlags >>> 3;
    }

    /**
     * Writes a {@link RasterQuad} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param quad quad to serialize
     * @param buf target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(RasterQuad quad, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(quad, "quad");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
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
        buf.putInt(byteOffset + OFFSET_EDGE_CORNER_BITS, quad.edgeCornerBits());
    }

    /**
     * Reads a {@link RasterQuad} from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link RasterQuad}
     */
    public static RasterQuad readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new RasterQuad(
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
                buf.getFloat(byteOffset + OFFSET_DEPTH_PLANE + 8),
                buf.getInt(byteOffset + OFFSET_EDGE_CORNER_BITS));
    }
}
