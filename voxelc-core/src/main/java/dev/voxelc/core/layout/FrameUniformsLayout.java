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
            int microMaxPixels, int microCutoutMaxPixels
    ) {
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
                    && microCutoutMaxPixels == other.microCutoutMaxPixels;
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
                    microMaxPixels, microCutoutMaxPixels);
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
        requireField("heavyTileChunkQuads", heavyTileChunkQuads, HEAVY_TILE_CHUNK_MAX);
        return heavyTileChunkQuads << 16;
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
        buf.putInt(byteOffset + OFFSET_TUNING_PARAMS + 8, 0);
        buf.putInt(byteOffset + OFFSET_TUNING_PARAMS + 12, 0);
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
                buf.getInt(byteOffset + OFFSET_TUNING_PARAMS + 4)
        );
    }
}
