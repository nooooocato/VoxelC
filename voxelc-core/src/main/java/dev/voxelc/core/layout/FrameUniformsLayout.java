package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * {@code FrameUniforms} uniform buffer layout (272 bytes = 17x {@code vec4}, 16-byte aligned,
 * column-major matrix) matching Spec Sections 2.7 and 5.2.
 *
 * <p>{@code tuningParams} (offset 256) was appended under an explicit, user-approved one-off
 * deviation from the frozen-layout rule so device-adaptive parameters are runtime-adjustable
 * without recompiling shaders. Canonical GPU declaration is {@code StructuredBuffer<FrameUniforms>}
 * (std430), so only this struct's own {@code ArrayStride} changes from 256 to 272.
 */
public final class FrameUniformsLayout {

    /** Size in bytes of {@code FrameUniforms}. */
    public static final int BYTE_SIZE = 272;
    /** Alignment in bytes of {@code FrameUniforms}. */
    public static final int ALIGNMENT = 16;

    /** Unified maximum raster/setup quad ceiling across config, solver, uniforms, and buffers. */
    public static final int MAX_RASTER_QUADS = 4_194_304;
    /** Unified hard resident section ceiling enforced by 14-bit {@link PrimId#ownerSlot}. */
    public static final int MAX_RESIDENT_SECTIONS = PrimId.MAX_RESIDENT_SECTIONS;
    /** Locked screen-space tile dimension (32x32 pixels). */
    public static final int TILE_SIZE = 32;
    /** Default axial backface-cull margin for view bobbing. */
    public static final float DEFAULT_BOB_MARGIN = 0.15f;
    /** Reference Y-axis focal length {@code P[1][1] = 1 / tan(70 deg / 2)} at vanilla 70° FOV. */
    public static final float REFERENCE_FOCAL_P11 = (float) (1.0 / Math.tan(Math.toRadians(35.0)));
    /** Minimum FOV focal-length gain clamp (prevents foot-level clutter culling at wide FOV). */
    public static final float MIN_LOD_FOCAL_GAIN = 0.75f;
    /** Maximum FOV focal-length gain clamp (covers spyglass ~10x-16x zoom cleanly). */
    public static final float MAX_LOD_FOCAL_GAIN = 16.0f;

    /** Offset of column-major {@code float4x4 camRelViewProj} (64B). */
    public static final int OFFSET_CAM_REL_VIEW_PROJ = 0;
    /** Offset of {@code float4[6] frustumPlanes} (96B). */
    public static final int OFFSET_FRUSTUM_PLANES = 64;
    /** Offset of {@code int4 camSectionAndSlots} (16B). */
    public static final int OFFSET_CAM_SECTION_AND_SLOTS = 160;
    /** Offset of {@code float4 camFracAndMaxDist} (16B). */
    public static final int OFFSET_CAM_FRAC_AND_MAX_DIST = 176;
    /** Offset of {@code uint4 viewportAndTiles} (16B). */
    public static final int OFFSET_VIEWPORT_AND_TILES = 192;
    /** Offset of {@code uint4 binAndDebug} (16B). */
    public static final int OFFSET_BIN_AND_DEBUG = 208;
    /** Offset of {@code float4 timingAndClip} (16B). */
    public static final int OFFSET_TIMING_AND_CLIP = 224;
    /** Offset of {@code uint4 hiZParams} (16B; Phase 2 patches offset 240 in-place). */
    public static final int OFFSET_HIZ_PARAMS = 240;
    /** Offset of {@code uint4 tuningParams} (16B): runtime device-adaptive thresholds. */
    public static final int OFFSET_TUNING_PARAMS = 256;

    /** Upper bound for a micro-quad pixel threshold; the largest GPU profile caps at 64. */
    public static final int MICRO_THRESHOLD_MAX = 0xFF;
    /** Maximum representable {@code heavyTileChunkQuads} value ({@code 2^16 - 1}). */
    public static final int HEAVY_TILE_CHUNK_MAX = 0xFFFF;
    /** Upper bound for each {@code uint8} field packed into {@code tuningParams.zw}. */
    public static final int CUTOUT_PARAM_MAX = 0xFF;

