package dev.voxelc.core.layout;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.schema.layout.LayoutBuffers;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code MaterialVariant} binary layout (24 bytes, 8-byte aligned, {@code std430}) carrying
 * per-variant {@code colorTexHandle} for branch-free Stream 0 sampling.
 */
public final class MaterialVariantLayout {

    /** Size in bytes of one {@code MaterialVariant} struct (exact 24B array stride). */
    public static final int BYTE_SIZE = 24;

    /** Alignment in bytes of {@code MaterialVariant}. */
    public static final int ALIGNMENT = 8;

    /** Maximum material variant entries ({@code 262,144}, 6 MiB total). */
    public static final int MAX_VARIANTS = 262_144;

    /** Offset of {@code float2 uvMin} (8B). */
    public static final int OFFSET_UV_MIN = 0;

    /** Offset of {@code float2 uvMax} (8B). */
    public static final int OFFSET_UV_MAX = 8;

    /**
     * Offset of {@code uint uvTransform} (4B: {@code [1:0]} rot90, {@code [2]} flipU, {@code [3]}
     * flipV).
     */
    public static final int OFFSET_UV_TRANSFORM = 16;

    /**
     * Offset of {@code uint colorTexHandle} (4B: Tier A/B texture handle matching {@code
     * MaterialEntry}).
     */
    public static final int OFFSET_COLOR_TEX_HANDLE = 20;

    /** {@code uvTransform} bit 2: flip U axis. */
    public static final int TRANSFORM_FLIP_U = 1 << 2;

    /** {@code uvTransform} bit 3: flip V axis. */
    public static final int TRANSFORM_FLIP_V = 1 << 3;

    private MaterialVariantLayout() {}

    /**
     * Immutable CPU mirror of the 24-byte {@code MaterialVariant} GPU struct.
     *
     * @param uvMinU minimum atlas/sprite U
     * @param uvMinV minimum atlas/sprite V
     * @param uvMaxU maximum atlas/sprite U
     * @param uvMaxV maximum atlas/sprite V
     * @param uvTransform packed D4 transform ({@code [1:0]} rot90, {@code [2]} flipU, {@code [3]}
     *     flipV)
     * @param colorTexHandle packed Tier A/B color texture handle
     */
    public record MaterialVariant(
            float uvMinU,
            float uvMinV,
            float uvMaxU,
            float uvMaxV,
            int uvTransform,
            PackedTextureHandle colorTexHandle) {
        public MaterialVariant {
            Objects.requireNonNull(colorTexHandle, "colorTexHandle").requireColorHandle();
        }
    }

    /**
     * Packs D4 UV transform bits.
     *
     * @param rot90 quarter-turn rotation count in {@code [0, 3]}
     * @param flipU flip U axis
     * @param flipV flip V axis
     * @return packed {@code uvTransform} word
     */
    public static int packUvTransform(int rot90, boolean flipU, boolean flipV) {
        LayoutBuffers.requireRange("rot90", rot90, 0, 3);
        return rot90 | (flipU ? TRANSFORM_FLIP_U : 0) | (flipV ? TRANSFORM_FLIP_V : 0);
    }

    /**
     * @param uvTransform packed word @return quarter-turn rotation count in {@code [0, 3]}.
     */
    public static int rot90(int uvTransform) {
        return uvTransform & 0x3;
    }

    /**
     * @param uvTransform packed word @return {@code true} if U is flipped.
     */
    public static boolean flipU(int uvTransform) {
        return (uvTransform & TRANSFORM_FLIP_U) != 0;
    }

    /**
     * @param uvTransform packed word @return {@code true} if V is flipped.
     */
    public static boolean flipV(int uvTransform) {
        return (uvTransform & TRANSFORM_FLIP_V) != 0;
    }

    /**
     * Writes a {@link MaterialVariant} in little-endian {@code std430} layout at {@code
     * byteOffset}.
     *
     * @param variant variant to serialize
     * @param buf target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(MaterialVariant variant, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(variant, "variant");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putFloat(byteOffset + OFFSET_UV_MIN, variant.uvMinU());
        buf.putFloat(byteOffset + OFFSET_UV_MIN + 4, variant.uvMinV());
        buf.putFloat(byteOffset + OFFSET_UV_MAX, variant.uvMaxU());
        buf.putFloat(byteOffset + OFFSET_UV_MAX + 4, variant.uvMaxV());
        buf.putInt(byteOffset + OFFSET_UV_TRANSFORM, variant.uvTransform());
        buf.putInt(byteOffset + OFFSET_COLOR_TEX_HANDLE, variant.colorTexHandle().wireBits());
    }

    /**
     * Reads a {@link MaterialVariant} from little-endian {@code std430} layout at {@code
     * byteOffset}.
     *
     * @param buf source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link MaterialVariant}
     */
    public static MaterialVariant readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new MaterialVariant(
                buf.getFloat(byteOffset + OFFSET_UV_MIN),
                buf.getFloat(byteOffset + OFFSET_UV_MIN + 4),
                buf.getFloat(byteOffset + OFFSET_UV_MAX),
                buf.getFloat(byteOffset + OFFSET_UV_MAX + 4),
                buf.getInt(byteOffset + OFFSET_UV_TRANSFORM),
                PackedTextureHandle.fromWireBits(buf.getInt(byteOffset + OFFSET_COLOR_TEX_HANDLE)));
    }
}
