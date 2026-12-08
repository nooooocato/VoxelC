package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Stream 0 greedy-meshed voxel quad ({@code QuadData}, 8 bytes, {@code uvec2}, 8-byte aligned)
 * matching Spec Section 2.2.
 *
 * @param x              section-local X in {@code [0, 15]}
 * @param y              section-local Y in {@code [0, 15]}
 * @param z              section-local Z in {@code [0, 15]}
 * @param width          quad U-extent in {@code [1, 16]} (stored as {@code width - 1})
 * @param height         quad V-extent in {@code [1, 16]} (stored as {@code height - 1})
 * @param direction      canonical face direction ({@code 0..5})
 * @param ao0            CCW corner 0 {@code (0, 0)} AO in {@code [0, 3]}
 * @param ao1            CCW corner 1 {@code (1, 0)} AO in {@code [0, 3]}
 * @param ao2            CCW corner 2 {@code (1, 1)} AO in {@code [0, 3]}
 * @param ao3            CCW corner 3 {@code (0, 1)} AO in {@code [0, 3]}
 * @param biomeTint      whether biome tint lookup is enabled ({@code word0[31]})
 * @param materialId     unsigned 16-bit index into {@code MaterialEntry[]} ({@code 0..65,535})
 * @param centerOccluded contact shadow flag ({@code word1[16]})
 * @param biomeColorIdx  unsigned 8-bit index into section {@code BiomePalette} ({@code 0..255})
 * @param floraSplat     whether {@code +Y} far/top-down surface flora-splat blending is enabled ({@code word1[17]})
 */