    /** Cutout LOD master enable bit inside {@code lodFlags} ({@code tuningParams.w[31:24]}). */
    public static final int CUTOUT_LOD_FLAG_ENABLED = 1 << 0;
    /** Cutout LOD distance culling enable bit inside {@code lodFlags}. */
    public static final int CUTOUT_LOD_FLAG_DISTANCE_CULL = 1 << 1;
    /** Cutout LOD opaque promotion enable bit inside {@code lodFlags}. */
    public static final int CUTOUT_LOD_FLAG_OPAQUE_PROMO = 1 << 2;
    /** Cutout LOD solid-backed overlay culling enable bit inside {@code lodFlags}. */
    public static final int CUTOUT_LOD_FLAG_OVERLAY_CULL = 1 << 3;
    /** Enables all Cutout LOD features in {@code lodFlags}. */
    public static final int CUTOUT_LOD_FLAG_ENABLE_ALL = CUTOUT_LOD_FLAG_ENABLED
            | CUTOUT_LOD_FLAG_DISTANCE_CULL
            | CUTOUT_LOD_FLAG_OPAQUE_PROMO
            | CUTOUT_LOD_FLAG_OVERLAY_CULL;

    /** {@code FrameUniforms.flags} ({@code binAndDebug.z}) bit 0: tile-gated {@code uCloudLayer} active. */
    public static final int FRAME_FLAG_CLOUD_LAYER_ACTIVE = 1 << 0;
    /** {@code FrameUniforms.flags} ({@code binAndDebug.z}) bit 1: Nether dynamic entity dual-light orientation. */
    public static final int FRAME_FLAG_NETHER_ENTITY_LIGHT = 1 << 1;
    /** Default distance dither half-band width in meters. */
    public static final int DEFAULT_DITHER_HALF_BAND_METERS = 4;

    private static final int MATRIX_FLOATS = 16;
    private static final int FRUSTUM_FLOATS = 24;

    private FrameUniformsLayout() {
    }

