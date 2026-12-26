package dev.voxelc.core.layout;

import dev.voxelc.schema.layout.LayoutBuffers;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code DynamicAnimFrame} binary layout (32 bytes, 8-byte aligned, {@code std430}) matching Spec
 * Section 2.6.
 *
 * <p>{@code uvOffsetA/B} are stored as raw 32-bit integer bit patterns ({@code uint2} in Slang) so
 * Tier A layer offsets ({@code 1 .. 0x007F_FFFF}) never traverse IEEE-754 subnormal floats subject
 * to hardware flush-to-zero (FTZ).
 */
public final class DynamicAnimFrameLayout {

    /** Size in bytes of one {@code DynamicAnimFrame} struct. */
    public static final int BYTE_SIZE = 32;

    /** Alignment in bytes of {@code DynamicAnimFrame}. */
    public static final int ALIGNMENT = 8;

    /** Offset of {@code uint2 uvOffsetA} (8B). */
    public static final int OFFSET_UV_OFFSET_A = 0;

    /** Offset of {@code uint2 uvOffsetB} (8B). */
    public static final int OFFSET_UV_OFFSET_B = 8;

    /** Offset of {@code float2 uvSize} (8B). */
    public static final int OFFSET_UV_SIZE = 16;

    /** Offset of {@code float blendFactor} (4B, {@code [0, 1]}). */
    public static final int OFFSET_BLEND_FACTOR = 24;

    /**
     * Offset of {@code uint flags} (4B: {@code [0]} interpolateEnabled, {@code [1]} labPbrSync,
     * {@code [2]} layerMode).
     */
    public static final int OFFSET_FLAGS = 28;

    /** {@code flags[0]}: frame interpolation enabled. */
    public static final int FLAG_INTERPOLATE_ENABLED = 1 << 0;

    /** {@code flags[1]}: LabPBR normal/specular synchronization enabled. */
    public static final int FLAG_LAB_PBR_SYNC = 1 << 1;

    /** {@code flags[2]}: Tier A layer-interpolation mode ({@code ANIM_FLAG_LAYER_MODE}). */
    public static final int FLAG_LAYER_MODE = 1 << 2;

    private DynamicAnimFrameLayout() {}

