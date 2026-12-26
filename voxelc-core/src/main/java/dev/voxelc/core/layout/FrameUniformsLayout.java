package dev.voxelc.core.layout;

import dev.voxelc.schema.layout.LayoutBuffers;
import dev.voxelc.schema.layout.LodFocalConstants;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * {@code FrameUniforms} uniform buffer layout (336 bytes = 21x {@code vec4}, 16-byte aligned,
 * column-major matrices) matching Spec Sections 2.7 and 5.2 plus Phase-1 Hi-Z {@code
 * prevCamRelViewProj}.
 */
public final class FrameUniformsLayout {

    /** Size in bytes of {@code FrameUniforms}. */
    public static final int BYTE_SIZE = 336;

    /** Alignment in bytes of {@code FrameUniforms}. */
    public static final int ALIGNMENT = 16;

    /** Unified maximum raster/setup quad ceiling across config, solver, uniforms, and buffers. */
    public static final int MAX_RASTER_QUADS = 4_194_304;

    /**
     * Runtime resident section default ceiling in Stage 1 ({@code 16,384}), decoupled from 22-bit
     * ABI.
     */
    public static final int MAX_RESIDENT_SECTIONS = PrimId.MAX_RESIDENT_SECTIONS;

    /** Locked screen-space tile dimension (32x32 pixels). */
    public static final int TILE_SIZE = 32;

    /** Default axial backface-cull margin for view bobbing. */
    public static final float DEFAULT_BOB_MARGIN = 0.15f;

    /** Reference Y-axis focal length {@code P[1][1] = 1 / tan(70 deg / 2)} at vanilla 70° FOV. */
    public static final float REFERENCE_FOCAL_P11 = LodFocalConstants.REFERENCE_FOCAL_P11;

    /** Reference physical Micro-LOD focal scale {@code S_micro = 1028.3 / 1.5} at 1440p 70 deg. */
    public static final float REFERENCE_MICRO_SCALE = 1028.3f / 1.5f;

    /** Minimum FOV focal-length gain clamp (prevents foot-level clutter culling at wide FOV). */
    public static final float MIN_LOD_FOCAL_GAIN = LodFocalConstants.MIN_LOD_FOCAL_GAIN;

    /** Maximum FOV focal-length gain clamp (covers spyglass ~10x-16x zoom cleanly). */
    public static final float MAX_LOD_FOCAL_GAIN = LodFocalConstants.MAX_LOD_FOCAL_GAIN;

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

    /**
     * Offset of column-major {@code float4x4 prevCamRelViewProj} (64B) for Phase-1 Hi-Z
     * reprojection.
     */
    public static final int OFFSET_PREV_CAM_REL_VIEW_PROJ = 272;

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
    public static final int CUTOUT_LOD_FLAG_ENABLE_ALL =
            CUTOUT_LOD_FLAG_ENABLED
                    | CUTOUT_LOD_FLAG_DISTANCE_CULL
                    | CUTOUT_LOD_FLAG_OPAQUE_PROMO
                    | CUTOUT_LOD_FLAG_OVERLAY_CULL;

    /**
     * {@code FrameUniforms.flags} ({@code binAndDebug.z}) bit 0: tile-gated {@code uCloudLayer}
     * active.
     */
    public static final int FRAME_FLAG_CLOUD_LAYER_ACTIVE = FrameFlagBit.CLOUD_LAYER_ACTIVE.mask();

    /**
     * {@code FrameUniforms.flags} ({@code binAndDebug.z}) bit 1: Nether dynamic entity dual-light
     * orientation.
     */
    public static final int FRAME_FLAG_NETHER_ENTITY_LIGHT =
            FrameFlagBit.NETHER_ENTITY_LIGHT.mask();

    /**
     * {@code FrameUniforms.flags} ({@code binAndDebug.z}) bit 2: Vanilla solid fallback prepass
     * depth seeded in {@code uOutDepth}.
     */
    public static final int FRAME_FLAG_VANILLA_SOLID_FALLBACK =
            FrameFlagBit.VANILLA_SOLID_FALLBACK.mask();

    /**
     * {@code FrameUniforms.flags} ({@code binAndDebug.z}) bit 3: {@code HandTileRoi} active (packed
     * in {@code camSectionAndSlots.xy}).
     */
    public static final int FRAME_FLAG_TILE_ROI_ACTIVE = FrameFlagBit.TILE_ROI_ACTIVE.mask();

    /**
     * {@code FrameUniforms.flags} ({@code binAndDebug.z}) bit 4: camera submerged in
     * fluid/powder-snow fog.
     */
    public static final int FRAME_FLAG_CAMERA_SUBMERGED = FrameFlagBit.CAMERA_SUBMERGED.mask();

    /**
     * Default canopy solidify far distance (meters) packed into {@code tuningParams.w[23:16]}
     * ({@code 84c26fc8}).
     */
    public static final int DEFAULT_SOLIDIFY_FAR_METERS = 84;

    /** Default distance dither half-band width in meters (retained alias). */
    public static final int DEFAULT_DITHER_HALF_BAND_METERS = 4;

    private static final int MATRIX_FLOATS = 16;
    private static final int FRUSTUM_FLOATS = 24;

    private FrameUniformsLayout() {}