    /**
     * Immutable CPU mirror of the 272-byte {@code FrameUniforms} GPU uniform block.
     *
     * @param camRelViewProj          16-float column-major camera-relative {@code proj * viewRot}
     * @param frustumPlanes           24-float array of 6 normalized planes {@code (nx, ny, nz, d)}
     * @param camSecX                 camera section X
     * @param camSecY                 camera section Y
     * @param camSecZ                 camera section Z
     * @param activeSectionSlots      active section slot bound in {@code [0, 16_384]}
     * @param camFracX                camera fractional X in {@code [0, 16)}
     * @param camFracY                camera fractional Y in {@code [0, 16)}
     * @param camFracZ                camera fractional Z in {@code [0, 16)}
     * @param maxFrustumDistBlocks    maximum frustum distance in blocks ({@code > 0})
     * @param viewportWidth           viewport width in pixels ({@code > 0})
     * @param viewportHeight          viewport height in pixels ({@code > 0})
     * @param numTilesX               horizontal 32x32 tile count ({@code ceil(width / 32)})
     * @param numTilesY               vertical 32x32 tile count ({@code ceil(height / 32)})
     * @param maxTileQuadIndicesPerBin per-bin tile index capacity
     * @param debugModeId             shader debug mode ID
     * @param flags                   frame flags
     * @param maxSetupQuads           setup quad cap in {@code [1, 4_194_304]}
     * @param elapsedSeconds          elapsed render time in seconds
     * @param nearEpsilon             near-plane clip epsilon ({@code > 0})
     * @param bobMargin               backface-cull bobbing margin ({@code >= 0})
     * @param maxWorkItemsPerBin      per-bin {@code activeTileWorkList} capacity (encoded as float)
     * @param hiZPhaseMode            Hi-Z phase mode in {@code [0, 2]}
     * @param hiZMipCount             Hi-Z mipmap level count ({@code >= 1})
     * @param hiZWidth                Hi-Z base width
     * @param hiZHeight               Hi-Z base height
     * @param microMaxPixels          runtime opaque micro-quad pixel threshold in {@code [0, 255]}
     * @param microCutoutMaxPixels    runtime cutout micro-quad pixel threshold in {@code [0, 255]}
     * @param cutoutLodDistances      packed {@code uint8x4} distances in {@code tuningParams.z}
     * @param cutoutLodParams         packed {@code uint8x4} promotion/cull/dither/flags in {@code tuningParams.w}
     */
    public record FrameUniforms(
            float[] camRelViewProj,
            float[] frustumPlanes,
            int camSecX, int camSecY, int camSecZ, int activeSectionSlots,
            float camFracX, float camFracY, float camFracZ, float maxFrustumDistBlocks,
            int viewportWidth, int viewportHeight, int numTilesX, int numTilesY,
            int maxTileQuadIndicesPerBin, int debugModeId, int flags, int maxSetupQuads,
            float elapsedSeconds, float nearEpsilon, float bobMargin, float maxWorkItemsPerBin,
            int hiZPhaseMode, int hiZMipCount, int hiZWidth, int hiZHeight,
            int microMaxPixels, int microCutoutMaxPixels,
            int cutoutLodDistances, int cutoutLodParams
    ) {
        /** Backward-compatible constructor leaving {@code tuningParams.zw} zeroed (Cutout LOD disabled). */
        public FrameUniforms(
                float[] camRelViewProj,
                float[] frustumPlanes,
                int camSecX, int camSecY, int camSecZ, int activeSectionSlots,
                float camFracX, float camFracY, float camFracZ, float maxFrustumDistBlocks,
                int viewportWidth, int viewportHeight, int numTilesX, int numTilesY,
                int maxTileQuadIndicesPerBin, int debugModeId, int flags, int maxSetupQuads,
                float elapsedSeconds, float nearEpsilon, float bobMargin, float maxWorkItemsPerBin,
                int hiZPhaseMode, int hiZMipCount, int hiZWidth, int hiZHeight,
                int microMaxPixels, int microCutoutMaxPixels
        ) {
            this(
                    camRelViewProj, frustumPlanes,
                    camSecX, camSecY, camSecZ, activeSectionSlots,
                    camFracX, camFracY, camFracZ, maxFrustumDistBlocks,
                    viewportWidth, viewportHeight, numTilesX, numTilesY,
                    maxTileQuadIndicesPerBin, debugModeId, flags, maxSetupQuads,
                    elapsedSeconds, nearEpsilon, bobMargin, maxWorkItemsPerBin,
                    hiZPhaseMode, hiZMipCount, hiZWidth, hiZHeight,
                    microMaxPixels, microCutoutMaxPixels,
                    0, 0
            );
        }
        /** Validates array lengths and spec invariants on construction. */
        public FrameUniforms {
            Objects.requireNonNull(camRelViewProj, "camRelViewProj");
            Objects.requireNonNull(frustumPlanes, "frustumPlanes");
            if (camRelViewProj.length != MATRIX_FLOATS) {
                throw new IllegalArgumentException("camRelViewProj must have 16 floats");
            }
            if (frustumPlanes.length != FRUSTUM_FLOATS) {
                throw new IllegalArgumentException("frustumPlanes must have 24 floats");
            }
            LayoutBuffers.requireRange("activeSectionSlots", activeSectionSlots, 0, MAX_RESIDENT_SECTIONS);
            LayoutBuffers.requireRange("maxSetupQuads", maxSetupQuads, 1, MAX_RASTER_QUADS);
            LayoutBuffers.requireRange("hiZPhaseMode", hiZPhaseMode, 0, 2);
            requireField("microMaxPixels", microMaxPixels, MICRO_THRESHOLD_MAX);
            requireField("microCutoutMaxPixels", microCutoutMaxPixels, MICRO_THRESHOLD_MAX);
            if (hiZMipCount < 1) {
                throw new IllegalArgumentException("hiZMipCount must be >= 1, got " + hiZMipCount);
            }
            validateFrac("camFracX", camFracX);
            validateFrac("camFracY", camFracY);
            validateFrac("camFracZ", camFracZ);
            if (!Float.isFinite(maxFrustumDistBlocks) || maxFrustumDistBlocks <= 0.0f) {
                throw new IllegalArgumentException("maxFrustumDistBlocks must be > 0");
            }
            if (!Float.isFinite(nearEpsilon) || nearEpsilon <= 0.0f) {
                throw new IllegalArgumentException("nearEpsilon must be > 0");
            }
            if (!Float.isFinite(bobMargin) || bobMargin < 0.0f) {
                throw new IllegalArgumentException("bobMargin must be >= 0");
            }
            camRelViewProj = camRelViewProj.clone();
            frustumPlanes = frustumPlanes.clone();
        }

        private static void validateFrac(String name, float value) {
            LayoutBuffers.requireFinite(name, value);
            if (value < 0.0f || value >= 16.0f) {
                throw new IllegalArgumentException(name + " must be in [0, 16), got " + value);
            }
        }

        @Override
        public float[] camRelViewProj() {
            return camRelViewProj.clone();
        }

        @Override
        public float[] frustumPlanes() {
            return frustumPlanes.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof FrameUniforms other
                    && Arrays.equals(camRelViewProj, other.camRelViewProj)
                    && Arrays.equals(frustumPlanes, other.frustumPlanes)
                    && camSecX == other.camSecX
                    && camSecY == other.camSecY
                    && camSecZ == other.camSecZ
                    && activeSectionSlots == other.activeSectionSlots
                    && Float.compare(camFracX, other.camFracX) == 0
                    && Float.compare(camFracY, other.camFracY) == 0
                    && Float.compare(camFracZ, other.camFracZ) == 0
                    && Float.compare(maxFrustumDistBlocks, other.maxFrustumDistBlocks) == 0
                    && viewportWidth == other.viewportWidth
                    && viewportHeight == other.viewportHeight
                    && numTilesX == other.numTilesX
                    && numTilesY == other.numTilesY
                    && maxTileQuadIndicesPerBin == other.maxTileQuadIndicesPerBin
                    && debugModeId == other.debugModeId
                    && flags == other.flags
                    && maxSetupQuads == other.maxSetupQuads
                    && Float.compare(elapsedSeconds, other.elapsedSeconds) == 0
                    && Float.compare(nearEpsilon, other.nearEpsilon) == 0
                    && Float.compare(bobMargin, other.bobMargin) == 0
                    && Float.compare(maxWorkItemsPerBin, other.maxWorkItemsPerBin) == 0
                    && hiZPhaseMode == other.hiZPhaseMode
                    && hiZMipCount == other.hiZMipCount
                    && hiZWidth == other.hiZWidth
                    && hiZHeight == other.hiZHeight
                    && microMaxPixels == other.microMaxPixels
                    && microCutoutMaxPixels == other.microCutoutMaxPixels
                    && cutoutLodDistances == other.cutoutLodDistances
                    && cutoutLodParams == other.cutoutLodParams;
        }

        @Override
        public int hashCode() {
            int result = Arrays.hashCode(camRelViewProj);
            result = 31 * result + Arrays.hashCode(frustumPlanes);
            result = 31 * result + Objects.hash(
                    camSecX, camSecY, camSecZ, activeSectionSlots,
                    camFracX, camFracY, camFracZ, maxFrustumDistBlocks,
                    viewportWidth, viewportHeight, numTilesX, numTilesY,
                    maxTileQuadIndicesPerBin, debugModeId, flags, maxSetupQuads,
                    elapsedSeconds, nearEpsilon, bobMargin, maxWorkItemsPerBin,
                    hiZPhaseMode, hiZMipCount, hiZWidth, hiZHeight,
                    microMaxPixels, microCutoutMaxPixels,
                    cutoutLodDistances, cutoutLodParams);
            return result;
        }
    }