    /**
     * Immutable CPU mirror of the 32-byte {@code DynamicAnimFrame} GPU struct.
     *
     * @param offsetBitsAX raw 32-bit bits of {@code uvOffsetA.x} (IEEE-754 float bits in UV mode,
     *     or {@code layerOffsetA} in layer mode)
     * @param offsetBitsAY raw 32-bit bits of {@code uvOffsetA.y} (IEEE-754 float bits in UV mode,
     *     or {@code 0} in layer mode)
     * @param offsetBitsBX raw 32-bit bits of {@code uvOffsetB.x} (IEEE-754 float bits in UV mode,
     *     or {@code layerOffsetB} in layer mode)
     * @param offsetBitsBY raw 32-bit bits of {@code uvOffsetB.y} (IEEE-754 float bits in UV mode,
     *     or {@code 0} in layer mode)
     * @param uvSizeU frame sprite UV width
     * @param uvSizeV frame sprite UV height
     * @param blendFactor interpolation weight in {@code [0, 1]}
     * @param flags packed animation flags
     */
    public record DynamicAnimFrame(
            int offsetBitsAX,
            int offsetBitsAY,
            int offsetBitsBX,
            int offsetBitsBY,
            float uvSizeU,
            float uvSizeV,
            float blendFactor,
            int flags) {
        /** Validates that {@code blendFactor} is finite and in {@code [0, 1]}. */
        public DynamicAnimFrame {
            LayoutBuffers.requireFinite("blendFactor", blendFactor);
            if (blendFactor < 0.0f || blendFactor > 1.0f) {
                throw new IllegalArgumentException(
                        "blendFactor must be in [0, 1], got " + blendFactor);
            }
        }

        /**
         * Delegating UV-mode constructor converting finite float UV offsets via {@link
         * Float#floatToRawIntBits}.
         *
         * @param uvOffsetAU current frame UV offset U
         * @param uvOffsetAV current frame UV offset V
         * @param uvOffsetBU next frame UV offset U
         * @param uvOffsetBV next frame UV offset V
         * @param uvSizeU frame sprite UV width
         * @param uvSizeV frame sprite UV height
         * @param blendFactor interpolation weight in {@code [0, 1]}
         * @param flags packed animation flags
         */
        public DynamicAnimFrame(
                float uvOffsetAU,
                float uvOffsetAV,
                float uvOffsetBU,
                float uvOffsetBV,
                float uvSizeU,
                float uvSizeV,
                float blendFactor,
                int flags) {
            this(
                    Float.floatToRawIntBits(uvOffsetAU),
                    Float.floatToRawIntBits(uvOffsetAV),
                    Float.floatToRawIntBits(uvOffsetBU),
                    Float.floatToRawIntBits(uvOffsetBV),
                    uvSizeU,
                    uvSizeV,
                    blendFactor,
                    flags);
        }

        /**
         * Creates a Tier B UV-offset {@link DynamicAnimFrame}.
         *
         * @param uvOffsetAU current frame UV offset U
         * @param uvOffsetAV current frame UV offset V
         * @param uvOffsetBU next frame UV offset U
         * @param uvOffsetBV next frame UV offset V
         * @param uvSizeU frame sprite UV width
         * @param uvSizeV frame sprite UV height
         * @param blendFactor interpolation weight in {@code [0, 1]}
         * @param flags packed animation flags (without {@link #FLAG_LAYER_MODE})
         * @return configured {@link DynamicAnimFrame}
         */
        public static DynamicAnimFrame ofUvMode(
                float uvOffsetAU,
                float uvOffsetAV,
                float uvOffsetBU,
                float uvOffsetBV,
                float uvSizeU,
                float uvSizeV,
                float blendFactor,
                int flags) {
            return new DynamicAnimFrame(
                    uvOffsetAU,
                    uvOffsetAV,
                    uvOffsetBU,
                    uvOffsetBV,
                    uvSizeU,
                    uvSizeV,
                    blendFactor,
                    flags & ~FLAG_LAYER_MODE);
        }

        /**
         * Creates a Tier A layer-interpolated {@link DynamicAnimFrame} ({@link #FLAG_LAYER_MODE}
         * set), storing raw integer layer offsets directly without float subnormal bit-punning.
         *
         * @param layerOffsetA current frame layer offset relative to {@code baseLayer}
         * @param layerOffsetB next frame layer offset relative to {@code baseLayer}
         * @param blendFactor interpolation factor in {@code [0, 1]}
         * @param interpolateEnabled whether cross-frame blending is active
         * @param labPbrSync whether LabPBR normal/specular textures animate in sync
         * @return configured {@link DynamicAnimFrame}
         */
        public static DynamicAnimFrame ofLayerMode(
                int layerOffsetA,
                int layerOffsetB,
                float blendFactor,
                boolean interpolateEnabled,
                boolean labPbrSync) {
            LayoutBuffers.requireRange("layerOffsetA", layerOffsetA, 0, 0x00FF_FFFF);
            LayoutBuffers.requireRange("layerOffsetB", layerOffsetB, 0, 0x00FF_FFFF);
            int packedFlags =
                    FLAG_LAYER_MODE
                            | (interpolateEnabled ? FLAG_INTERPOLATE_ENABLED : 0)
                            | (labPbrSync ? FLAG_LAB_PBR_SYNC : 0);
            return new DynamicAnimFrame(
                    layerOffsetA, 0, layerOffsetB, 0, 1.0f, 1.0f, blendFactor, packedFlags);
        }

        /**
         * @return {@code true} if {@link #FLAG_LAYER_MODE} is set.
         */
        public boolean isLayerMode() {
            return (flags & FLAG_LAYER_MODE) != 0;
        }

        /**
         * @return decoded {@code uvOffsetA.x} float in UV mode.
         */
        public float uvOffsetAU() {
            return Float.intBitsToFloat(offsetBitsAX);
        }

        /**
         * @return decoded {@code uvOffsetA.y} float in UV mode.
         */
        public float uvOffsetAV() {
            return Float.intBitsToFloat(offsetBitsAY);
        }

        /**
         * @return decoded {@code uvOffsetB.x} float in UV mode.
         */
        public float uvOffsetBU() {
            return Float.intBitsToFloat(offsetBitsBX);
        }

        /**
         * @return decoded {@code uvOffsetB.y} float in UV mode.
         */
        public float uvOffsetBV() {
            return Float.intBitsToFloat(offsetBitsBY);
        }

        /**
         * @return raw integer {@code layerOffsetA} when {@link #isLayerMode()} is {@code true}.
         */
        public int layerOffsetA() {
            return offsetBitsAX;
        }

        /**
         * @return raw integer {@code layerOffsetB} when {@link #isLayerMode()} is {@code true}.
         */
        public int layerOffsetB() {
            return offsetBitsBX;
        }
    }