    /**
     * Camera projection, frustum planes, section origin, fractional offset, and frustum range.
     *
     * @param camRelViewProj column-major 4x4 camera-relative view-projection matrix (16 floats)
     * @param frustumPlanes six camera-relative frustum planes as {@code float4[6]} (24 floats)
     * @param camSecX camera section X coordinate
     * @param camSecY camera section Y coordinate
     * @param camSecZ camera section Z coordinate
     * @param activeSectionSlots active resident section slot count in {@code [0,
     *     MAX_RESIDENT_SECTIONS]}
     * @param camFracX camera fractional X position within section in {@code [0, 16)}
     * @param camFracY camera fractional Y position within section in {@code [0, 16)}
     * @param camFracZ camera fractional Z position within section in {@code [0, 16)}
     * @param maxFrustumDistBlocks maximum frustum culling distance in blocks ({@code > 0})
     */
    public record CameraBlock(
            float[] camRelViewProj,
            float[] frustumPlanes,
            int camSecX,
            int camSecY,
            int camSecZ,
            int activeSectionSlots,
            float camFracX,
            float camFracY,
            float camFracZ,
            float maxFrustumDistBlocks,
            float[] prevCamRelViewProj) {
        public CameraBlock(
                float[] camRelViewProj,
                float[] frustumPlanes,
                int camSecX,
                int camSecY,
                int camSecZ,
                int activeSectionSlots,
                float camFracX,
                float camFracY,
                float camFracZ,
                float maxFrustumDistBlocks) {
            this(
                    camRelViewProj,
                    frustumPlanes,
                    camSecX,
                    camSecY,
                    camSecZ,
                    activeSectionSlots,
                    camFracX,
                    camFracY,
                    camFracZ,
                    maxFrustumDistBlocks,
                    camRelViewProj);
        }

        public CameraBlock {
            Objects.requireNonNull(camRelViewProj, "camRelViewProj");
            Objects.requireNonNull(frustumPlanes, "frustumPlanes");
            if (camRelViewProj.length != MATRIX_FLOATS) {
                throw new IllegalArgumentException("camRelViewProj must have 16 floats");
            }
            if (frustumPlanes.length != FRUSTUM_FLOATS) {
                throw new IllegalArgumentException("frustumPlanes must have 24 floats");
            }
            if (prevCamRelViewProj == null) {
                prevCamRelViewProj = camRelViewProj;
            } else if (prevCamRelViewProj.length != MATRIX_FLOATS) {
                throw new IllegalArgumentException("prevCamRelViewProj must have 16 floats");
            }
            LayoutBuffers.requireRange(
                    "activeSectionSlots", activeSectionSlots, 0, PrimId.ABI_MAX_OWNER_SLOTS);
            validateFrac("camFracX", camFracX);
            validateFrac("camFracY", camFracY);
            validateFrac("camFracZ", camFracZ);
            if (!Float.isFinite(maxFrustumDistBlocks) || maxFrustumDistBlocks <= 0.0f) {
                throw new IllegalArgumentException("maxFrustumDistBlocks must be > 0");
            }
            camRelViewProj = camRelViewProj.clone();
            frustumPlanes = frustumPlanes.clone();
            prevCamRelViewProj = prevCamRelViewProj.clone();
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
        public float[] prevCamRelViewProj() {
            return prevCamRelViewProj.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof CameraBlock other
                    && Arrays.equals(camRelViewProj, other.camRelViewProj)
                    && Arrays.equals(frustumPlanes, other.frustumPlanes)
                    && Arrays.equals(prevCamRelViewProj, other.prevCamRelViewProj)
                    && camSecX == other.camSecX
                    && camSecY == other.camSecY
                    && camSecZ == other.camSecZ
                    && activeSectionSlots == other.activeSectionSlots
                    && Float.compare(camFracX, other.camFracX) == 0
                    && Float.compare(camFracY, other.camFracY) == 0
                    && Float.compare(camFracZ, other.camFracZ) == 0
                    && Float.compare(maxFrustumDistBlocks, other.maxFrustumDistBlocks) == 0;
        }

        @Override
        public int hashCode() {
            int result = Arrays.hashCode(camRelViewProj);
            result = 31 * result + Arrays.hashCode(frustumPlanes);
            result = 31 * result + Arrays.hashCode(prevCamRelViewProj);
            result =
                    31 * result
                            + Objects.hash(
                                    camSecX,
                                    camSecY,
                                    camSecZ,
                                    activeSectionSlots,
                                    camFracX,
                                    camFracY,
                                    camFracZ,
                                    maxFrustumDistBlocks);
            return result;
        }

        private static void validateFrac(String name, float value) {
            LayoutBuffers.requireFinite(name, value);
            if (value < 0.0f || value >= 16.0f) {
                throw new IllegalArgumentException(name + " must be in [0, 16), got " + value);
            }
        }
    }

    /**
     * Viewport pixel dimensions and derived 32x32 tile dimensions.
     *
     * @param viewportWidth viewport width in pixels
     * @param viewportHeight viewport height in pixels
     * @param numTilesX horizontal 32-pixel tile count
     * @param numTilesY vertical 32-pixel tile count
     */
    public record ViewportBlock(
            int viewportWidth, int viewportHeight, int numTilesX, int numTilesY) {
        public static ViewportBlock ofDimensions(int width, int height) {
            return new ViewportBlock(width, height, tileCount(width), tileCount(height));
        }
    }

    /**
     * Per-frame binning capacities, debug mode, flags, animation time, and clip margins.
     *
     * @param maxTileQuadIndicesPerBin maximum quad indices per tile bin
     * @param debugModeId active shader debug mode identifier
     * @param flags packed frame flags and heavy-tile chunk threshold
     * @param maxSetupQuads maximum setup quads in {@code [1, MAX_RASTER_QUADS]}
     * @param elapsedSeconds monotonic animation/elapsed time in seconds
     * @param nearEpsilon near-plane clip epsilon ({@code > 0})
     * @param bobMargin axial backface-cull margin for view bobbing ({@code >= 0})
     * @param maxWorkItemsPerBin maximum active tile work-list items per bin
     */
    public record FrameControls(
            int maxTileQuadIndicesPerBin,
            int debugModeId,
            int flags,
            int maxSetupQuads,
            float elapsedSeconds,
            float nearEpsilon,
            float bobMargin,
            float maxWorkItemsPerBin) {
        public FrameControls {
            LayoutBuffers.requireRange("maxSetupQuads", maxSetupQuads, 1, MAX_RASTER_QUADS);
            if (!Float.isFinite(nearEpsilon) || nearEpsilon <= 0.0f) {
                throw new IllegalArgumentException("nearEpsilon must be > 0");
            }
            if (!Float.isFinite(bobMargin) || bobMargin < 0.0f) {
                throw new IllegalArgumentException("bobMargin must be >= 0");
            }
        }
    }

    /**
     * Two-Phase Hi-Z culling phase mode, mip count, and base pyramid dimensions.
     *
     * @param hiZPhaseMode Hi-Z phase mode ({@code 0}=disabled, {@code 1}=Phase 1, {@code 2}=Phase
     *     2)
     * @param hiZMipCount number of Hi-Z mip levels ({@code >= 1})
     * @param hiZWidth base Hi-Z mip 0 width in pixels
     * @param hiZHeight base Hi-Z mip 0 height in pixels
     */
    public record HiZBlock(int hiZPhaseMode, int hiZMipCount, int hiZWidth, int hiZHeight) {
        public HiZBlock {
            LayoutBuffers.requireRange("hiZPhaseMode", hiZPhaseMode, 0, 2);
            if (hiZMipCount < 1) {
                throw new IllegalArgumentException("hiZMipCount must be >= 1, got " + hiZMipCount);
            }
        }
    }

    /**
     * Runtime device-adaptive micro-quad thresholds, active section slot cap, and packed Cutout LOD
     * parameters.
     *
     * @param microMaxPixels micro-quad fast-path threshold for opaque quads in {@code [0, 255]}
     * @param microCutoutMaxPixels micro-quad fast-path threshold for cutout quads in {@code [0,
     *     255]}
     * @param cutoutLodDistances packed {@code uint8x4} shell/clutter Cutout LOD distances (or float
     *     focal gain bits)
     * @param cutoutLodParams packed {@code uint8x4} Cutout LOD promo/overlay/dither/flags
     *     parameters
     * @param activeSectionSlotCap runtime resident-section slot cap packed in {@code
     *     tuningParams.x[31:8]} ({@code 0} = GPU default {@link #MAX_RESIDENT_SECTIONS})
     */
    public record LodTuning(
            int microMaxPixels,
            int microCutoutMaxPixels,
            int cutoutLodDistances,
            int cutoutLodParams,
            int activeSectionSlotCap) {
        public LodTuning(
                int microMaxPixels,
                int microCutoutMaxPixels,
                int cutoutLodDistances,
                int cutoutLodParams) {
            this(microMaxPixels, microCutoutMaxPixels, cutoutLodDistances, cutoutLodParams, 0);
        }

        public LodTuning {
            requireField("microMaxPixels", microMaxPixels, MICRO_THRESHOLD_MAX);
            requireField("microCutoutMaxPixels", microCutoutMaxPixels, MICRO_THRESHOLD_MAX);
            requireField("activeSectionSlotCap", activeSectionSlotCap, PrimId.ABI_MAX_OWNER_SLOTS);
        }
    }

    /**
     * Immutable CPU mirror of the 272-byte {@code FrameUniforms} GPU uniform block grouped into
     * five cohesive semantic sub-records.
     *
     * @param camera camera projection, frustum, section origin, and range parameters
     * @param viewport viewport pixel and 32x32 tile dimensions
     * @param controls binning capacities, debug mode, flags, and clip margins
     * @param hiZ Two-Phase Hi-Z culling mode and pyramid dimensions
     * @param lodTuning device-adaptive micro-quad and Cutout LOD parameters
     */
    public record FrameUniforms(
            CameraBlock camera,
            ViewportBlock viewport,
            FrameControls controls,
            HiZBlock hiZ,
            LodTuning lodTuning) {
        public FrameUniforms {
            Objects.requireNonNull(camera, "camera");
            Objects.requireNonNull(viewport, "viewport");
            Objects.requireNonNull(controls, "controls");
            Objects.requireNonNull(hiZ, "hiZ");
            Objects.requireNonNull(lodTuning, "lodTuning");
        }

        /** Starts a fluent builder for constructing {@link FrameUniforms}. */
        public static Builder builder() {
            return new Builder();
        }

        public float[] camRelViewProj() {
            return camera.camRelViewProj();
        }

        public float[] prevCamRelViewProj() {
            return camera.prevCamRelViewProj();
        }

        public float[] frustumPlanes() {
            return camera.frustumPlanes();
        }

        public int camSecX() {
            return camera.camSecX();
        }

        public int camSecY() {
            return camera.camSecY();
        }

        public int camSecZ() {
            return camera.camSecZ();
        }

        public int activeSectionSlots() {
            return camera.activeSectionSlots();
        }

        public float camFracX() {
            return camera.camFracX();
        }

        public float camFracY() {
            return camera.camFracY();
        }

        public float camFracZ() {
            return camera.camFracZ();
        }

        public float maxFrustumDistBlocks() {
            return camera.maxFrustumDistBlocks();
        }

        public int viewportWidth() {
            return viewport.viewportWidth();
        }

        public int viewportHeight() {
            return viewport.viewportHeight();
        }

        public int numTilesX() {
            return viewport.numTilesX();
        }

        public int numTilesY() {
            return viewport.numTilesY();
        }

        public int maxTileQuadIndicesPerBin() {
            return controls.maxTileQuadIndicesPerBin();
        }

        public int debugModeId() {
            return controls.debugModeId();
        }

        public int flags() {
            return controls.flags();
        }

        public int maxSetupQuads() {
            return controls.maxSetupQuads();
        }

        public float elapsedSeconds() {
            return controls.elapsedSeconds();
        }

        public float nearEpsilon() {
            return controls.nearEpsilon();
        }

        public float bobMargin() {
            return controls.bobMargin();
        }

        public float maxWorkItemsPerBin() {
            return controls.maxWorkItemsPerBin();
        }

        public int hiZPhaseMode() {
            return hiZ.hiZPhaseMode();
        }

        public int hiZMipCount() {
            return hiZ.hiZMipCount();
        }

        public int hiZWidth() {
            return hiZ.hiZWidth();
        }

        public int hiZHeight() {
            return hiZ.hiZHeight();
        }

        public int microMaxPixels() {
            return lodTuning.microMaxPixels();
        }

        public int microCutoutMaxPixels() {
            return lodTuning.microCutoutMaxPixels();
        }

        public int cutoutLodDistances() {
            return lodTuning.cutoutLodDistances();
        }

        public int cutoutLodParams() {
            return lodTuning.cutoutLodParams();
        }

        public int activeSectionSlotCap() {
            return lodTuning.activeSectionSlotCap();
        }

        public int effectiveActiveSectionSlotCap() {
            int cap = lodTuning.activeSectionSlotCap();
            return cap > 0 ? cap : MAX_RESIDENT_SECTIONS;
        }

        /** Fluent builder for {@link FrameUniforms}. */
        public static final class Builder {
            private float[] camRelViewProj;
            private float[] prevCamRelViewProj;
            private float[] frustumPlanes;
            private int camSecX;
            private int camSecY;
            private int camSecZ;
            private int activeSectionSlots;
            private float camFracX;
            private float camFracY;
            private float camFracZ;
            private float maxFrustumDistBlocks = 128.0f;

            private int viewportWidth = 1;
            private int viewportHeight = 1;
            private int numTilesX = -1;
            private int numTilesY = -1;

            private int maxTileQuadIndicesPerBin = 2_097_152;
            private int debugModeId;
            private int flags;
            private int maxSetupQuads = 1;
            private float elapsedSeconds;
            private float nearEpsilon = 0.05f;
            private float bobMargin = DEFAULT_BOB_MARGIN;
            private float maxWorkItemsPerBin = 4096.0f;

            private int hiZPhaseMode;
            private int hiZMipCount = 1;
            private int hiZWidth = -1;
            private int hiZHeight = -1;

            private int microMaxPixels = 16;
            private int microCutoutMaxPixels = 8;
            private int cutoutLodDistances;
            private int cutoutLodParams;
            private int activeSectionSlotCap;

            public Builder camRelViewProj(float[] mat) {
                this.camRelViewProj = mat;
                return this;
            }

            public Builder prevCamRelViewProj(float[] mat) {
                this.prevCamRelViewProj = mat;
                return this;
            }

            public Builder frustumPlanes(float[] planes) {
                this.frustumPlanes = planes;
                return this;
            }

            public Builder cameraSection(int sx, int sy, int sz, int activeSlots) {
                this.camSecX = sx;
                this.camSecY = sy;
                this.camSecZ = sz;
                this.activeSectionSlots = activeSlots;
                return this;
            }

            public Builder cameraFrac(float fx, float fy, float fz, float maxDistBlocks) {
                this.camFracX = fx;
                this.camFracY = fy;
                this.camFracZ = fz;
                this.maxFrustumDistBlocks = maxDistBlocks;
                return this;
            }

            public Builder viewport(int width, int height) {
                this.viewportWidth = width;
                this.viewportHeight = height;
                this.numTilesX = tileCount(Math.max(0, width));
                this.numTilesY = tileCount(Math.max(0, height));
                return this;
            }

            public Builder viewport(int width, int height, int tilesX, int tilesY) {
                this.viewportWidth = width;
                this.viewportHeight = height;
                this.numTilesX = tilesX;
                this.numTilesY = tilesY;
                return this;
            }

            public Builder binningAndDebug(
                    int maxIndicesPerBin, int debugModeId, int flags, int maxSetupQuads) {
                this.maxTileQuadIndicesPerBin = maxIndicesPerBin;
                this.debugModeId = debugModeId;
                this.flags = flags;
                this.maxSetupQuads = maxSetupQuads;
                return this;
            }

            public Builder timingAndClip(
                    float elapsedSeconds, float nearEpsilon, float bobMargin, float maxWorkItems) {
                this.elapsedSeconds = elapsedSeconds;
                this.nearEpsilon = nearEpsilon;
                this.bobMargin = bobMargin;
                this.maxWorkItemsPerBin = maxWorkItems;
                return this;
            }

            public Builder hiZ(int phaseMode, int mipCount, int width, int height) {
                this.hiZPhaseMode = phaseMode;
                this.hiZMipCount = mipCount;
                this.hiZWidth = width;
                this.hiZHeight = height;
                return this;
            }

            public Builder lodTuning(
                    int microMax, int microCutoutMax, int lodDistances, int lodParams) {
                this.microMaxPixels = microMax;
                this.microCutoutMaxPixels = microCutoutMax;
                this.cutoutLodDistances = lodDistances;
                this.cutoutLodParams = lodParams;
                return this;
            }

            public Builder microThresholds(int microMax, int microCutoutMax) {
                this.microMaxPixels = microMax;
                this.microCutoutMaxPixels = microCutoutMax;
                return this;
            }

            public Builder activeSectionSlotCap(int cap) {
                this.activeSectionSlotCap = cap;
                return this;
            }

            public FrameUniforms build() {
                int tilesX = numTilesX >= 0 ? numTilesX : tileCount(Math.max(0, viewportWidth));
                int tilesY = numTilesY >= 0 ? numTilesY : tileCount(Math.max(0, viewportHeight));
                int hzW = hiZWidth >= 0 ? hiZWidth : viewportWidth;
                int hzH = hiZHeight >= 0 ? hiZHeight : viewportHeight;
                return new FrameUniforms(
                        new CameraBlock(
                                camRelViewProj,
                                frustumPlanes,
                                camSecX,
                                camSecY,
                                camSecZ,
                                activeSectionSlots,
                                camFracX,
                                camFracY,
                                camFracZ,
                                maxFrustumDistBlocks,
                                prevCamRelViewProj != null ? prevCamRelViewProj : camRelViewProj),
                        new ViewportBlock(viewportWidth, viewportHeight, tilesX, tilesY),
                        new FrameControls(
                                maxTileQuadIndicesPerBin,
                                debugModeId,
                                flags,
                                maxSetupQuads,
                                elapsedSeconds,
                                nearEpsilon,
                                bobMargin,
                                maxWorkItemsPerBin),
                        new HiZBlock(hiZPhaseMode, hiZMipCount, hzW, hzH),
                        new LodTuning(
                                microMaxPixels,
                                microCutoutMaxPixels,
                                cutoutLodDistances,
                                cutoutLodParams,
                                activeSectionSlotCap));
            }
        }
    }

    public static int packFrameFlags(int heavyTileChunkQuads) {
        return packFrameFlags(heavyTileChunkQuads, false);
    }

    public static int packFrameFlags(int heavyTileChunkQuads, boolean cloudLayerActive) {
        return packFrameFlags(heavyTileChunkQuads, cloudLayerActive, false);
    }

    public static int packFrameFlags(
            int heavyTileChunkQuads, boolean cloudLayerActive, boolean netherEntityLight) {
        requireField("heavyTileChunkQuads", heavyTileChunkQuads, HEAVY_TILE_CHUNK_MAX);
        return (heavyTileChunkQuads << 16)
                | (cloudLayerActive ? FRAME_FLAG_CLOUD_LAYER_ACTIVE : 0)
                | (netherEntityLight ? FRAME_FLAG_NETHER_ENTITY_LIGHT : 0);
    }

    public static boolean isCloudLayerActive(int flags) {
        return (flags & FRAME_FLAG_CLOUD_LAYER_ACTIVE) != 0;
    }

    public static boolean isNetherEntityLight(int flags) {
        return (flags & FRAME_FLAG_NETHER_ENTITY_LIGHT) != 0;
    }

    public static boolean isVanillaSolidFallback(int flags) {
        return (flags & FRAME_FLAG_VANILLA_SOLID_FALLBACK) != 0;
    }

    public static boolean isCameraSubmerged(int flags) {
        return (flags & FRAME_FLAG_CAMERA_SUBMERGED) != 0;
    }

    public static int decodeHeavyTileChunkQuads(int flags) {
        return (flags >>> 16) & HEAVY_TILE_CHUNK_MAX;
    }

    public static float computeLodFocalGain(float projM11) {
        if (!Float.isFinite(projM11) || Math.abs(projM11) <= 1e-4f) {
            return 1.0f;
        }
        return Math.clamp(
                Math.abs(projM11) / REFERENCE_FOCAL_P11, MIN_LOD_FOCAL_GAIN, MAX_LOD_FOCAL_GAIN);
    }

    public static int packLodFocalGain(float gain) {
        if (!Float.isFinite(gain) || gain <= 0.0f) {
            return Float.floatToRawIntBits(1.0f);
        }
        return Float.floatToRawIntBits(Math.clamp(gain, MIN_LOD_FOCAL_GAIN, MAX_LOD_FOCAL_GAIN));
    }

    /**
     * Packs physical Micro-LOD focal scale {@code S_micro = f_y / (eps_px * k_micro)} into {@code
     * tuningParams.z}.
     */
    public static int packMicroFocalScale(float scale) {
        if (!Float.isFinite(scale) || scale <= 0.0f) {
            return Float.floatToRawIntBits(REFERENCE_MICRO_SCALE);
        }
        return Float.floatToRawIntBits(
                Math.clamp(
                        scale,
                        MIN_LOD_FOCAL_GAIN * REFERENCE_MICRO_SCALE,
                        MAX_LOD_FOCAL_GAIN * REFERENCE_MICRO_SCALE));
    }

    /** Decodes physical Micro-LOD focal scale {@code S_micro} from {@code tuningParams.z}. */
    public static float decodeMicroFocalScale(int packed) {
        if (packed == 0) {
            return REFERENCE_MICRO_SCALE;
        }
        float v = Float.intBitsToFloat(packed);
        if (!Float.isFinite(v) || v <= 0.0f) {
            return REFERENCE_MICRO_SCALE;
        }
        if (v >= 32.0f) {
            return Math.clamp(
                    v,
                    MIN_LOD_FOCAL_GAIN * REFERENCE_MICRO_SCALE,
                    MAX_LOD_FOCAL_GAIN * REFERENCE_MICRO_SCALE);
        }
        return Math.clamp(v, MIN_LOD_FOCAL_GAIN, MAX_LOD_FOCAL_GAIN) * REFERENCE_MICRO_SCALE;
    }

    public static float decodeLodFocalGain(int packed) {
        if (packed == 0) {
            return 1.0f;
        }
        float v = Float.intBitsToFloat(packed);
        if (!Float.isFinite(v) || v <= 0.0f) {
            return 1.0f;
        }
        float gain = v >= 32.0f ? (v / REFERENCE_MICRO_SCALE) : v;
        return Math.clamp(gain, MIN_LOD_FOCAL_GAIN, MAX_LOD_FOCAL_GAIN);
    }

    private static void requireField(String name, int value, int max) {
        if (value < 0 || value > max) {
            throw new IllegalArgumentException(name + " must be in [0, " + max + "], got " + value);
        }
    }

    public static int tileCount(int pixels) {
        if (pixels < 0) {
            throw new IllegalArgumentException("pixels must be >= 0, got " + pixels);
        }
        return (pixels + TILE_SIZE - 1) / TILE_SIZE;
    }

    public static void patchHiZPhaseMode(ByteBuffer buf, int byteOffset, int phaseMode) {
        LayoutBuffers.requireRange("phaseMode", phaseMode, 0, 2);
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putInt(byteOffset + OFFSET_HIZ_PARAMS, phaseMode);
    }

    /**
     * Validates that {@code buf} is non-null, little-endian, and has {@value #BYTE_SIZE} bytes at
     * {@code byteOffset}.
     */
    public static void requireWritable(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
    }

    /** Writes {@link FrameUniforms} in little-endian layout at {@code byteOffset}. */
    public static void writeTo(FrameUniforms u, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(u, "u");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        CameraBlock cam = u.camera();
        for (int i = 0; i < MATRIX_FLOATS; i++) {
            buf.putFloat(byteOffset + OFFSET_CAM_REL_VIEW_PROJ + i * 4, cam.camRelViewProj[i]);
            buf.putFloat(
                    byteOffset + OFFSET_PREV_CAM_REL_VIEW_PROJ + i * 4, cam.prevCamRelViewProj[i]);
        }
        for (int i = 0; i < FRUSTUM_FLOATS; i++) {
            buf.putFloat(byteOffset + OFFSET_FRUSTUM_PLANES + i * 4, cam.frustumPlanes[i]);
        }
        ViewportBlock vp = u.viewport();
        FrameControls ctrl = u.controls();
        HiZBlock hz = u.hiZ();
        LodTuning lod = u.lodTuning();
        writeScalarBlocks(
                buf,
                byteOffset,
                cam.camSecX(),
                cam.camSecY(),
                cam.camSecZ(),
                cam.activeSectionSlots(),
                cam.camFracX(),
                cam.camFracY(),
                cam.camFracZ(),
                cam.maxFrustumDistBlocks(),
                vp.viewportWidth(),
                vp.viewportHeight(),
                vp.numTilesX(),
                vp.numTilesY(),
                ctrl.maxTileQuadIndicesPerBin(),
                ctrl.debugModeId(),
                ctrl.flags(),
                ctrl.maxSetupQuads(),
                ctrl.elapsedSeconds(),
                ctrl.nearEpsilon(),
                ctrl.bobMargin(),
                ctrl.maxWorkItemsPerBin(),
                hz.hiZPhaseMode(),
                hz.hiZMipCount(),
                hz.hiZWidth(),
                hz.hiZHeight(),
                lod.microMaxPixels(),
                lod.microCutoutMaxPixels(),
                lod.cutoutLodDistances(),
                lod.cutoutLodParams(),
                lod.activeSectionSlotCap());
    }

    /**
     * Zero-allocation direct writer for scalar, integer, and packed-tuning blocks of {@code
     * FrameUniforms} ({@code [OFFSET_CAM_SECTION_AND_SLOTS .. BYTE_SIZE)}) with full validation
     * parity against {@link FrameUniforms}.
     */
    public static void writeScalarBlocks(
            ByteBuffer buf,
            int byteOffset,
            int camSecX,
            int camSecY,
            int camSecZ,
            int activeSectionSlots,
            float camFracX,
            float camFracY,
            float camFracZ,
            float maxFrustumDistBlocks,
            int viewportWidth,
            int viewportHeight,
            int numTilesX,
            int numTilesY,
            int maxTileQuadIndicesPerBin,
            int debugModeId,
            int flags,
            int maxSetupQuads,
            float elapsedSeconds,
            float nearEpsilon,
            float bobMargin,
            float maxWorkItemsPerBin,
            int hiZPhaseMode,
            int hiZMipCount,
            int hiZWidth,
            int hiZHeight,
            int microMaxPixels,
            int microCutoutMaxPixels,
            int cutoutLodDistances,
            int cutoutLodParams,
            int activeSectionSlotCap) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        LayoutBuffers.requireRange(
                "activeSectionSlots", activeSectionSlots, 0, PrimId.ABI_MAX_OWNER_SLOTS);
        CameraBlock.validateFrac("camFracX", camFracX);
        CameraBlock.validateFrac("camFracY", camFracY);
        CameraBlock.validateFrac("camFracZ", camFracZ);
        if (!Float.isFinite(maxFrustumDistBlocks) || maxFrustumDistBlocks <= 0.0f) {
            throw new IllegalArgumentException("maxFrustumDistBlocks must be > 0");
        }
        LayoutBuffers.requireRange("maxSetupQuads", maxSetupQuads, 1, MAX_RASTER_QUADS);
        if (!Float.isFinite(nearEpsilon) || nearEpsilon <= 0.0f) {
            throw new IllegalArgumentException("nearEpsilon must be > 0");
        }
        if (!Float.isFinite(bobMargin) || bobMargin < 0.0f) {
            throw new IllegalArgumentException("bobMargin must be >= 0");
        }
        LayoutBuffers.requireRange("hiZPhaseMode", hiZPhaseMode, 0, 2);
        if (hiZMipCount < 1) {
            throw new IllegalArgumentException("hiZMipCount must be >= 1, got " + hiZMipCount);
        }
        requireField("microMaxPixels", microMaxPixels, MICRO_THRESHOLD_MAX);
        requireField("microCutoutMaxPixels", microCutoutMaxPixels, MICRO_THRESHOLD_MAX);
        requireField("activeSectionSlotCap", activeSectionSlotCap, PrimId.ABI_MAX_OWNER_SLOTS);

        buf.putInt(byteOffset + OFFSET_CAM_SECTION_AND_SLOTS, camSecX);
        buf.putInt(byteOffset + OFFSET_CAM_SECTION_AND_SLOTS + 4, camSecY);
        buf.putInt(byteOffset + OFFSET_CAM_SECTION_AND_SLOTS + 8, camSecZ);
        buf.putInt(byteOffset + OFFSET_CAM_SECTION_AND_SLOTS + 12, activeSectionSlots);

        buf.putFloat(byteOffset + OFFSET_CAM_FRAC_AND_MAX_DIST, camFracX);
        buf.putFloat(byteOffset + OFFSET_CAM_FRAC_AND_MAX_DIST + 4, camFracY);
        buf.putFloat(byteOffset + OFFSET_CAM_FRAC_AND_MAX_DIST + 8, camFracZ);
        buf.putFloat(byteOffset + OFFSET_CAM_FRAC_AND_MAX_DIST + 12, maxFrustumDistBlocks);

        buf.putInt(byteOffset + OFFSET_VIEWPORT_AND_TILES, viewportWidth);
        buf.putInt(byteOffset + OFFSET_VIEWPORT_AND_TILES + 4, viewportHeight);
        buf.putInt(byteOffset + OFFSET_VIEWPORT_AND_TILES + 8, numTilesX);
        buf.putInt(byteOffset + OFFSET_VIEWPORT_AND_TILES + 12, numTilesY);

        buf.putInt(byteOffset + OFFSET_BIN_AND_DEBUG, maxTileQuadIndicesPerBin);
        buf.putInt(byteOffset + OFFSET_BIN_AND_DEBUG + 4, debugModeId);
        buf.putInt(byteOffset + OFFSET_BIN_AND_DEBUG + 8, flags);
        buf.putInt(byteOffset + OFFSET_BIN_AND_DEBUG + 12, maxSetupQuads);

        buf.putFloat(byteOffset + OFFSET_TIMING_AND_CLIP, elapsedSeconds);
        buf.putFloat(byteOffset + OFFSET_TIMING_AND_CLIP + 4, nearEpsilon);
        buf.putFloat(byteOffset + OFFSET_TIMING_AND_CLIP + 8, bobMargin);
        buf.putFloat(byteOffset + OFFSET_TIMING_AND_CLIP + 12, maxWorkItemsPerBin);

        buf.putInt(byteOffset + OFFSET_HIZ_PARAMS, hiZPhaseMode);
        buf.putInt(byteOffset + OFFSET_HIZ_PARAMS + 4, hiZMipCount);
        buf.putInt(byteOffset + OFFSET_HIZ_PARAMS + 8, hiZWidth);
        buf.putInt(byteOffset + OFFSET_HIZ_PARAMS + 12, hiZHeight);

        int packedTuningX = (microMaxPixels & MICRO_THRESHOLD_MAX) | (activeSectionSlotCap << 8);
        buf.putInt(byteOffset + OFFSET_TUNING_PARAMS, packedTuningX);
        buf.putInt(byteOffset + OFFSET_TUNING_PARAMS + 4, microCutoutMaxPixels);
        buf.putInt(byteOffset + OFFSET_TUNING_PARAMS + 8, cutoutLodDistances);
        buf.putInt(byteOffset + OFFSET_TUNING_PARAMS + 12, cutoutLodParams);
    }

