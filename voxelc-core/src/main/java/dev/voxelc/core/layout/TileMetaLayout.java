package dev.voxelc.core.layout;

import dev.voxelc.schema.layout.LayoutBuffers;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code TileMeta} binary layout (16 bytes, 16-byte aligned, {@code std430}) emitted per active 8x8
 * tile by {@code TILE_CLASSIFY} ([DEC-20261207-02], Stage 1 Phase 3 Task 1).
 *
 * <p>Layout matches {@code common/v2_types.slang}:
 *
 * <ul>
 *   <li>{@code +0 uint word0}: {@code [7:0] = flags}, {@code [23:8] = reserved}, {@code [31:24] =
 *       uniformPayloadHi8}
 *   <li>{@code +4 uint word1}: {@code [15:0] = tile8x8X}, {@code [31:16] = tile8x8Y}
 *   <li>{@code +8 uint minRevZBits}: minimum Reversed-Z float bits across non-sky pixels
 *   <li>{@code +12 uint uniformPayloadLo32}: low 32 bits of 40-bit {@code VisPayload} when uniform
 * </ul>
 */
public final class TileMetaLayout {

    /** Size in bytes of one {@code TileMeta} struct ({@code uint4}). */
    public static final int BYTE_SIZE = 16;

    /** Alignment in bytes of {@code TileMeta}. */
    public static final int ALIGNMENT = 16;

    /** Offset of {@code uint word0} ({@code flags[7:0]} + {@code uniformPayloadHi8[31:24]}). */
    public static final int OFFSET_WORD0 = 0;

    /** Offset of {@code uint word1} ({@code tile8x8X[15:0]} + {@code tile8x8Y[31:16]}). */
    public static final int OFFSET_WORD1 = 4;

    /** Offset of {@code uint minRevZBits} (4B). */
    public static final int OFFSET_MIN_REV_Z_BITS = 8;

    /** Offset of {@code uint uniformPayloadLo32} (4B). */
    public static final int OFFSET_UNIFORM_PAYLOAD_LO32 = 12;

    /** {@code flags[0]}: 8x8 tile contains at least one Stream 0 voxel pixel. */
    public static final int FLAG_HAS_VOXEL = 1 << 0;

    /** {@code flags[1]}: 8x8 tile contains at least one Stream 1/2 general pixel. */
    public static final int FLAG_HAS_GENERAL = 1 << 1;

    /** {@code flags[2]}: 8x8 tile contains at least one sky pixel. */
    public static final int FLAG_HAS_SKY = 1 << 2;

    /**
     * {@code flags[3]}: all in-bounds pixels in this 8x8 tile share one Stream 0 voxel primitive.
     */
    public static final int FLAG_UNIFORM_VOXEL_PRIM = 1 << 3;

    /**
     * {@code flags[4]}: all in-bounds pixels in this 8x8 tile share one Stream 1/2 general
     * primitive.
     */
    public static final int FLAG_UNIFORM_GENERAL_PRIM = 1 << 4;

    private TileMetaLayout() {}

    /** Packs {@code flags[7:0]} and {@code uniformPayloadHi8[31:24]} into {@code word0}. */
    public static int packWord0(int flags, int uniformPayloadHi8) {
        return (flags & 0xFF) | ((uniformPayloadHi8 & 0xFF) << 24);
    }

    /** Packs 16-bit {@code (tile8x8X, tile8x8Y)} coordinates into {@code word1}. */
    public static int packWord1(int tile8x8X, int tile8x8Y) {
        return (tile8x8X & 0xFFFF) | ((tile8x8Y & 0xFFFF) << 16);
    }

    /**
     * CPU mirror of {@code swizzleQuad8x4(gtid).x} mapping 1D thread index {@code [0..63]} to
     * 2x2-quad-coherent X offset {@code [0..7]} inside an 8x4-subblock Wave32 pair.
     */
    public static int swizzleQuad8x4X(int gtid) {
        int lane = gtid & 31;
        return ((lane >>> 1) & 6) | (lane & 1);
    }

    /**
     * CPU mirror of {@code swizzleQuad8x4(gtid).y} mapping 1D thread index {@code [0..63]} to
     * 2x2-quad-coherent Y offset {@code [0..7]} inside an 8x4-subblock Wave32 pair.
     */
    public static int swizzleQuad8x4Y(int gtid) {
        int lane = gtid & 31;
        return ((gtid >>> 3) & 4) | ((lane >>> 3) & 2) | ((lane >>> 1) & 1);
    }

    /** Immutable CPU mirror of the 16-byte {@code TileMeta} GPU struct. */
    public record TileMeta(int word0, int word1, int minRevZBits, int uniformPayloadLo32) {
        public static TileMeta of(
                int tile8x8X,
                int tile8x8Y,
                int flags,
                int uniformPayloadHi8,
                int minRevZBits,
                int uniformPayloadLo32) {
            return new TileMeta(
                    packWord0(flags, uniformPayloadHi8),
                    packWord1(tile8x8X, tile8x8Y),
                    minRevZBits,
                    uniformPayloadLo32);
        }

        public int flags() {
            return word0 & 0xFF;
        }

        public int uniformPayloadHi8() {
            return (word0 >>> 24) & 0xFF;
        }

        public int tile8x8X() {
            return word1 & 0xFFFF;
        }

        public int tile8x8Y() {
            return (word1 >>> 16) & 0xFFFF;
        }

        public boolean isUniformVoxelPrim() {
            return (word0 & FLAG_UNIFORM_VOXEL_PRIM) != 0;
        }

        public boolean isUniformGeneralPrim() {
            return (word0 & FLAG_UNIFORM_GENERAL_PRIM) != 0;
        }
    }

    /** Writes a {@link TileMeta} in little-endian {@code std430} layout at {@code byteOffset}. */
    public static void writeTo(TileMeta meta, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(meta, "meta");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putInt(byteOffset + OFFSET_WORD0, meta.word0());
        buf.putInt(byteOffset + OFFSET_WORD1, meta.word1());
        buf.putInt(byteOffset + OFFSET_MIN_REV_Z_BITS, meta.minRevZBits());
        buf.putInt(byteOffset + OFFSET_UNIFORM_PAYLOAD_LO32, meta.uniformPayloadLo32());
    }

    /** Reads a {@link TileMeta} from little-endian {@code std430} layout at {@code byteOffset}. */
    public static TileMeta readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new TileMeta(
                buf.getInt(byteOffset + OFFSET_WORD0),
                buf.getInt(byteOffset + OFFSET_WORD1),
                buf.getInt(byteOffset + OFFSET_MIN_REV_Z_BITS),
                buf.getInt(byteOffset + OFFSET_UNIFORM_PAYLOAD_LO32));
    }
}