    /**
     * Packs the heavy-tile chunk size into the {@code flags} word ({@code binAndDebug.z}).
     *
     * <p>Only {@code flags[31:16]} is used. The low 16 bits stay reserved at zero so a future
     * emergency flag needs no layout change — device-adaptive tunables belong in
     * {@link #OFFSET_TUNING_PARAMS}, not here.
     *
     * @param heavyTileChunkQuads heavy-tile chunk size in {@code [0, 65535]}
     * @return packed flags word with a zeroed low half
     */
    public static int packFrameFlags(int heavyTileChunkQuads) {
        return packFrameFlags(heavyTileChunkQuads, false);
    }

    /**
     * Packs {@code heavyTileChunkQuads} ({@code [31:16]}) and {@link #FRAME_FLAG_CLOUD_LAYER_ACTIVE} ({@code [0]})
     * into {@code binAndDebug.z}.
     */
    public static int packFrameFlags(int heavyTileChunkQuads, boolean cloudLayerActive) {
        return packFrameFlags(heavyTileChunkQuads, cloudLayerActive, false);
    }

    /**
     * Packs {@code heavyTileChunkQuads} ({@code [31:16]}), {@link #FRAME_FLAG_CLOUD_LAYER_ACTIVE} ({@code [0]}),
     * and {@link #FRAME_FLAG_NETHER_ENTITY_LIGHT} ({@code [1]}) into {@code binAndDebug.z}.
     */
    public static int packFrameFlags(int heavyTileChunkQuads, boolean cloudLayerActive, boolean netherEntityLight) {
        requireField("heavyTileChunkQuads", heavyTileChunkQuads, HEAVY_TILE_CHUNK_MAX);
        return (heavyTileChunkQuads << 16)
                | (cloudLayerActive ? FRAME_FLAG_CLOUD_LAYER_ACTIVE : 0)
                | (netherEntityLight ? FRAME_FLAG_NETHER_ENTITY_LIGHT : 0);
    }

