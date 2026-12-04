package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.function.IntUnaryOperator;

/**
 * Package-private packing, classification, and little-endian {@code std430} serialization
 * codec for {@link GeneralQuadLayout}.
 */
final class GeneralQuadCodec {

    private GeneralQuadCodec() {
    }

    static int packMeta(
            int renderLayer,
            int alphaCutoffMode,
            boolean doubleSided,
            boolean isCameraRelative,
            boolean useSmoothLightGrid,
            boolean disableDirShade,
            int normalDirHint,
            boolean hasBakedVertexLight,
            boolean isTriangle,
            boolean hasLodSidecar,
            int materialIdOrTexSlot) {
        LayoutBuffers.requireRange("renderLayer", renderLayer, 0, 2);
        LayoutBuffers.requireRange("alphaCutoffMode", alphaCutoffMode, 0, 3);
        LayoutBuffers.requireRange("normalDirHint", normalDirHint, 0, 6);
        LayoutBuffers.requireRange("materialIdOrTexSlot", materialIdOrTexSlot, 0, 0xFFFF);
        return renderLayer
                | (alphaCutoffMode << 2)
                | (doubleSided ? GeneralQuadLayout.META_DOUBLE_SIDED : 0)
                | (isCameraRelative ? GeneralQuadLayout.META_IS_CAMERA_RELATIVE : 0)
                | (useSmoothLightGrid ? GeneralQuadLayout.META_USE_SMOOTH_LIGHT_GRID : 0)
                | (disableDirShade ? GeneralQuadLayout.META_DISABLE_DIR_SHADE : 0)
                | ((normalDirHint & 0x7) << 8)
                | (hasBakedVertexLight ? GeneralQuadLayout.META_HAS_BAKED_VERTEX_LIGHT : 0)
                | (isTriangle ? GeneralQuadLayout.META_IS_TRIANGLE : 0)
                | (hasLodSidecar ? GeneralQuadLayout.META_HAS_LOD_SIDECAR : 0)
                | ((materialIdOrTexSlot & 0xFFFF) << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT);
    }

    static int packRgba8(int r, int g, int b, int a) {
        LayoutBuffers.requireRange("r", r, 0, 255);
        LayoutBuffers.requireRange("g", g, 0, 255);
        LayoutBuffers.requireRange("b", b, 0, 255);
        LayoutBuffers.requireRange("a", a, 0, 255);
        return r | (g << 8) | (b << 16) | (a << 24);
    }

    static int packBlockSkyLightAndOct16(int blockLight, int skyLight, int octX, int octY) {
        LayoutBuffers.requireRange("blockLight", blockLight, 0, 15);
        LayoutBuffers.requireRange("skyLight", skyLight, 0, 15);
        LayoutBuffers.requireRange("octX", octX, 0, 255);
        LayoutBuffers.requireRange("octY", octY, 0, 255);
        return blockLight | (skyLight << 8) | (octX << 16) | (octY << 24);
    }

    static int packCutoutMaskAndOct16(int cutoutMaskId, int octX, int octY) {
        LayoutBuffers.requireRange("cutoutMaskId", cutoutMaskId, 0, 0xFFFF);
        LayoutBuffers.requireRange("octX", octX, 0, 255);
        LayoutBuffers.requireRange("octY", octY, 0, 255);
        return cutoutMaskId | (octX << 16) | (octY << 24);
    }

    static int packBakedVertexShade(int b0, int b1, int b2, int b3) {
        LayoutBuffers.requireRange("b0", b0, 1, 255);
        LayoutBuffers.requireRange("b1", b1, 1, 255);
        LayoutBuffers.requireRange("b2", b2, 1, 255);
        LayoutBuffers.requireRange("b3", b3, 1, 255);
        return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
    }

    static int packBakedVertexLight(
            int bl0, int sl0, int bl1, int sl1, int bl2, int sl2, int bl3, int sl3) {
        int c0 = packNibbleLight(bl0, sl0);
        int c1 = packNibbleLight(bl1, sl1);
        int c2 = packNibbleLight(bl2, sl2);
        int c3 = packNibbleLight(bl3, sl3);
        return c0 | (c1 << 8) | (c2 << 16) | (c3 << 24);
    }

    private static int packNibbleLight(int blockLight, int skyLight) {
        LayoutBuffers.requireRange("blockLight", blockLight, 0, 15);
        LayoutBuffers.requireRange("skyLight", skyLight, 0, 15);
        return blockLight | (skyLight << 4);
    }

    static int packAuxFlags(int overlayFlags, int whiteFlashIntensity, int depthBiasTier) {
        LayoutBuffers.requireRange("overlayFlags", overlayFlags, 0, 0xF);
        LayoutBuffers.requireRange("whiteFlashIntensity", whiteFlashIntensity, 0, 0xF);
        LayoutBuffers.requireRange("depthBiasTier", depthBiasTier, 0, 0xF);
        return ((overlayFlags & 0xF) << 16)
                | ((whiteFlashIntensity & 0xF) << 20)
                | ((depthBiasTier & 0xF) << 24);
    }

