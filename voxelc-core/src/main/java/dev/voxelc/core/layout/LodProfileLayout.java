package dev.voxelc.core.layout;

import dev.voxelc.api.ControlHostBridge;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code LodProfileGpu} binary layout (32 bytes = {@code 2 x uvec4}, 16-byte aligned,
 * {@code std430 ArrayStride = 32}) backing the 16-profile data-driven Micro-LOD GPU table (512B).
 */
public final class LodProfileLayout {

    /** Size in bytes of one {@code LodProfileGpu} entry. */
    public static final int BYTE_SIZE = 32;
    /** Alignment in bytes of {@code LodProfileGpu}. */
    public static final int ALIGNMENT = 16;
    /** Fixed number of addressable 4-bit Micro-LOD profiles ({@code 0..15}). */
    public static final int MAX_PROFILES = 16;
    /** Total GPU buffer size in bytes for the full 16-profile table ({@code 512B}). */
    public static final int TABLE_BYTE_SIZE = BYTE_SIZE * MAX_PROFILES;

    /** Action bit 0: profile is enabled. */
    public static final int ACTION_ENABLED = 1 << 0;
    /** Action bit 1: block-coherent deterministic shell/distance cull. */
    public static final int ACTION_SHELL_CULL = 1 << 1;
    /** Action bit 2: multi-plane collapse ({@code cross 2->1} or {@code crop # 4->2->1}). */
    public static final int ACTION_PLANE_COLLAPSE = 1 << 2;
    /** Action bit 3: X/Y/Z 1D continuous chain stride-stretch decimation. */
    public static final int ACTION_CHAIN_STRETCH = 1 << 3;
    /** Action bit 4: promote {@code CUTOUT} quad to {@code OPAQUE}. */
    public static final int ACTION_SOLIDIFY_OPAQUE = 1 << 4;
    /** Action bit 5: enable alpha-hole RGB fallback in {@code shading_common}. */
    public static final int ACTION_HOLE_RGB_FALLBACK = 1 << 5;
    /** Action bit 6: smooth S-curve far-distance cull. */
    public static final int ACTION_FAR_CULL = 1 << 6;
    /** Action bit 7: post-clip sub-pixel area cull ({@code pixelArea <= subpixelMaxPx}). */
    public static final int ACTION_SUBPIXEL_CULL = 1 << 7;
    /** Action bit 8: promote {@code TRANSLUCENT} (Bin 1) to {@code OPAQUE} (Bin 0) at extreme range. */
    public static final int ACTION_TRANSLUCENT_TO_OPAQUE = 1 << 8;

    /** Plane collapse mode 0: disabled. */
    public static final int PLANE_COLLAPSE_NONE = 0;
    /** Plane collapse mode 1: diagonal cross/X plants ({@code 2 -> 1 -> 0}). */
    public static final int PLANE_COLLAPSE_CROSS = 1;
    /** Plane collapse mode 2: crop {@code #} 4-plane grid ({@code 4 -> 2 -> 1 -> 0}). */
    public static final int PLANE_COLLAPSE_CROP_GRID = 2;
    /** Plane collapse mode 3: emissive multi-plane ({@code N -> 2 -> 1}, never fully culled). */
    public static final int PLANE_COLLAPSE_MULTIPLANE = 3;

    /** Default vertical elevation gain byte ({@code min=0.90, max=1.30}). */
    public static final int DEFAULT_VERTICAL_GAIN = packVerticalGain(0.90f, 1.30f);

    private LodProfileLayout() {
    }

