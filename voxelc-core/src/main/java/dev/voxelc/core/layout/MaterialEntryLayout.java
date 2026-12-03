package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code MaterialEntry} binary layout (32 bytes, 16-byte aligned, {@code std430}) matching Spec Section 2.6.
 */
public final class MaterialEntryLayout {

    /** Size in bytes of one {@code MaterialEntry} struct. */
    public static final int BYTE_SIZE = 32;
    /** Alignment in bytes of {@code MaterialEntry}. */
    public static final int ALIGNMENT = 16;
    /** Maximum material table entries ({@code 65,536}, 2 MiB total). */
    public static final int MAX_ENTRIES = 65_536;

    /** Offset of {@code uint variantOffset} (4B). */
    public static final int OFFSET_VARIANT_OFFSET = 0;
    /** Offset of {@code uint variantCount} (4B). */
    public static final int OFFSET_VARIANT_COUNT = 4;
    /** Offset of {@code uint tintType} (4B). */
    public static final int OFFSET_TINT_TYPE = 8;
    /** Offset of {@code uint flags} (4B). */
    public static final int OFFSET_FLAGS = 12;
    /** Offset of {@code uint overlayMatId} (4B, {@code 0 = none}). */
    public static final int OFFSET_OVERLAY_MAT_ID = 16;
    /** Offset of {@code uint textureSlot} (4B, {@code 0 = uBlockAtlas}). */
    public static final int OFFSET_TEXTURE_SLOT = 20;
    /** Offset of {@code uint animSlot} (4B, {@code 0 = static}). */
    public static final int OFFSET_ANIM_SLOT = 24;
    /** Offset of {@code uint cutoutMaskId} (4B, {@code 0 = none}). */
    public static final int OFFSET_CUTOUT_MASK_ID = 28;

    /** Tint type 0: no biome tint. */
    public static final int TINT_NONE = 0;
    /** Tint type 1: grass biome tint. */
    public static final int TINT_GRASS = 1;
    /** Tint type 2: foliage biome tint. */
    public static final int TINT_FOLIAGE = 2;
    /** Tint type 3: dry foliage biome tint. */
    public static final int TINT_DRY_FOLIAGE = 3;
    /** Tint type 4: water biome tint. */
    public static final int TINT_WATER = 4;
    /** Tint type 5: constant tint. */
    public static final int TINT_CONSTANT = 5;
    /** Tint type 6: dual-layer grass side overlay tint. */
    public static final int TINT_GRASS_SIDE = 6;

    /** {@code flags[0]}: emissive material. */
    public static final int FLAG_EMISSIVE = 1 << 0;
    /** {@code flags[1]}: double-sided material. */
    public static final int FLAG_DOUBLE_SIDED = 1 << 1;

    private MaterialEntryLayout() {
    }

    /**
     * Immutable CPU mirror of the 32-byte {@code MaterialEntry} GPU struct.
     *
     * @param variantOffset start index in {@code MaterialVariant[]}
     * @param variantCount  number of variants
     * @param tintType      tint classification ({@code 0..6})
     * @param flags         packed flags ({@code [0]} emissive, {@code [1]} doubleSided,
     *                      {@code [3:2]} alphaCutoffMode, {@code [7:4]} lightEmission,
     *                      {@code [15:8]} pbrMaterialClass)
     * @param overlayMatId  secondary overlay material ID ({@code 0 = none})
     * @param textureSlot   bindless texture slot ({@code 0 = uBlockAtlas})
     * @param animSlot      1-based dynamic animation slot ({@code 0 = static})
     * @param cutoutMaskId  1-based {@code CutoutAlphaMask} ID ({@code 0 = none})
     */
    public record MaterialEntry(
            int variantOffset,
            int variantCount,
            int tintType,
            int flags,
            int overlayMatId,
            int textureSlot,
            int animSlot,
            int cutoutMaskId
    ) {
    }