    /**
     * Converts a 1-based {@code animSlot} ({@code 0} is reserved for static sprites) to its 0-based
     * GPU SSBO index.
     *
     * @param animSlot 1-based animation slot ({@code >= 1})
     * @return 0-based GPU SSBO index ({@code animSlot - 1})
     */
    public static int ssboIndexForAnimSlot(int animSlot) {
        if (animSlot <= 0) {
            throw new IllegalArgumentException(
                    "animSlot must be >= 1 (0 is static), got " + animSlot);
        }
        return animSlot - 1;
    }

    /**
     * Writes a {@link DynamicAnimFrame} in little-endian {@code std430} layout at {@code
     * byteOffset}.
     *
     * @param frame animation frame to serialize
     * @param buf target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(DynamicAnimFrame frame, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(frame, "frame");
        writeRaw(
                buf,
                byteOffset,
                frame.offsetBitsAX(),
                frame.offsetBitsAY(),
                frame.offsetBitsBX(),
                frame.offsetBitsBY(),
                frame.uvSizeU(),
                frame.uvSizeV(),
                frame.blendFactor(),
                frame.flags());
    }

    /** Zero-allocation primitive {@code std430} serializer for {@code DynamicAnimFrame}. */
    public static void writeRaw(
            ByteBuffer buf,
            int byteOffset,
            int offsetBitsAX,
            int offsetBitsAY,
            int offsetBitsBX,
            int offsetBitsBY,
            float uvSizeU,
            float uvSizeV,
            float blendFactor,
            int flags) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putInt(byteOffset + OFFSET_UV_OFFSET_A, offsetBitsAX);
        buf.putInt(byteOffset + OFFSET_UV_OFFSET_A + 4, offsetBitsAY);
        buf.putInt(byteOffset + OFFSET_UV_OFFSET_B, offsetBitsBX);
        buf.putInt(byteOffset + OFFSET_UV_OFFSET_B + 4, offsetBitsBY);
        buf.putFloat(byteOffset + OFFSET_UV_SIZE, uvSizeU);
        buf.putFloat(byteOffset + OFFSET_UV_SIZE + 4, uvSizeV);
        buf.putFloat(byteOffset + OFFSET_BLEND_FACTOR, blendFactor);
        buf.putInt(byteOffset + OFFSET_FLAGS, flags);
    }

    /**
     * Reads a {@link DynamicAnimFrame} from little-endian {@code std430} layout at {@code
     * byteOffset}.
     *
     * @param buf source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link DynamicAnimFrame}
     */
    public static DynamicAnimFrame readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new DynamicAnimFrame(
                buf.getInt(byteOffset + OFFSET_UV_OFFSET_A),
                buf.getInt(byteOffset + OFFSET_UV_OFFSET_A + 4),
                buf.getInt(byteOffset + OFFSET_UV_OFFSET_B),
                buf.getInt(byteOffset + OFFSET_UV_OFFSET_B + 4),
                buf.getFloat(byteOffset + OFFSET_UV_SIZE),
                buf.getFloat(byteOffset + OFFSET_UV_SIZE + 4),
                buf.getFloat(byteOffset + OFFSET_BLEND_FACTOR),
                buf.getInt(byteOffset + OFFSET_FLAGS));
    }
}