    /**
     * Immutable CPU mirror of the 32-byte {@code LodProfileGpu} struct.
     *
     * @param actionFlags        bitmask of {@code ACTION_*} flags
     * @param stageDistances     packed {@code uint8x4(stage1Dist, stage2Dist, stage3Dist, farCullDist)}
     * @param promoteAndCull     packed {@code uint8x4(solidifyDist, subpixelMaxPx, ditherHalfBand, verticalGain)}
     * @param chainDistances     packed {@code uint8x4(chainLod1Dist, chainLod2Dist, chainFarDist, reserved)}
     * @param planeCollapseMode  {@code PLANE_COLLAPSE_*} mode
     * @param extraFlags         profile-specific modifier flags
     * @param reserved0          reserved zero word
     * @param reserved1          reserved zero word
     */
    public record LodProfileGpu(
            int actionFlags,
            int stageDistances,
            int promoteAndCull,
            int chainDistances,
            int planeCollapseMode,
            int extraFlags,
            int reserved0,
            int reserved1
    ) {
        /** Disabled / Protected no-op profile. */
        public static final LodProfileGpu PROTECTED = new LodProfileGpu(0, 0, 0, 0, 0, 0, 0, 0);
    }

    /** Packs four {@code uint8} values ({@code 0..255}) into one little-endian {@code uint32}. */
    public static int packUint8x4(int b0, int b1, int b2, int b3) {
        LayoutBuffers.requireRange("b0", b0, 0, 0xFF);
        LayoutBuffers.requireRange("b1", b1, 0, 0xFF);
        LayoutBuffers.requireRange("b2", b2, 0, 0xFF);
        LayoutBuffers.requireRange("b3", b3, 0, 0xFF);
        return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
    }

    /**
     * Packs vertical elevation gain endpoints into one {@code uint8}:
     * low nibble = {@code round(minGain * 10)} ({@code 0..15}), high nibble = {@code round(maxGain * 10)} ({@code 0..15}).
     */
    public static int packVerticalGain(float minGain, float maxGain) {
        int lo = Math.clamp(Math.round(minGain * 10.0f), 1, 15);
        int hi = Math.clamp(Math.round(maxGain * 10.0f), lo, 15);
        return lo | (hi << 4);
    }

    /** Writes one 32-byte {@link LodProfileGpu} entry at {@code byteOffset}. */
    public static void writeTo(LodProfileGpu p, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(p, "profile");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putInt(byteOffset, p.actionFlags());
        buf.putInt(byteOffset + 4, p.stageDistances());
        buf.putInt(byteOffset + 8, p.promoteAndCull());
        buf.putInt(byteOffset + 12, p.chainDistances());
        buf.putInt(byteOffset + 16, p.planeCollapseMode());
        buf.putInt(byteOffset + 20, p.extraFlags());
        buf.putInt(byteOffset + 24, p.reserved0());
        buf.putInt(byteOffset + 28, p.reserved1());
    }