    /**
     * Packs {@code MaterialEntry.flags}.
     *
     * @param emissive         emissive bit
     * @param doubleSided      double-sided bit
     * @param alphaCutoffMode  alpha cutoff mode in {@code [0, 3]}
     * @param pbrMaterialClass LabPBR material class in {@code [0, 255]}
     * @return packed 32-bit flags word
     */
    public static int packFlags(
            boolean emissive,
            boolean doubleSided,
            int alphaCutoffMode,
            int pbrMaterialClass
    ) {
        return packFlags(emissive, doubleSided, alphaCutoffMode, pbrMaterialClass, 0);
    }

    /**
     * Packs {@code MaterialEntry.flags} including intrinsic block light emission ({@code [7:4]}).
     */
    public static int packFlags(
            boolean emissive,
            boolean doubleSided,
            int alphaCutoffMode,
            int pbrMaterialClass,
            int lightEmission
    ) {
        LayoutBuffers.requireRange("alphaCutoffMode", alphaCutoffMode, 0, 3);
        LayoutBuffers.requireRange("pbrMaterialClass", pbrMaterialClass, 0, 255);
        LayoutBuffers.requireRange("lightEmission", lightEmission, 0, 15);
        return (emissive ? FLAG_EMISSIVE : 0)
                | (doubleSided ? FLAG_DOUBLE_SIDED : 0)
                | (alphaCutoffMode << 2)
                | ((lightEmission & 0xF) << 4)
                | (pbrMaterialClass << 8);
    }

    /** @param flags packed flags @return intrinsic block light emission in {@code [0, 15]}. */
    public static int lightEmission(int flags) {
        return (flags >>> 4) & 0xF;
    }

    /** @param flags packed flags @return {@code true} if emissive. */
    public static boolean isEmissive(int flags) {
        return (flags & FLAG_EMISSIVE) != 0;
    }

    /** @param flags packed flags @return {@code true} if double-sided. */
    public static boolean isDoubleSided(int flags) {
        return (flags & FLAG_DOUBLE_SIDED) != 0;
    }

    /** @param flags packed flags @return alpha cutoff mode in {@code [0, 3]}. */
    public static int alphaCutoffMode(int flags) {
        return (flags >>> 2) & 0x3;
    }

    /** @param flags packed flags @return PBR material class in {@code [0, 255]}. */
    public static int pbrMaterialClass(int flags) {
        return (flags >>> 8) & 0xFF;
    }

    /**
     * Writes a {@link MaterialEntry} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param entry      material entry to serialize
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(MaterialEntry entry, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(entry, "entry");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putInt(byteOffset + OFFSET_VARIANT_OFFSET, entry.variantOffset());
        buf.putInt(byteOffset + OFFSET_VARIANT_COUNT, entry.variantCount());
        buf.putInt(byteOffset + OFFSET_TINT_TYPE, entry.tintType());
        buf.putInt(byteOffset + OFFSET_FLAGS, entry.flags());
        buf.putInt(byteOffset + OFFSET_OVERLAY_MAT_ID, entry.overlayMatId());
        buf.putInt(byteOffset + OFFSET_TEXTURE_SLOT, entry.textureSlot());
        buf.putInt(byteOffset + OFFSET_ANIM_SLOT, entry.animSlot());
        buf.putInt(byteOffset + OFFSET_CUTOUT_MASK_ID, entry.cutoutMaskId());
    }

    /**
     * Reads a {@link MaterialEntry} from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf        source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link MaterialEntry}
     */
    public static MaterialEntry readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new MaterialEntry(
                buf.getInt(byteOffset + OFFSET_VARIANT_OFFSET),
                buf.getInt(byteOffset + OFFSET_VARIANT_COUNT),
                buf.getInt(byteOffset + OFFSET_TINT_TYPE),
                buf.getInt(byteOffset + OFFSET_FLAGS),
                buf.getInt(byteOffset + OFFSET_OVERLAY_MAT_ID),
                buf.getInt(byteOffset + OFFSET_TEXTURE_SLOT),
                buf.getInt(byteOffset + OFFSET_ANIM_SLOT),
                buf.getInt(byteOffset + OFFSET_CUTOUT_MASK_ID)
        );
    }
}