    /** @param flags packed {@code binAndDebug.z} @return {@code true} if {@code uCloudLayer} is active. */
    public static boolean isCloudLayerActive(int flags) {
        return (flags & FRAME_FLAG_CLOUD_LAYER_ACTIVE) != 0;
    }

    /** @param flags packed {@code binAndDebug.z} @return {@code true} if Nether entity dual-lighting is active. */
    public static boolean isNetherEntityLight(int flags) {
        return (flags & FRAME_FLAG_NETHER_ENTITY_LIGHT) != 0;
    }

    /**
     * Decodes the heavy-tile chunk size from a packed flags word.
     *
     * @param flags packed flags word
     * @return {@code flags[31:16]}
     */
    public static int decodeHeavyTileChunkQuads(int flags) {
        return (flags >>> 16) & HEAVY_TILE_CHUNK_MAX;
    }

    /**
     * Computes focal-length normalized LOD gain from projection matrix element {@code |P[1][1]|}.
     * At 70° FOV this returns {@code 1.0}; when zoomed with a Spyglass it scales distances up
     * proportionally to projected screen-space size so distant detail sharpens cleanly.
     */
    public static float computeLodFocalGain(float projM11) {
        if (!Float.isFinite(projM11) || Math.abs(projM11) <= 1e-4f) {
            return 1.0f;
        }
        return Math.clamp(Math.abs(projM11) / REFERENCE_FOCAL_P11, MIN_LOD_FOCAL_GAIN, MAX_LOD_FOCAL_GAIN);
    }

    /** Packs float {@code lodFocalGain} bits into {@code tuningParams.z} ({@code cutoutLodDistances}). */
    public static int packLodFocalGain(float gain) {
        if (!Float.isFinite(gain) || gain <= 0.0f) {
            return Float.floatToRawIntBits(1.0f);
        }
        return Float.floatToRawIntBits(Math.clamp(gain, MIN_LOD_FOCAL_GAIN, MAX_LOD_FOCAL_GAIN));
    }

    /** Decodes float {@code lodFocalGain} from {@code tuningParams.z} (defaults to {@code 1.0f} when 0). */
    public static float decodeLodFocalGain(int packed) {
        if (packed == 0) {
            return 1.0f;
        }
        float v = Float.intBitsToFloat(packed);
        return (Float.isFinite(v) && v > 0.0f) ? Math.clamp(v, MIN_LOD_FOCAL_GAIN, MAX_LOD_FOCAL_GAIN) : 1.0f;
    }

