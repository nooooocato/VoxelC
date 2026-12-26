package dev.voxelc.core.layout;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.schema.layout.LayoutBuffers;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code MaterialEntry} binary layout (32 bytes, 16-byte aligned, {@code std430}) with unified
 * dual-tier texture handles and packed animation/macro-mask indirection.
 */
public final class MaterialEntryLayout {

    /** Size in bytes of one {@code MaterialEntry} struct. */
    public static final int BYTE_SIZE = 32;

    /** Alignment in bytes of {@code MaterialEntry}. */
    public static final int ALIGNMENT = 16;

    /** Maximum material table entries ({@code 65,536}, 2 MiB total). */
    public static final int MAX_ENTRIES = 65_536;

    /** Maximum Tier A texture array pools per descriptor array ({@code 64}). */
    public static final int MAX_TIER_A_POOLS = 64;

    /**
     * Bit 31 flag in {@code colorTexHandle} / {@code alphaTexHandle} selecting Tier B {@code
     * g_Tex2D}.
     */
    public static final int TIER_B_FLAG = 0x80000000;

    /** Compile-time constant Tier B handle targeting slot 0 ({@code uBlockAtlas}). */
    public static final int TIER_B_BLOCK_ATLAS_HANDLE = TIER_B_FLAG;

    /** Sentinel {@code alphaTexHandle} indicating no standalone alpha texture. */
    public static final int ALPHA_HANDLE_NONE = 0xFFFFFFFF;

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

    /**
     * Offset of {@code uint colorTexHandle} (4B: {@code [31] isTierB, [30] reserved(0), [29:24]
     * poolId, [23:0] layer/slot}).
     */
    public static final int OFFSET_COLOR_TEX_HANDLE = 20;

    /**
     * Offset of {@code uint alphaTexHandle} (4B: {@code 0xFFFFFFFF = none}, else same encoding).
     */
    public static final int OFFSET_ALPHA_TEX_HANDLE = 24;

    /** Offset of {@code uint animAndMacroId} (4B: {@code [15:0] animSlot, [31:16] macroMaskId}). */
    public static final int OFFSET_ANIM_AND_MACRO_ID = 28;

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

    /** {@code flags[15:8]} material class 0: default opaque/cutout/general material. */
    public static final int MAT_CLASS_DEFAULT = 0;

    /**
     * {@code flags[15:8]} material class 1: water fluid surface ({@code LOD 1..3} optical tagging).
     */
    public static final int MAT_CLASS_WATER = 1;

    /**
     * {@code flags[15:8]} material class 2: glass shell surface ({@code LOD 1} Stream-0 optical
     * tagging).
     */
    public static final int MAT_CLASS_GLASS = 2;

    /**
     * {@code flags[15:8]} material class 3: foliage canopy/cutout leaves ({@code K3a} porosity AO
     * matching).
     */
    public static final int MAT_CLASS_FOLIAGE = 3;

    private MaterialEntryLayout() {}

    /**
     * Immutable CPU mirror of the 32-byte {@code MaterialEntry} GPU struct.
     *
     * @param variantOffset start index in {@code MaterialVariant[]}
     * @param variantCount number of variants
     * @param tintType tint classification ({@code 0..6})
     * @param flags packed flags ({@code [0]} emissive, {@code [1]} doubleSided, {@code [3:2]}
     *     alphaCutoffMode, {@code [7:4]} lightEmission, {@code [15:8]} pbrMaterialClass)
     * @param overlayMatId secondary overlay material ID ({@code 0 = none})
     * @param colorTexHandle packed Tier A/B color texture handle
     * @param alphaTexHandle packed Tier A/B alpha texture handle ({@code 0xFFFFFFFF = none})
     * @param animAndMacroId {@code [15:0]} 1-based {@code animSlot} ({@code 0 = static}), {@code
     *     [31:16]} 1-based {@code macroMaskId} ({@code 0 = none})
     */
    public record MaterialEntry(
            int variantOffset,
            int variantCount,
            int tintType,
            int flags,
            int overlayMatId,
            PackedTextureHandle colorTexHandle,
            PackedTextureHandle alphaTexHandle,
            int animAndMacroId) {
        public MaterialEntry {
            Objects.requireNonNull(colorTexHandle, "colorTexHandle").requireColorHandle();
            Objects.requireNonNull(alphaTexHandle, "alphaTexHandle");
        }
    }

    /**
     * Packs a Tier A {@code Sampler2DArray} handle: {@code [31]=0, [30]=0 (reserved),
     * [29:24]=arrayPoolId, [23:0]=baseLayer}.
     *
     * @param arrayPoolId pool index in {@code [0, 63]}
     * @param baseLayer base layer index in {@code [0, 16_777_215]}
     * @return packed 32-bit Tier A texture handle
     */
    public static int packTierAHandle(int arrayPoolId, int baseLayer) {
        return PackedTextureHandle.tierA(arrayPoolId, baseLayer).wireBits();
    }

    /**
     * Packs a Tier B {@code Sampler2D} handle: {@code [31]=1, [30:24]=0, [23:0]=bindlessSlot}.
     *
     * @param bindlessSlot bindless slot index ({@code 0 = uBlockAtlas}, {@code 1..4095 = g_Tex2D})
     * @return packed 32-bit Tier B texture handle
     */
    public static int packTierBHandle(int bindlessSlot) {
        return PackedTextureHandle.tierB(bindlessSlot).wireBits();
    }

