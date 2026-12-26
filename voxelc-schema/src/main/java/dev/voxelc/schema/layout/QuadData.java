package dev.voxelc.schema.layout;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Stream 0 greedy-meshed voxel quad ({@code QuadData}, 8 bytes, {@code uvec2}, 8-byte aligned)
 * matching Spec Section 2.2.
 *
 * @param x section-local X in {@code [0, 15]}
 * @param y section-local Y in {@code [0, 15]}
 * @param z section-local Z in {@code [0, 15]}
 * @param width quad U-extent in {@code [1, 16]} (stored as {@code width - 1})
 * @param height quad V-extent in {@code [1, 16]} (stored as {@code height - 1})
 * @param direction canonical face direction ({@code 0..5})
 * @param ao0 CCW corner 0 {@code (0, 0)} AO in {@code [0, 3]}
 * @param ao1 CCW corner 1 {@code (1, 0)} AO in {@code [0, 3]}
 * @param ao2 CCW corner 2 {@code (1, 1)} AO in {@code [0, 3]}
 * @param ao3 CCW corner 3 {@code (0, 1)} AO in {@code [0, 3]}
 * @param biomeTint whether biome tint lookup is enabled ({@code word0[31]})
 * @param materialId unsigned 16-bit index into {@code MaterialEntry[]} ({@code 0..65,535})
 * @param centerOccluded contact shadow flag ({@code word1[16]})
 * @param biomeColorIdx unsigned 8-bit index into section {@code BiomePalette} ({@code 0..255})
 * @param floraSplat whether {@code +Y} far/top-down surface flora-splat blending is enabled ({@code
 *     word1[17]})
 * @param topDrop4 4-bit sub-cell top-face drop for {@code LOD >= 1} ({@code word1[21:18]}: {@code
 *     [20:18] topDrop3 ∈ [0..7]}, {@code [21] fluidInset -0.125m})
 * @param porosityAo2 2-bit macro canopy porosity AO for {@code LOD >= 1} ({@code word1[23:22]})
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
        boolean floraSplat,
        int topDrop4,
        int porosityAo2) {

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

    /** {@code word1} bit 16: center-occluded contact shadow flag ({@code LOD 0}). */
    public static final int FLAG_CENTER_OCCLUDED = 1 << 16;

    /**
     * {@code word1} bit 16 dual-use on macro quads ({@code LOD >= 1}): applies still-water {@code
     * 0.1121 m} inset.
     */
    public static final int FLAG_MACRO_FLUID_INSET = FLAG_CENTER_OCCLUDED;

    /** {@code word1} bit 17: enables far-field / top-down {@code +Y} flora-splat blending. */
    public static final int FLAG_FLORA_SPLAT = 1 << 17;

    /**
     * {@code word1} bit 17 dual-use on horizontal macro side faces ({@code LOD >= 1}): extends
     * {@code v = 0} section floor downward skirt by 1 macro cell.
     */
    public static final int FLAG_FLOOR_SKIRT_DOWN = FLAG_FLORA_SPLAT;

    /**
     * {@code word1[21:18]} shift for 4-bit {@code 16}-step {@code topDrop4} ({@code dropBlocks *
     * (16 / cellDim)} on {@code LOD >= 1}).
     */
    public static final int TOP_DROP4_SHIFT = 18;

    /** 4-bit mask for {@code topDrop4}. */
    public static final int TOP_DROP4_MASK = 0xF;

    /**
     * {@code word1} bit 21: legacy {@code fluidInset} bit inside packed {@code topDrop4}; macro
     * fluid inset now uses {@link #FLAG_MACRO_FLUID_INSET}.
     */
    public static final int FLAG_FLUID_INSET = 1 << 21;

    /**
     * Exact vertical inset from block top for still water surfaces ({@code 1/9 + 0.001 = 0.1121111
     * m}).
     */
    public static final float FLUID_SURFACE_INSET_METERS = (1.0f / 9.0f) + 0.001f;

    /** {@code word1[23:22]} shift for 2-bit macro canopy porosity AO ({@code LOD >= 1}). */
    public static final int POROSITY_AO2_SHIFT = 22;

    /** 2-bit mask for macro canopy {@code porosityAo2}. */
    public static final int POROSITY_AO2_MASK = 0x3;

    /** Convenience constructor defaulting {@code floraSplat = false} and {@code topDrop4 = 0}. */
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
            int biomeColorIdx) {
        this(
                x,
                y,
                z,
                width,
                height,
                direction,
                ao0,
                ao1,
                ao2,
                ao3,
                biomeTint,
                materialId,
                centerOccluded,
                biomeColorIdx,
                false,
                0);
    }

    /** Convenience constructor defaulting {@code topDrop4 = 0}. */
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
            int biomeColorIdx,
            boolean floraSplat) {
        this(
                x,
                y,
                z,
                width,
                height,
                direction,
                ao0,
                ao1,
                ao2,
                ao3,
                biomeTint,
                materialId,
                centerOccluded,
                biomeColorIdx,
                floraSplat,
                0);
    }

    /** Convenience constructor defaulting {@code porosityAo2 = 0}. */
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
            int biomeColorIdx,
            boolean floraSplat,
            int topDrop4) {
        this(
                x,
                y,
                z,
                width,
                height,
                direction,
                ao0,
                ao1,
                ao2,
                ao3,
                biomeTint,
                materialId,
                centerOccluded,
                biomeColorIdx,
                floraSplat,
                topDrop4,
                0);
    }

    /**
     * Packs {@code topDrop3 ∈ [0..7]} and {@code fluidInset} ({@code -0.125m}) into 4-bit {@code
     * topDrop4}.
     */
    public static int packTopDrop4(int topDrop3, boolean fluidInset) {
        LayoutBuffers.requireRange("topDrop3", topDrop3, 0, 7);
        return (topDrop3 & 0x7) | (fluidInset ? 0x8 : 0);
    }

    /**
     * Packs integer block drop {@code dropBlocks ∈ [0..cellDim-1]} into uniform 16-step {@code
     * topDrop4} ({@code 0..15}).
     */
    public static int packScaledTopDrop4(int dropBlocks, int cellDim) {
        int clampedDim = Math.max(1, cellDim);
        int scale = Math.max(1, 16 / clampedDim);
        return Math.clamp((long) Math.max(0, dropBlocks) * scale, 0, TOP_DROP4_MASK);
    }

    /**
     * Computes exact GPU-matching macro quad top-surface drop in meters (shared SSOT across {@code
     * PixelXRayAnalyzer} and {@code MacroElevationExtractor}, matching {@code
     * v2_types.slang#evalQuadTopDropMeters} used by {@code quad_setup}/{@code blit_voxel}/{@code
     * debug_blit}).
     */
    public static double macroTopDropMeters(
            int sectionLod, boolean fine1mCells, int topDrop4, boolean macroFluidInset) {
        if (sectionLod <= 0) {
            return 0.0;
        }
        int cellShift = fine1mCells ? 0 : sectionLod;
        double lodScale = 1 << cellShift;
        return ((topDrop4 & TOP_DROP4_MASK) * lodScale * 0.0625)
                + (macroFluidInset ? FLUID_SURFACE_INSET_METERS : 0.0);
    }

    /** Validates all field ranges on construction. */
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
        LayoutBuffers.requireRange("topDrop4", topDrop4, 0, TOP_DROP4_MASK);
        LayoutBuffers.requireRange("porosityAo2", porosityAo2, 0, POROSITY_AO2_MASK);
    }

    /**
     * Packs 4 CCW corner AO values into bits {@code [7:0]} ({@code ao0(0,0), ao1(1,0), ao2(1,1),
     * ao3(0,1)}).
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
     * @param word0 packed {@code QuadData.word0}
     * @param cornerIndex corner index {@code 0..3} in CCW order
     * @return 2-bit AO value in {@code [0, 3]}
     */
    public static int unpackCornerAo(int word0, int cornerIndex) {
        LayoutBuffers.requireRange("cornerIndex", cornerIndex, 0, 3);
        return (word0 >>> (23 + cornerIndex * 2)) & 0x3;
    }

    /**
     * Extracts the 3-bit canonical {@link QuadDirection#dir()} directly from {@code word0} without
     * allocating.
     */
    public static int unpackDirectionDir(int word0) {
        return (word0 >>> 20) & 0x7;
    }

    /**
     * Packs {@code word0} directly from primitive fields without allocating a {@link QuadData}
     * instance.
     */
    public static int packWord0Raw(
            int x,
            int y,
            int z,
            int width,
            int height,
            int dir,
            int packedCornerAo,
            boolean biomeTint) {
        return (x & 0xF)
                | ((y & 0xF) << 4)
                | ((z & 0xF) << 8)
                | (((width - 1) & 0xF) << 12)
                | (((height - 1) & 0xF) << 16)
                | ((dir & 0x7) << 20)
                | ((packedCornerAo & 0xFF) << 23)
                | (biomeTint ? FLAG_BIOME_TINT : 0);
    }

    /**
     * Packs {@code word1} directly from primitive fields without allocating a {@link QuadData}
     * instance.
     */
    public static int packWord1Raw(
            int materialId,
            boolean centerOccluded,
            boolean floraSplat,
            int topDrop4,
            int biomeColorIdx) {
        return packWord1Raw(materialId, centerOccluded, floraSplat, topDrop4, 0, biomeColorIdx);
    }

    /**
     * Packs {@code word1} directly from primitive fields including macro canopy {@code porosityAo2}
     * in {@code word1[23:22]} for {@code LOD >= 1}.
     */
    public static int packWord1Raw(
            int materialId,
            boolean centerOccluded,
            boolean floraSplat,
            int topDrop4,
            int porosityAo2,
            int biomeColorIdx) {
        return (materialId & 0xFFFF)
                | (centerOccluded ? FLAG_CENTER_OCCLUDED : 0)
                | (floraSplat ? FLAG_FLORA_SPLAT : 0)
                | ((topDrop4 & TOP_DROP4_MASK) << TOP_DROP4_SHIFT)
                | ((porosityAo2 & POROSITY_AO2_MASK) << POROSITY_AO2_SHIFT)
                | ((biomeColorIdx & 0xFF) << 24);
    }

    /** Packs macro per-face {@code (sky4, blk4)} light byte into {@code word0[30:23]}. */
    public static int packMacroFaceLight(int sky4, int blk4) {
        return ((sky4 & 0xF) << 4) | (blk4 & 0xF);
    }

    /** Unpacks macro per-face {@code sky4} from {@code word0[30:27]} ({@code LOD >= 1}). */
    public static int unpackMacroSky4(int word0) {
        return (word0 >>> 27) & 0xF;
    }

    /** Unpacks macro per-face {@code blk4} from {@code word0[26:23]} ({@code LOD >= 1}). */
    public static int unpackMacroBlk4(int word0) {
        return (word0 >>> 23) & 0xF;
    }

    /** Unpacks macro canopy {@code porosityAo2} from {@code word1[23:22]} ({@code LOD >= 1}). */
    public static int unpackMacroPorosityAo2(int word1) {
        return (word1 >>> POROSITY_AO2_SHIFT) & POROSITY_AO2_MASK;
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
                | ((topDrop4 & TOP_DROP4_MASK) << TOP_DROP4_SHIFT)
                | ((porosityAo2 & POROSITY_AO2_MASK) << POROSITY_AO2_SHIFT)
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
                (word1 & FLAG_FLORA_SPLAT) != 0,
                (word1 >>> TOP_DROP4_SHIFT) & TOP_DROP4_MASK,
                (word1 >>> POROSITY_AO2_SHIFT) & POROSITY_AO2_MASK);
    }

    /**
     * Writes this {@link QuadData} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf target little-endian buffer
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
     * @param buf source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link QuadData}
     */
    public static QuadData readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return unpack(buf.getInt(byteOffset + OFFSET_WORD0), buf.getInt(byteOffset + OFFSET_WORD1));
    }
}
