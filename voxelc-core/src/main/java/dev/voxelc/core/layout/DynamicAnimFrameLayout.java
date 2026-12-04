package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code DynamicAnimFrame} binary layout (32 bytes, 8-byte aligned, {@code std430}) matching Spec Section 2.6.
 */
public final class DynamicAnimFrameLayout {

    /** Size in bytes of one {@code DynamicAnimFrame} struct. */
    public static final int BYTE_SIZE = 32;
    /** Alignment in bytes of {@code DynamicAnimFrame}. */
    public static final int ALIGNMENT = 8;

    /** Offset of {@code float2 uvOffsetA} (8B). */
    public static final int OFFSET_UV_OFFSET_A = 0;
    /** Offset of {@code float2 uvOffsetB} (8B). */
    public static final int OFFSET_UV_OFFSET_B = 8;
    /** Offset of {@code float2 uvSize} (8B). */
    public static final int OFFSET_UV_SIZE = 16;
    /** Offset of {@code float blendFactor} (4B, {@code [0, 1]}). */
    public static final int OFFSET_BLEND_FACTOR = 24;
    /** Offset of {@code uint flags} (4B: {@code [0]} interpolateEnabled, {@code [1]} labPbrSync). */
    public static final int OFFSET_FLAGS = 28;

    /** {@code flags[0]}: frame interpolation enabled. */
    public static final int FLAG_INTERPOLATE_ENABLED = 1 << 0;
    /** {@code flags[1]}: LabPBR normal/specular synchronization enabled. */
    public static final int FLAG_LAB_PBR_SYNC = 1 << 1;
    /** {@code flags[2]}: Tier A layer-interpolation mode ({@code ANIM_FLAG_LAYER_MODE}). */
    public static final int FLAG_LAYER_MODE = 1 << 2;

    private DynamicAnimFrameLayout() {
    }

    /**
     * Immutable CPU mirror of the 32-byte {@code DynamicAnimFrame} GPU struct.
     *
     * @param uvOffsetAU  current frame UV offset U
     * @param uvOffsetAV  current frame UV offset V
     * @param uvOffsetBU  next frame UV offset U
     * @param uvOffsetBV  next frame UV offset V
     * @param uvSizeU     frame sprite UV width
     * @param uvSizeV     frame sprite UV height
     * @param blendFactor interpolation weight in {@code [0, 1]}
     * @param flags       packed animation flags
     */
    public record DynamicAnimFrame(
            float uvOffsetAU, float uvOffsetAV,
            float uvOffsetBU, float uvOffsetBV,
            float uvSizeU, float uvSizeV,
            float blendFactor,
            int flags
    ) {
        /** Validates that {@code blendFactor} is finite and in {@code [0, 1]}. */
        public DynamicAnimFrame {
            LayoutBuffers.requireFinite("blendFactor", blendFactor);
            if (blendFactor < 0.0f || blendFactor > 1.0f) {
                throw new IllegalArgumentException("blendFactor must be in [0, 1], got " + blendFactor);
            }
        }

        /**
         * Creates a Tier A layer-interpolated {@link DynamicAnimFrame} ({@link #FLAG_LAYER_MODE} set).
         *
         * @param layerOffsetA       current frame layer offset relative to {@code baseLayer}
         * @param layerOffsetB       next frame layer offset relative to {@code baseLayer}
         * @param blendFactor        interpolation factor in {@code [0, 1]}
         * @param interpolateEnabled whether cross-frame blending is active
         * @param labPbrSync         whether LabPBR normal/specular textures animate in sync
         * @return configured {@link DynamicAnimFrame}
         */
        public static DynamicAnimFrame ofLayerMode(
                int layerOffsetA,
                int layerOffsetB,
                float blendFactor,
                boolean interpolateEnabled,
                boolean labPbrSync
        ) {
            LayoutBuffers.requireRange("layerOffsetA", layerOffsetA, 0, 0x00FF_FFFF);
            LayoutBuffers.requireRange("layerOffsetB", layerOffsetB, 0, 0x00FF_FFFF);
            int packedFlags = FLAG_LAYER_MODE
                    | (interpolateEnabled ? FLAG_INTERPOLATE_ENABLED : 0)
                    | (labPbrSync ? FLAG_LAB_PBR_SYNC : 0);
            return new DynamicAnimFrame(
                    Float.intBitsToFloat(layerOffsetA), 0.0f,
                    Float.intBitsToFloat(layerOffsetB), 0.0f,
                    1.0f, 1.0f,
                    blendFactor,
                    packedFlags
            );
        }

        /** @return {@code true} if {@link #FLAG_LAYER_MODE} is set. */
        public boolean isLayerMode() {
            return (flags & FLAG_LAYER_MODE) != 0;
        }

        /** @return bit-decoded {@code layerOffsetA} when {@link #isLayerMode()} is {@code true}. */
        public int layerOffsetA() {
            return Float.floatToRawIntBits(uvOffsetAU);
        }

        /** @return bit-decoded {@code layerOffsetB} when {@link #isLayerMode()} is {@code true}. */
        public int layerOffsetB() {
            return Float.floatToRawIntBits(uvOffsetBU);
        }
    }

    /**
     * Converts a 1-based {@code animSlot} ({@code 0} is reserved for static sprites) to its 0-based GPU SSBO index.
     *
     * @param animSlot 1-based animation slot ({@code >= 1})
     * @return 0-based GPU SSBO index ({@code animSlot - 1})
     */
    public static int ssboIndexForAnimSlot(int animSlot) {
        if (animSlot <= 0) {
            throw new IllegalArgumentException("animSlot must be >= 1 (0 is static), got " + animSlot);
        }
        return animSlot - 1;
    }

    /**
     * Writes a {@link DynamicAnimFrame} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param frame      animation frame to serialize
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(DynamicAnimFrame frame, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(frame, "frame");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putFloat(byteOffset + OFFSET_UV_OFFSET_A, frame.uvOffsetAU());
        buf.putFloat(byteOffset + OFFSET_UV_OFFSET_A + 4, frame.uvOffsetAV());
        buf.putFloat(byteOffset + OFFSET_UV_OFFSET_B, frame.uvOffsetBU());
        buf.putFloat(byteOffset + OFFSET_UV_OFFSET_B + 4, frame.uvOffsetBV());
        buf.putFloat(byteOffset + OFFSET_UV_SIZE, frame.uvSizeU());
        buf.putFloat(byteOffset + OFFSET_UV_SIZE + 4, frame.uvSizeV());
        buf.putFloat(byteOffset + OFFSET_BLEND_FACTOR, frame.blendFactor());
        buf.putInt(byteOffset + OFFSET_FLAGS, frame.flags());
    }

    /**
     * Reads a {@link DynamicAnimFrame} from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf        source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link DynamicAnimFrame}
     */
    public static DynamicAnimFrame readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new DynamicAnimFrame(
                buf.getFloat(byteOffset + OFFSET_UV_OFFSET_A),
                buf.getFloat(byteOffset + OFFSET_UV_OFFSET_A + 4),
                buf.getFloat(byteOffset + OFFSET_UV_OFFSET_B),
                buf.getFloat(byteOffset + OFFSET_UV_OFFSET_B + 4),
                buf.getFloat(byteOffset + OFFSET_UV_SIZE),
                buf.getFloat(byteOffset + OFFSET_UV_SIZE + 4),
                buf.getFloat(byteOffset + OFFSET_BLEND_FACTOR),
                buf.getInt(byteOffset + OFFSET_FLAGS)
        );
    }
}