    /**
     * Packs Cutout LOD distance thresholds into {@code tuningParams.z}.
     *
     * @param shell1MaxDist  Shell 1 max distance in meters ({@code 0..255}, {@code 0} disables)
     * @param shell2MaxDist  Shell 2 max distance in meters ({@code 0..255}, {@code 0} disables)
     * @param shell3MaxDist  Shell 3 max distance in meters ({@code 0..255}, {@code 0} disables)
     * @param clutterMaxDist Non-Solid Clutter thinning distance in meters ({@code 0..255}, {@code 0} disables)
     * @return packed {@code tuningParams.z} word
     */
    public static int packCutoutLodDistances(
            int shell1MaxDist, int shell2MaxDist, int shell3MaxDist, int clutterMaxDist) {
        return packUint8x4(
                "shell1MaxDist", shell1MaxDist,
                "shell2MaxDist", shell2MaxDist,
                "shell3MaxDist", shell3MaxDist,
                "clutterMaxDist", clutterMaxDist);
    }

    /**
     * Packs Cutout LOD promotion/culling/dither/flag parameters into {@code tuningParams.w}.
     *
     * @param opaquePromoMaxPixels Shell 0 opaque promotion threshold in pixels ({@code 0..255})
     * @param overlayCullMaxPixels Solid-backed overlay culling threshold in pixels ({@code 0..255})
     * @param ditherHalfBandMeters Distance dither half-band width in meters ({@code 0..255})
     * @param lodFlags             8-bit {@code CUTOUT_LOD_FLAG_*} bitmask ({@code 0..255})
     * @return packed {@code tuningParams.w} word
     */
    public static int packCutoutLodParams(
            int opaquePromoMaxPixels, int overlayCullMaxPixels, int ditherHalfBandMeters, int lodFlags) {
        return packUint8x4(
                "opaquePromoMaxPixels", opaquePromoMaxPixels,
                "overlayCullMaxPixels", overlayCullMaxPixels,
                "ditherHalfBandMeters", ditherHalfBandMeters,
                "lodFlags", lodFlags);
    }

    /** @param packed {@code tuningParams.z} @return Shell 1 max distance in meters. */
    public static int decodeShell1MaxDist(int packed) {
        return unpackByte(packed, 0);
    }

    /** @param packed {@code tuningParams.z} @return Shell 2 max distance in meters. */
    public static int decodeShell2MaxDist(int packed) {
        return unpackByte(packed, 1);
    }

    /** @param packed {@code tuningParams.z} @return Shell 3 max distance in meters. */
    public static int decodeShell3MaxDist(int packed) {
        return unpackByte(packed, 2);
    }

    /** @param packed {@code tuningParams.z} @return Non-Solid Clutter thinning distance in meters. */
    public static int decodeClutterMaxDist(int packed) {
        return unpackByte(packed, 3);
    }

    /** @param packed {@code tuningParams.w} @return Shell 0 opaque promotion max pixels. */
    public static int decodeOpaquePromoMaxPixels(int packed) {
        return unpackByte(packed, 0);
    }

    /** @param packed {@code tuningParams.w} @return Solid-backed overlay cull max pixels. */
    public static int decodeOverlayCullMaxPixels(int packed) {
        return unpackByte(packed, 1);
    }

    /** @param packed {@code tuningParams.w} @return Distance dither half-band width in meters. */
    public static int decodeDitherHalfBandMeters(int packed) {
        return unpackByte(packed, 2);
    }

    /** @param packed {@code tuningParams.w} @return Cutout LOD enable flags byte. */
    public static int decodeCutoutLodFlags(int packed) {
        return unpackByte(packed, 3);
    }

    private static int packUint8x4(
            String n0, int v0, String n1, int v1, String n2, int v2, String n3, int v3) {
        requireField(n0, v0, CUTOUT_PARAM_MAX);
        requireField(n1, v1, CUTOUT_PARAM_MAX);
        requireField(n2, v2, CUTOUT_PARAM_MAX);
        requireField(n3, v3, CUTOUT_PARAM_MAX);
        return v0 | (v1 << 8) | (v2 << 16) | (v3 << 24);
    }

    private static int unpackByte(int word, int lane) {
        return (word >>> (lane * 8)) & CUTOUT_PARAM_MAX;
    }

    private static void requireField(String name, int value, int max) {
        if (value < 0 || value > max) {
            throw new IllegalArgumentException(name + " must be in [0, " + max + "], got " + value);
        }
    }