    static int resolveCutoutMaskId(
            GeneralQuadLayout.GeneralQuad quad,
            IntUnaryOperator materialCutoutMaskLookup) {
        Objects.requireNonNull(quad, "quad");
        Objects.requireNonNull(materialCutoutMaskLookup, "materialCutoutMaskLookup");
        if (GeneralQuadLayout.isCameraRelative(quad.packedMeta())) {
            return 0;
        }
        if (GeneralQuadLayout.hasBakedVertexLight(quad.packedMeta())) {
            return GeneralQuadLayout.packedCutoutMaskId(quad.packedLight());
        }
        return materialCutoutMaskLookup.applyAsInt(GeneralQuadLayout.materialId(quad.packedMeta()));
    }

    static boolean isTranslucentOpaqueAlpha(GeneralQuadLayout.GeneralQuad quad) {
        Objects.requireNonNull(quad, "quad");
        int meta = quad.packedMeta();
        return !GeneralQuadLayout.isCameraRelative(meta)
                && GeneralQuadLayout.renderLayer(meta) == GeneralQuadLayout.LAYER_TRANSLUCENT
                && GeneralQuadLayout.alphaCutoffMode(meta) == GeneralQuadLayout.ALPHA_CUTOFF_NONE
                && (GeneralQuadLayout.useSmoothLightGrid(meta)
                        || GeneralQuadLayout.hasBakedVertexLight(meta))
                && ((quad.packedColor() >>> 24) & 0xFF) != 0
                && GeneralQuadLayout.packedCutoutMaskId(quad.packedLight()) != 0;
    }

    static void writeTo(GeneralQuadLayout.GeneralQuad quad, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(quad, "quad");
        LayoutBuffers.requireWritable(buf, byteOffset, GeneralQuadLayout.BYTE_SIZE);
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_ORIGIN, quad.originX());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_ORIGIN + 4, quad.originY());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_ORIGIN + 8, quad.originZ());
        buf.putInt(byteOffset + GeneralQuadLayout.OFFSET_PACKED_META, quad.packedMeta());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_EDGE_U, quad.edgeUX());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_EDGE_U + 4, quad.edgeUY());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_EDGE_U + 8, quad.edgeUZ());
        buf.putInt(byteOffset + GeneralQuadLayout.OFFSET_PACKED_COLOR, quad.packedColor());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_EDGE_V, quad.edgeVX());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_EDGE_V + 4, quad.edgeVY());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_EDGE_V + 8, quad.edgeVZ());
        buf.putInt(byteOffset + GeneralQuadLayout.OFFSET_PACKED_LIGHT, quad.packedLight());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_UV_ORIGIN, quad.uvOriginU());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_UV_ORIGIN + 4, quad.uvOriginV());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_UV_AXIS_U, quad.uvAxisUU());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_UV_AXIS_U + 4, quad.uvAxisUV());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_UV_AXIS_V, quad.uvAxisVU());
        buf.putFloat(byteOffset + GeneralQuadLayout.OFFSET_UV_AXIS_V + 4, quad.uvAxisVV());
        buf.putInt(byteOffset + GeneralQuadLayout.OFFSET_BAKED_SHADE_OR_AUX, quad.bakedShadeOrAux());
        buf.putInt(byteOffset + GeneralQuadLayout.OFFSET_AUX_FLAGS, quad.auxFlags());
    }

    static GeneralQuadLayout.GeneralQuad readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, GeneralQuadLayout.BYTE_SIZE);
        return new GeneralQuadLayout.GeneralQuad(
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_ORIGIN),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_ORIGIN + 4),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_ORIGIN + 8),
                buf.getInt(byteOffset + GeneralQuadLayout.OFFSET_PACKED_META),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_EDGE_U),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_EDGE_U + 4),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_EDGE_U + 8),
                buf.getInt(byteOffset + GeneralQuadLayout.OFFSET_PACKED_COLOR),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_EDGE_V),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_EDGE_V + 4),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_EDGE_V + 8),
                buf.getInt(byteOffset + GeneralQuadLayout.OFFSET_PACKED_LIGHT),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_UV_ORIGIN),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_UV_ORIGIN + 4),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_UV_AXIS_U),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_UV_AXIS_U + 4),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_UV_AXIS_V),
                buf.getFloat(byteOffset + GeneralQuadLayout.OFFSET_UV_AXIS_V + 4),
                buf.getInt(byteOffset + GeneralQuadLayout.OFFSET_BAKED_SHADE_OR_AUX),
                buf.getInt(byteOffset + GeneralQuadLayout.OFFSET_AUX_FLAGS)
        );
    }
}