    /** Reads one 32-byte {@link LodProfileGpu} entry from {@code byteOffset}. */
    public static LodProfileGpu readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new LodProfileGpu(
                buf.getInt(byteOffset),
                buf.getInt(byteOffset + 4),
                buf.getInt(byteOffset + 8),
                buf.getInt(byteOffset + 12),
                buf.getInt(byteOffset + 16),
                buf.getInt(byteOffset + 20),
                buf.getInt(byteOffset + 24),
                buf.getInt(byteOffset + 28)
        );
    }

    /** Writes a full 16-entry {@link LodProfileGpu} table (512B) at {@code byteOffset}. */
    public static void writeTable(LodProfileGpu[] table, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(table, "table");
        if (table.length != MAX_PROFILES) {
            throw new IllegalArgumentException("Expected " + MAX_PROFILES + " profiles, got " + table.length);
        }
        LayoutBuffers.requireWritable(buf, byteOffset, TABLE_BYTE_SIZE);
        for (int i = 0; i < MAX_PROFILES; i++) {
            LodProfileGpu entry = table[i] != null ? table[i] : LodProfileGpu.PROTECTED;
            writeTo(entry, buf, byteOffset + i * BYTE_SIZE);
        }
    }

    /**
     * Builds the default 16-profile Micro-LOD GPU table aligned with built-in Cutout LOD defaults.
     *
     * @return fresh 16-element {@link LodProfileGpu} array
     */
    public static LodProfileGpu[] defaultTable() {
        LodProfileGpu[] table = new LodProfileGpu[MAX_PROFILES];
        for (int i = 0; i < MAX_PROFILES; i++) {
            table[i] = LodProfileGpu.PROTECTED;
        }
        int s1 = ControlHostBridge.DEFAULT_CUTOUT_LOD_SHELL1_MAX_DIST;
        int s2 = ControlHostBridge.DEFAULT_CUTOUT_LOD_SHELL2_MAX_DIST;
        int s3 = ControlHostBridge.DEFAULT_CUTOUT_LOD_SHELL3_MAX_DIST;
        int cl = ControlHostBridge.DEFAULT_CUTOUT_LOD_CLUTTER_MAX_DIST;
        int promoPx = ControlHostBridge.DEFAULT_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS;
        int overlayPx = ControlHostBridge.DEFAULT_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS;
        int dither = FrameUniformsLayout.DEFAULT_DITHER_HALF_BAND_METERS;

        // 1: leaves_shell_0
        table[GeneralQuadLayout.CUTOUT_LOD_SHELL_0] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_SOLIDIFY_OPAQUE | ACTION_HOLE_RGB_FALLBACK,
                packUint8x4(0, 0, 0, 0),
                packUint8x4(Math.min(255, Math.round(s1 * 1.5f)), promoPx, dither, DEFAULT_VERTICAL_GAIN),
                0, PLANE_COLLAPSE_NONE, 0, 0, 0);
        // 2: leaves_shell_1
        table[GeneralQuadLayout.CUTOUT_LOD_SHELL_1] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_SHELL_CULL | ACTION_SOLIDIFY_OPAQUE | ACTION_HOLE_RGB_FALLBACK,
                packUint8x4(Math.min(255, Math.round(s1 * 1.5f) + 4), 0, 0, 0),
                packUint8x4(Math.max(8, s2 - 4), promoPx, dither, DEFAULT_VERTICAL_GAIN),
                0, PLANE_COLLAPSE_NONE, 0, 0, 0);
        // 3: leaves_shell_2
        table[GeneralQuadLayout.CUTOUT_LOD_SHELL_2] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_SHELL_CULL,
                packUint8x4(s2, 0, 0, 0),
                packUint8x4(0, 0, dither, DEFAULT_VERTICAL_GAIN),
                0, PLANE_COLLAPSE_NONE, 0, 0, 0);
        // 4: leaves_shell_3
        table[GeneralQuadLayout.CUTOUT_LOD_SHELL_3] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_SHELL_CULL,
                packUint8x4(s3, 0, 0, 0),
                packUint8x4(0, 0, dither, DEFAULT_VERTICAL_GAIN),
                0, PLANE_COLLAPSE_NONE, 0, 0, 0);
        // 5: cross_plant (2->1->0)
        table[GeneralQuadLayout.CUTOUT_LOD_CLUTTER] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_PLANE_COLLAPSE | ACTION_FAR_CULL,
                packUint8x4(Math.round(cl * 0.72f), 0, 0, Math.min(255, Math.round(cl * 1.65f))),
                packUint8x4(0, 0, dither, DEFAULT_VERTICAL_GAIN),
                0, PLANE_COLLAPSE_CROSS, 0, 0, 0);
        // 6: chain_1d (X/Y/Z stride 2 -> stride 4 -> far cull)
        table[GeneralQuadLayout.CUTOUT_LOD_VINE] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_CHAIN_STRETCH | ACTION_FAR_CULL,
                packUint8x4(0, 0, 0, 0),
                packUint8x4(0, 0, dither, DEFAULT_VERTICAL_GAIN),
                packUint8x4(Math.round(cl * 0.65f), Math.round(cl * 1.25f), Math.min(255, Math.round(cl * 2.8f)), 0),
                PLANE_COLLAPSE_NONE, 0, 0, 0);
        // 7: single_face overlay (sub-pixel cull)
        table[GeneralQuadLayout.CUTOUT_LOD_OVERLAY] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_SUBPIXEL_CULL,
                0,
                packUint8x4(0, overlayPx, dither, DEFAULT_VERTICAL_GAIN),
                0, PLANE_COLLAPSE_NONE, 0, 0, 0);
        // 8: crop_grid (# 4->2->1->0)
        table[GeneralQuadLayout.LOD_PROFILE_CROP_GRID] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_PLANE_COLLAPSE | ACTION_FAR_CULL,
                packUint8x4(28, 52, 0, 88),
                packUint8x4(0, 0, dither, DEFAULT_VERTICAL_GAIN),
                0, PLANE_COLLAPSE_CROP_GRID, 0, 0, 0);
        // 9: clear_glass_inner (multi-layer inner shell mid-distance cull; outer stays protected)
        table[GeneralQuadLayout.LOD_PROFILE_CLEAR_GLASS_INNER] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_SHELL_CULL,
                packUint8x4(48, 0, 0, 0),
                packUint8x4(0, 0, dither, DEFAULT_VERTICAL_GAIN),
                0, PLANE_COLLAPSE_NONE, 0, 0, 0);
        // 10: stained_glass_outer (extreme far / sub-pixel Bin 1 -> Bin 0 solidification)
        table[GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_TRANSLUCENT_TO_OPAQUE,
                0,
                packUint8x4(140, 4, dither, DEFAULT_VERTICAL_GAIN),
                0, PLANE_COLLAPSE_NONE, 0, 0, 0);
        // 11: stained_glass_inner (multi-layer stained glass inner shell mid-distance cull)
        table[GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_INNER] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_SHELL_CULL,
                packUint8x4(48, 0, 0, 0),
                packUint8x4(0, 0, dither, DEFAULT_VERTICAL_GAIN),
                0, PLANE_COLLAPSE_NONE, 0, 0, 0);
        // 12: cross_chain_1d (sugar cane, weeping/twisting vines: cross 2->1 + Y-chain stride 2->4 + far cull)
        table[GeneralQuadLayout.LOD_PROFILE_CROSS_CHAIN_1D] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_PLANE_COLLAPSE | ACTION_CHAIN_STRETCH | ACTION_FAR_CULL,
                packUint8x4(Math.round(cl * 0.72f), 0, 0, Math.min(255, Math.round(cl * 2.2f))),
                packUint8x4(0, 0, dither, DEFAULT_VERTICAL_GAIN),
                packUint8x4(Math.round(cl * 0.65f), Math.round(cl * 1.25f), Math.min(255, Math.round(cl * 2.2f)), 0),
                PLANE_COLLAPSE_CROSS, 0, 0, 0);
        // 13: fluid_water (extreme far / sub-pixel Bin 1 -> Bin 0 solidification)
        table[GeneralQuadLayout.LOD_PROFILE_FLUID_WATER] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_TRANSLUCENT_TO_OPAQUE,
                0,
                packUint8x4(160, 2, dither, DEFAULT_VERTICAL_GAIN),
                0, PLANE_COLLAPSE_NONE, 0, 0, 0);
        // 14: emissive_multiplane (fire / soul fire: progressive plane reduction N->2->1, never fully culled)
        table[GeneralQuadLayout.LOD_PROFILE_EMISSIVE_MULTIPLANE] = new LodProfileGpu(
                ACTION_ENABLED | ACTION_PLANE_COLLAPSE,
                packUint8x4(36, 68, 0, 0),
                packUint8x4(0, 0, dither, DEFAULT_VERTICAL_GAIN),
                0, PLANE_COLLAPSE_MULTIPLANE, 0, 0, 0);
        return table;
    }
}
