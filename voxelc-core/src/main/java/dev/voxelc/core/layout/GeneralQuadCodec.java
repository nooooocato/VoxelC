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
            boolean isTriangle,
            int cutoutLodTag,
            int textureSlot) {
        LayoutBuffers.requireRange("renderLayer", renderLayer, 0, 2);
        LayoutBuffers.requireRange("alphaCutoffMode", alphaCutoffMode, 0, 3);
        LayoutBuffers.requireRange("normalDirHint", normalDirHint, 0, 6);
        LayoutBuffers.requireRange("cutoutLodTag", cutoutLodTag, 0, GeneralQuadLayout.LOD_PROFILE_MAX);
        LayoutBuffers.requireRange("textureSlot", textureSlot, 0, 0xFFFF);
        int highProfileBit = (cutoutLodTag & 0x8) != 0 ? GeneralQuadLayout.LOD_PROFILE_HIGH_BIT : 0;
        return renderLayer
                | (alphaCutoffMode << 2)
                | (doubleSided ? GeneralQuadLayout.META_DOUBLE_SIDED : 0)
                | (isCameraRelative ? GeneralQuadLayout.META_IS_CAMERA_RELATIVE : 0)
                | (useSmoothLightGrid ? GeneralQuadLayout.META_USE_SMOOTH_LIGHT_GRID : 0)
                | (disableDirShade ? GeneralQuadLayout.META_DISABLE_DIR_SHADE : 0)
                | ((normalDirHint & 0x7) << 8)
                | highProfileBit
                | (isTriangle ? GeneralQuadLayout.META_IS_TRIANGLE : 0)
                | ((cutoutLodTag & GeneralQuadLayout.CUTOUT_LOD_MASK) << GeneralQuadLayout.CUTOUT_LOD_SHIFT)
                | (textureSlot << 16);
    }

    static int packChain1dLight(
            int cutoutMaskId, int rankFromStart, int remainingCount, int chainAxis, int strandHash6) {
        LayoutBuffers.requireRange("chainAxis", chainAxis, 0, 3);
        return (cutoutMaskId & 0xFFFF)
                | ((rankFromStart & 0xF) << 16)
                | ((remainingCount & 0xF) << 20)
                | ((chainAxis & 0x3) << 24)
                | ((strandHash6 & 0x3F) << 26);
    }

    static int packStream1LodMeta(
            int planeRank,
            int facingGroup,
            int coherentHash,
            boolean canStretch,
            boolean solidifyPreblend,
            boolean isOuterShell) {
        LayoutBuffers.requireRange("planeRank", planeRank, 0, GeneralQuadLayout.LOD_PLANE_RANK_MAX);
        LayoutBuffers.requireRange("facingGroup", facingGroup, 0, GeneralQuadLayout.LOD_FACING_GROUP_MAX);
        LayoutBuffers.requireRange("coherentHash", coherentHash, 0, GeneralQuadLayout.LOD_COHERENT_HASH_MAX);
        return (planeRank & GeneralQuadLayout.LOD_PLANE_RANK_MASK)
                | ((facingGroup & GeneralQuadLayout.LOD_FACING_GROUP_MASK)
                        << (GeneralQuadLayout.LOD_FACING_GROUP_SHIFT - GeneralQuadLayout.LOD_PLANE_RANK_SHIFT))
                | ((coherentHash & GeneralQuadLayout.LOD_COHERENT_HASH_MASK)
                        << (GeneralQuadLayout.LOD_COHERENT_HASH_SHIFT - GeneralQuadLayout.LOD_PLANE_RANK_SHIFT))
                | (canStretch ? (1 << 13) : 0)
                | (solidifyPreblend ? (1 << 14) : 0)
                | (isOuterShell ? (1 << 15) : 0);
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

    static int resolveCutoutMaskId(
            GeneralQuadLayout.GeneralQuad quad,
            IntUnaryOperator materialCutoutMaskLookup) {
        Objects.requireNonNull(quad, "quad");
        Objects.requireNonNull(materialCutoutMaskLookup, "materialCutoutMaskLookup");
        if (GeneralQuadLayout.hasBakedVertexLight(quad.packedMeta(), quad.materialId())) {
            return GeneralQuadLayout.packedCutoutMaskId(quad.packedLight());
        }
        return materialCutoutMaskLookup.applyAsInt(quad.materialId());
    }

    static boolean isTranslucentOpaqueAlpha(GeneralQuadLayout.GeneralQuad quad) {
        Objects.requireNonNull(quad, "quad");
        int meta = quad.packedMeta();
        return !GeneralQuadLayout.isCameraRelative(meta)
                && GeneralQuadLayout.renderLayer(meta) == GeneralQuadLayout.LAYER_TRANSLUCENT
                && GeneralQuadLayout.alphaCutoffMode(meta) == GeneralQuadLayout.ALPHA_CUTOFF_NONE
                && (GeneralQuadLayout.useSmoothLightGrid(meta)
                        || GeneralQuadLayout.hasBakedVertexLight(meta, quad.materialId()))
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
        buf.putInt(byteOffset + GeneralQuadLayout.OFFSET_MATERIAL_ID, quad.materialId());
        buf.putInt(byteOffset + GeneralQuadLayout.OFFSET_ANIM_AND_FLAGS, quad.animAndFlags());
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
                buf.getInt(byteOffset + GeneralQuadLayout.OFFSET_MATERIAL_ID),
                buf.getInt(byteOffset + GeneralQuadLayout.OFFSET_ANIM_AND_FLAGS)
        );
    }
}