    /**
     * @param handle packed texture handle @return {@code true} if handle targets Tier B {@code
     *     g_Tex2D}.
     */
    public static boolean isTierBHandle(int handle) {
        return (handle & TIER_B_FLAG) != 0;
    }

    /**
     * @param handle Tier A handle @return pool index in {@code [0, 63]}.
     */
    public static int tierAPoolId(int handle) {
        return (handle >>> 24) & 0x3F;
    }

    /**
     * @param handle Tier A handle @return base layer index in {@code [0, 16_777_215]}.
     */
    public static int tierABaseLayer(int handle) {
        return handle & 0x00FF_FFFF;
    }

    /**
     * @param handle Tier B handle @return bindless slot index in {@code [0, 16_777_215]}.
     */
    public static int tierBBindlessSlot(int handle) {
        return handle & 0x00FF_FFFF;
    }

    /**
     * Packs {@code animAndMacroId}: {@code [15:0]=animSlot}, {@code [31:16]=macroMaskId}.
     *
     * @param animSlot 1-based animation slot ({@code 0 = static})
     * @param macroMaskId 1-based macro-block mask ID ({@code 0 = none})
     * @return packed 32-bit word
     */
    public static int packAnimAndMacroId(int animSlot, int macroMaskId) {
        LayoutBuffers.requireRange("animSlot", animSlot, 0, 0xFFFF);
        LayoutBuffers.requireRange("macroMaskId", macroMaskId, 0, 0xFFFF);
        return (animSlot & 0xFFFF) | ((macroMaskId & 0xFFFF) << 16);
    }

    /**
     * @param animAndMacroId packed word @return 1-based animation slot ({@code 0 = static}).
     */
    public static int animSlot(int animAndMacroId) {
        return animAndMacroId & 0xFFFF;
    }

    /**
     * @param animAndMacroId packed word @return 1-based macro-block mask ID ({@code 0 = none}).
     */
    public static int macroMaskId(int animAndMacroId) {
        return (animAndMacroId >>> 16) & 0xFFFF;
    }

    /**
     * Packs {@code MaterialEntry.flags}.
     *
     * @param emissive emissive bit
     * @param doubleSided double-sided bit
     * @param alphaCutoffMode alpha cutoff mode in {@code [0, 3]}
     * @param pbrMaterialClass LabPBR material class in {@code [0, 255]}
     * @return packed 32-bit flags word
     */
    public static int packFlags(
            boolean emissive, boolean doubleSided, int alphaCutoffMode, int pbrMaterialClass) {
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
            int lightEmission) {
        LayoutBuffers.requireRange("alphaCutoffMode", alphaCutoffMode, 0, 3);
        LayoutBuffers.requireRange("pbrMaterialClass", pbrMaterialClass, 0, 255);
        LayoutBuffers.requireRange("lightEmission", lightEmission, 0, 15);
        return (emissive ? FLAG_EMISSIVE : 0)
                | (doubleSided ? FLAG_DOUBLE_SIDED : 0)
                | (alphaCutoffMode << 2)
                | ((lightEmission & 0xF) << 4)
                | (pbrMaterialClass << 8);
    }

    /**
     * @param flags packed flags @return intrinsic block light emission in {@code [0, 15]}.
     */
    public static int lightEmission(int flags) {
        return (flags >>> 4) & 0xF;
    }

    /**
     * @param flags packed flags @return {@code true} if emissive.
     */
    public static boolean isEmissive(int flags) {
        return (flags & FLAG_EMISSIVE) != 0;
    }

    /**
     * @param flags packed flags @return {@code true} if double-sided.
     */
    public static boolean isDoubleSided(int flags) {
        return (flags & FLAG_DOUBLE_SIDED) != 0;
    }

    /**
     * @param flags packed flags @return alpha cutoff mode in {@code [0, 3]}.
     */
    public static int alphaCutoffMode(int flags) {
        return (flags >>> 2) & 0x3;
    }

    /**
     * @param flags packed flags @return PBR material class in {@code [0, 255]}.
     */
    public static int pbrMaterialClass(int flags) {
        return (flags >>> 8) & 0xFF;
    }

    /**
     * Writes a {@link MaterialEntry} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param entry material entry to serialize
     * @param buf target little-endian buffer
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
        buf.putInt(byteOffset + OFFSET_COLOR_TEX_HANDLE, entry.colorTexHandle().wireBits());
        buf.putInt(byteOffset + OFFSET_ALPHA_TEX_HANDLE, entry.alphaTexHandle().wireBits());
        buf.putInt(byteOffset + OFFSET_ANIM_AND_MACRO_ID, entry.animAndMacroId());
    }

    /**
     * Reads a {@link MaterialEntry} from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf source little-endian buffer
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
                PackedTextureHandle.fromWireBits(buf.getInt(byteOffset + OFFSET_COLOR_TEX_HANDLE)),
                PackedTextureHandle.fromWireBits(buf.getInt(byteOffset + OFFSET_ALPHA_TEX_HANDLE)),
                buf.getInt(byteOffset + OFFSET_ANIM_AND_MACRO_ID));
    }
}