    /**
     * Computes the number of 32-pixel tiles along one viewport axis: {@code ceil(pixels / 32)}.
     *
     * @param pixels viewport dimension in pixels ({@code >= 0})
     * @return tile count
     */
    public static int tileCount(int pixels) {
        if (pixels < 0) {
            throw new IllegalArgumentException("pixels must be >= 0, got " + pixels);
        }
        return (pixels + TILE_SIZE - 1) / TILE_SIZE;
    }

    /**
     * Patches {@code hiZParams.x} ({@code hiZPhaseMode}) in-place at offset {@code +240}.
     *
     * @param buf        target little-endian buffer
     * @param byteOffset base byte offset of {@code FrameUniforms}
     * @param phaseMode  Hi-Z phase mode in {@code [0, 2]}
     */
    public static void patchHiZPhaseMode(ByteBuffer buf, int byteOffset, int phaseMode) {
        LayoutBuffers.requireRange("phaseMode", phaseMode, 0, 2);
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putInt(byteOffset + OFFSET_HIZ_PARAMS, phaseMode);
    }

    /**
     * Writes {@link FrameUniforms} in little-endian layout at {@code byteOffset}.
     *
     * @param u          uniforms to serialize
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(FrameUniforms u, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(u, "u");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        for (int i = 0; i < MATRIX_FLOATS; i++) {
            buf.putFloat(byteOffset + OFFSET_CAM_REL_VIEW_PROJ + i * 4, u.camRelViewProj[i]);
        }
        for (int i = 0; i < FRUSTUM_FLOATS; i++) {
            buf.putFloat(byteOffset + OFFSET_FRUSTUM_PLANES + i * 4, u.frustumPlanes[i]);
        }
        buf.putInt(byteOffset + OFFSET_CAM_SECTION_AND_SLOTS, u.camSecX());
        buf.putInt(byteOffset + OFFSET_CAM_SECTION_AND_SLOTS + 4, u.camSecY());
        buf.putInt(byteOffset + OFFSET_CAM_SECTION_AND_SLOTS + 8, u.camSecZ());
        buf.putInt(byteOffset + OFFSET_CAM_SECTION_AND_SLOTS + 12, u.activeSectionSlots());

        buf.putFloat(byteOffset + OFFSET_CAM_FRAC_AND_MAX_DIST, u.camFracX());
        buf.putFloat(byteOffset + OFFSET_CAM_FRAC_AND_MAX_DIST + 4, u.camFracY());
        buf.putFloat(byteOffset + OFFSET_CAM_FRAC_AND_MAX_DIST + 8, u.camFracZ());
        buf.putFloat(byteOffset + OFFSET_CAM_FRAC_AND_MAX_DIST + 12, u.maxFrustumDistBlocks());

        buf.putInt(byteOffset + OFFSET_VIEWPORT_AND_TILES, u.viewportWidth());
        buf.putInt(byteOffset + OFFSET_VIEWPORT_AND_TILES + 4, u.viewportHeight());
        buf.putInt(byteOffset + OFFSET_VIEWPORT_AND_TILES + 8, u.numTilesX());
        buf.putInt(byteOffset + OFFSET_VIEWPORT_AND_TILES + 12, u.numTilesY());

        buf.putInt(byteOffset + OFFSET_BIN_AND_DEBUG, u.maxTileQuadIndicesPerBin());
        buf.putInt(byteOffset + OFFSET_BIN_AND_DEBUG + 4, u.debugModeId());
        buf.putInt(byteOffset + OFFSET_BIN_AND_DEBUG + 8, u.flags());
        buf.putInt(byteOffset + OFFSET_BIN_AND_DEBUG + 12, u.maxSetupQuads());

        buf.putFloat(byteOffset + OFFSET_TIMING_AND_CLIP, u.elapsedSeconds());
        buf.putFloat(byteOffset + OFFSET_TIMING_AND_CLIP + 4, u.nearEpsilon());
        buf.putFloat(byteOffset + OFFSET_TIMING_AND_CLIP + 8, u.bobMargin());
        buf.putFloat(byteOffset + OFFSET_TIMING_AND_CLIP + 12, u.maxWorkItemsPerBin());

        buf.putInt(byteOffset + OFFSET_HIZ_PARAMS, u.hiZPhaseMode());
        buf.putInt(byteOffset + OFFSET_HIZ_PARAMS + 4, u.hiZMipCount());
        buf.putInt(byteOffset + OFFSET_HIZ_PARAMS + 8, u.hiZWidth());
        buf.putInt(byteOffset + OFFSET_HIZ_PARAMS + 12, u.hiZHeight());

        buf.putInt(byteOffset + OFFSET_TUNING_PARAMS, u.microMaxPixels());
        buf.putInt(byteOffset + OFFSET_TUNING_PARAMS + 4, u.microCutoutMaxPixels());
        buf.putInt(byteOffset + OFFSET_TUNING_PARAMS + 8, u.cutoutLodDistances());
        buf.putInt(byteOffset + OFFSET_TUNING_PARAMS + 12, u.cutoutLodParams());
    }

    /**
     * Reads {@link FrameUniforms} from little-endian layout at {@code byteOffset}.
     *
     * @param buf        source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link FrameUniforms}
     */
    public static FrameUniforms readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        float[] mat = new float[MATRIX_FLOATS];
        for (int i = 0; i < MATRIX_FLOATS; i++) {
            mat[i] = buf.getFloat(byteOffset + OFFSET_CAM_REL_VIEW_PROJ + i * 4);
        }
        float[] planes = new float[FRUSTUM_FLOATS];
        for (int i = 0; i < FRUSTUM_FLOATS; i++) {
            planes[i] = buf.getFloat(byteOffset + OFFSET_FRUSTUM_PLANES + i * 4);
        }
        return new FrameUniforms(
                mat,
                planes,
                buf.getInt(byteOffset + OFFSET_CAM_SECTION_AND_SLOTS),
                buf.getInt(byteOffset + OFFSET_CAM_SECTION_AND_SLOTS + 4),
                buf.getInt(byteOffset + OFFSET_CAM_SECTION_AND_SLOTS + 8),
                buf.getInt(byteOffset + OFFSET_CAM_SECTION_AND_SLOTS + 12),
                buf.getFloat(byteOffset + OFFSET_CAM_FRAC_AND_MAX_DIST),
                buf.getFloat(byteOffset + OFFSET_CAM_FRAC_AND_MAX_DIST + 4),
                buf.getFloat(byteOffset + OFFSET_CAM_FRAC_AND_MAX_DIST + 8),
                buf.getFloat(byteOffset + OFFSET_CAM_FRAC_AND_MAX_DIST + 12),
                buf.getInt(byteOffset + OFFSET_VIEWPORT_AND_TILES),
                buf.getInt(byteOffset + OFFSET_VIEWPORT_AND_TILES + 4),
                buf.getInt(byteOffset + OFFSET_VIEWPORT_AND_TILES + 8),
                buf.getInt(byteOffset + OFFSET_VIEWPORT_AND_TILES + 12),
                buf.getInt(byteOffset + OFFSET_BIN_AND_DEBUG),
                buf.getInt(byteOffset + OFFSET_BIN_AND_DEBUG + 4),
                buf.getInt(byteOffset + OFFSET_BIN_AND_DEBUG + 8),
                buf.getInt(byteOffset + OFFSET_BIN_AND_DEBUG + 12),
                buf.getFloat(byteOffset + OFFSET_TIMING_AND_CLIP),
                buf.getFloat(byteOffset + OFFSET_TIMING_AND_CLIP + 4),
                buf.getFloat(byteOffset + OFFSET_TIMING_AND_CLIP + 8),
                buf.getFloat(byteOffset + OFFSET_TIMING_AND_CLIP + 12),
                buf.getInt(byteOffset + OFFSET_HIZ_PARAMS),
                buf.getInt(byteOffset + OFFSET_HIZ_PARAMS + 4),
                buf.getInt(byteOffset + OFFSET_HIZ_PARAMS + 8),
                buf.getInt(byteOffset + OFFSET_HIZ_PARAMS + 12),
                buf.getInt(byteOffset + OFFSET_TUNING_PARAMS),
                buf.getInt(byteOffset + OFFSET_TUNING_PARAMS + 4),
                buf.getInt(byteOffset + OFFSET_TUNING_PARAMS + 8),
                buf.getInt(byteOffset + OFFSET_TUNING_PARAMS + 12)
        );
    }
}