    /**
     * Zero-allocation helper writing one normalized {@code float4(nx, ny, nz, d)} plane into {@code
     * buf}.
     */
    public static void writeNormalizedPlane(
            ByteBuffer buf, int byteOffset, float nx, float ny, float nz, float d) {
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len > 1e-12f) {
            float inv = 1.0f / len;
            buf.putFloat(byteOffset, nx * inv);
            buf.putFloat(byteOffset + 4, ny * inv);
            buf.putFloat(byteOffset + 8, nz * inv);
            buf.putFloat(byteOffset + 12, d * inv);
        } else {
            buf.putFloat(byteOffset, 0.0f);
            buf.putFloat(byteOffset + 4, 0.0f);
            buf.putFloat(byteOffset + 8, 0.0f);
            buf.putFloat(byteOffset + 12, 0.0f);
        }
    }

    /** Reads {@link FrameUniforms} from little-endian layout at {@code byteOffset}. */
    public static FrameUniforms readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        float[] mat = new float[MATRIX_FLOATS];
        float[] prevMat = new float[MATRIX_FLOATS];
        for (int i = 0; i < MATRIX_FLOATS; i++) {
            mat[i] = buf.getFloat(byteOffset + OFFSET_CAM_REL_VIEW_PROJ + i * 4);
            prevMat[i] = buf.getFloat(byteOffset + OFFSET_PREV_CAM_REL_VIEW_PROJ + i * 4);
        }
        float[] planes = new float[FRUSTUM_FLOATS];
        for (int i = 0; i < FRUSTUM_FLOATS; i++) {
            planes[i] = buf.getFloat(byteOffset + OFFSET_FRUSTUM_PLANES + i * 4);
        }
        return new FrameUniforms(
                new CameraBlock(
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
                        prevMat),
                new ViewportBlock(
                        buf.getInt(byteOffset + OFFSET_VIEWPORT_AND_TILES),
                        buf.getInt(byteOffset + OFFSET_VIEWPORT_AND_TILES + 4),
                        buf.getInt(byteOffset + OFFSET_VIEWPORT_AND_TILES + 8),
                        buf.getInt(byteOffset + OFFSET_VIEWPORT_AND_TILES + 12)),
                new FrameControls(
                        buf.getInt(byteOffset + OFFSET_BIN_AND_DEBUG),
                        buf.getInt(byteOffset + OFFSET_BIN_AND_DEBUG + 4),
                        buf.getInt(byteOffset + OFFSET_BIN_AND_DEBUG + 8),
                        buf.getInt(byteOffset + OFFSET_BIN_AND_DEBUG + 12),
                        buf.getFloat(byteOffset + OFFSET_TIMING_AND_CLIP),
                        buf.getFloat(byteOffset + OFFSET_TIMING_AND_CLIP + 4),
                        buf.getFloat(byteOffset + OFFSET_TIMING_AND_CLIP + 8),
                        buf.getFloat(byteOffset + OFFSET_TIMING_AND_CLIP + 12)),
                new HiZBlock(
                        buf.getInt(byteOffset + OFFSET_HIZ_PARAMS),
                        buf.getInt(byteOffset + OFFSET_HIZ_PARAMS + 4),
                        buf.getInt(byteOffset + OFFSET_HIZ_PARAMS + 8),
                        buf.getInt(byteOffset + OFFSET_HIZ_PARAMS + 12)),
                new LodTuning(
                        buf.getInt(byteOffset + OFFSET_TUNING_PARAMS) & MICRO_THRESHOLD_MAX,
                        buf.getInt(byteOffset + OFFSET_TUNING_PARAMS + 4),
                        buf.getInt(byteOffset + OFFSET_TUNING_PARAMS + 8),
                        buf.getInt(byteOffset + OFFSET_TUNING_PARAMS + 12),
                        buf.getInt(byteOffset + OFFSET_TUNING_PARAMS) >>> 8));
    }
}