public record QuadData(
        int x,
        int y,
        int z,
        int width,
        int height,
        QuadDirection direction,
        int ao0,
        int ao1,
        int ao2,
        int ao3,
        boolean biomeTint,
        int materialId,
        boolean centerOccluded,
        int biomeColorIdx,
        boolean floraSplat
) {

    /** Size in bytes of one {@code QuadData} struct ({@code uvec2}). */
    public static final int BYTE_SIZE = 8;
    /** Alignment in bytes of {@code QuadData}. */
    public static final int ALIGNMENT = 8;
    /** Byte offset of {@code word0}. */
    public static final int OFFSET_WORD0 = 0;
    /** Byte offset of {@code word1}. */
    public static final int OFFSET_WORD1 = 4;

    /** {@code word0} bit 31: enables biome tint lookup. */
    public static final int FLAG_BIOME_TINT = 1 << 31;
    /** {@code word1} bit 16: center-occluded contact shadow flag. */
    public static final int FLAG_CENTER_OCCLUDED = 1 << 16;
    /** {@code word1} bit 17: enables far-field / top-down {@code +Y} flora-splat blending. */
    public static final int FLAG_FLORA_SPLAT = 1 << 17;

    /** Convenience constructor defaulting {@code floraSplat} to {@code false}. */
    public QuadData(
            int x,
            int y,
            int z,
            int width,
            int height,
            QuadDirection direction,
            int ao0,
            int ao1,
            int ao2,
            int ao3,
            boolean biomeTint,
            int materialId,
            boolean centerOccluded,
            int biomeColorIdx
    ) {
        this(x, y, z, width, height, direction, ao0, ao1, ao2, ao3,
                biomeTint, materialId, centerOccluded, biomeColorIdx, false);
    }

    /**
     * Validates all field ranges on construction.
     */
    public QuadData {
        LayoutBuffers.requireRange("x", x, 0, 15);
        LayoutBuffers.requireRange("y", y, 0, 15);
        LayoutBuffers.requireRange("z", z, 0, 15);
        LayoutBuffers.requireRange("width", width, 1, 16);
        LayoutBuffers.requireRange("height", height, 1, 16);
        Objects.requireNonNull(direction, "direction");
        LayoutBuffers.requireRange("ao0", ao0, 0, 3);
        LayoutBuffers.requireRange("ao1", ao1, 0, 3);
        LayoutBuffers.requireRange("ao2", ao2, 0, 3);
        LayoutBuffers.requireRange("ao3", ao3, 0, 3);
        LayoutBuffers.requireRange("materialId", materialId, 0, 0xFFFF);
        LayoutBuffers.requireRange("biomeColorIdx", biomeColorIdx, 0, 0xFF);
    }

    /**
     * Packs 4 CCW corner AO values into bits {@code [7:0]} ({@code ao0(0,0), ao1(1,0), ao2(1,1), ao3(0,1)}).
     *
     * @param ao0 corner {@code (0, 0)} AO in {@code [0, 3]}
     * @param ao1 corner {@code (1, 0)} AO in {@code [0, 3]}
     * @param ao2 corner {@code (1, 1)} AO in {@code [0, 3]}
     * @param ao3 corner {@code (0, 1)} AO in {@code [0, 3]}
     * @return packed 8-bit corner AO field
     */
    public static int packCornerAo(int ao0, int ao1, int ao2, int ao3) {
        LayoutBuffers.requireRange("ao0", ao0, 0, 3);
        LayoutBuffers.requireRange("ao1", ao1, 0, 3);
        LayoutBuffers.requireRange("ao2", ao2, 0, 3);
        LayoutBuffers.requireRange("ao3", ao3, 0, 3);
        return ao0 | (ao1 << 2) | (ao2 << 4) | (ao3 << 6);
    }

    /**
     * Unpacks a single CCW corner AO value ({@code 0..3}) from {@code word0}.
     *
     * @param word0       packed {@code QuadData.word0}
     * @param cornerIndex corner index {@code 0..3} in CCW order
     * @return 2-bit AO value in {@code [0, 3]}
     */
    public static int unpackCornerAo(int word0, int cornerIndex) {
        LayoutBuffers.requireRange("cornerIndex", cornerIndex, 0, 3);
        return (word0 >>> (23 + cornerIndex * 2)) & 0x3;
    }

    /**
     * Packs {@code word0} at offset {@code +0}.
     *
     * @return packed 32-bit {@code word0}
     */
    public int packWord0() {
        int cornerAo = packCornerAo(ao0, ao1, ao2, ao3);
        return x
                | (y << 4)
                | (z << 8)
                | ((width - 1) << 12)
                | ((height - 1) << 16)
                | (direction.dir() << 20)
                | (cornerAo << 23)
                | (biomeTint ? FLAG_BIOME_TINT : 0);
    }

    /**
     * Packs {@code word1} at offset {@code +4}.
     *
     * @return packed 32-bit {@code word1}
     */
    public int packWord1() {
        return materialId
                | (centerOccluded ? FLAG_CENTER_OCCLUDED : 0)
                | (floraSplat ? FLAG_FLORA_SPLAT : 0)
                | (biomeColorIdx << 24);
    }

    /**
     * Unpacks a {@link QuadData} from its two 32-bit words.
     *
     * @param word0 packed {@code word0}
     * @param word1 packed {@code word1}
     * @return decoded {@link QuadData}
     */
    public static QuadData unpack(int word0, int word1) {
        return new QuadData(
                word0 & 0xF,
                (word0 >>> 4) & 0xF,
                (word0 >>> 8) & 0xF,
                ((word0 >>> 12) & 0xF) + 1,
                ((word0 >>> 16) & 0xF) + 1,
                QuadDirection.fromDir((word0 >>> 20) & 0x7),
                unpackCornerAo(word0, 0),
                unpackCornerAo(word0, 1),
                unpackCornerAo(word0, 2),
                unpackCornerAo(word0, 3),
                (word0 & FLAG_BIOME_TINT) != 0,
                word1 & 0xFFFF,
                (word1 & FLAG_CENTER_OCCLUDED) != 0,
                (word1 >>> 24) & 0xFF,
                (word1 & FLAG_FLORA_SPLAT) != 0
        );
    }

    /**
     * Writes this {@link QuadData} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public void writeTo(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putInt(byteOffset + OFFSET_WORD0, packWord0());
        buf.putInt(byteOffset + OFFSET_WORD1, packWord1());
    }

    /**
     * Reads a {@link QuadData} from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf        source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link QuadData}
     */
    public static QuadData readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return unpack(buf.getInt(byteOffset + OFFSET_WORD0), buf.getInt(byteOffset + OFFSET_WORD1));
    }
}
