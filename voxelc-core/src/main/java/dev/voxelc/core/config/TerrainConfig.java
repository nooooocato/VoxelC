package dev.voxelc.core.config;

import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.layout.FrameUniformsLayout;

import java.util.Objects;

/**
 * Mutable runtime and startup-only terrain rendering configuration enforcing all Spec Section 3.6
 * bounds and unified ceiling constants ({@link FrameUniformsLayout#MAX_RASTER_QUADS},
 * {@link FrameUniformsLayout#MAX_RESIDENT_SECTIONS}).
 */
public final class TerrainConfig {

    public static final int MIN_FRUSTUM_DISTANCE = 2;
    public static final int MAX_FRUSTUM_DISTANCE = 256;
    public static final int MIN_RETENTION_DISTANCE = 0;
    public static final int MAX_RETENTION_DISTANCE = 256;
    public static final int MIN_UPLOADS_PER_FRAME = 1;
    public static final int MAX_UPLOADS_PER_FRAME_API = 256;
    public static final int MIN_SETUP_QUADS = 1;
    public static final int MAX_SETUP_QUADS = FrameUniformsLayout.MAX_RASTER_QUADS;
    public static final float MIN_NEAR_EPSILON_EXCLUSIVE = 0.001f;
    public static final float MAX_NEAR_EPSILON = 1.0f;
    public static final float MIN_BOB_MARGIN = 0.0f;
    public static final float MAX_BOB_MARGIN = 1.0f;
    public static final int MIN_RESIDENT_SECTIONS = 1;
    public static final int MAX_RESIDENT_SECTIONS = FrameUniformsLayout.MAX_RESIDENT_SECTIONS;

    public static final DebugViewMode DEFAULT_VIEW_MODE = DebugViewMode.SHADED;
    public static final boolean DEFAULT_TWO_PHASE_HIZ = true;
    public static final boolean DEFAULT_SUPPRESS_VANILLA = false;
    public static final boolean DEFAULT_DETAILED_F3 = false;
    public static final int DEFAULT_MAX_FRUSTUM_DISTANCE = 32;
    public static final int DEFAULT_OUT_OF_FRUSTUM_RETENTION_DISTANCE = 16;
    public static final int DEFAULT_MAX_UPLOADS_PER_FRAME = 16;
    public static final int DEFAULT_MAX_SETUP_QUADS = 2_097_152;
    public static final float DEFAULT_NEAR_EPSILON = 0.05f;
    public static final float DEFAULT_BOB_MARGIN = FrameUniformsLayout.DEFAULT_BOB_MARGIN;
    public static final int DEFAULT_QUAD_ARENA_CAPACITY_SLOTS = 4_194_304;
    public static final int DEFAULT_MAX_RESIDENT_SECTIONS = MAX_RESIDENT_SECTIONS;

    private DebugViewMode viewMode = DEFAULT_VIEW_MODE;
    private boolean twoPhaseHiZEnabled = DEFAULT_TWO_PHASE_HIZ;
    private boolean suppressVanillaFullBlocks = DEFAULT_SUPPRESS_VANILLA;
    private boolean detailedF3Mode = DEFAULT_DETAILED_F3;
    private int maxFrustumDistance = DEFAULT_MAX_FRUSTUM_DISTANCE;
    private int outOfFrustumRetentionDistance = DEFAULT_OUT_OF_FRUSTUM_RETENTION_DISTANCE;
    private int maxUploadsPerFrame = DEFAULT_MAX_UPLOADS_PER_FRAME;
    private int maxSetupQuads = DEFAULT_MAX_SETUP_QUADS;
    private float nearEpsilon = DEFAULT_NEAR_EPSILON;
    private float bobMargin = DEFAULT_BOB_MARGIN;
    private boolean cutoutLodEnabled = ControlHostBridge.DEFAULT_CUTOUT_LOD_ENABLED;
    private int cutoutLodShell1MaxDist = ControlHostBridge.DEFAULT_CUTOUT_LOD_SHELL1_MAX_DIST;
    private int cutoutLodShell2MaxDist = ControlHostBridge.DEFAULT_CUTOUT_LOD_SHELL2_MAX_DIST;
    private int cutoutLodShell3MaxDist = ControlHostBridge.DEFAULT_CUTOUT_LOD_SHELL3_MAX_DIST;
    private int cutoutLodClutterMaxDist = ControlHostBridge.DEFAULT_CUTOUT_LOD_CLUTTER_MAX_DIST;
    private int cutoutLodOpaquePromoMaxPixels = ControlHostBridge.DEFAULT_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS;
    private int cutoutLodOverlayCullMaxPixels = ControlHostBridge.DEFAULT_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS;

    // Startup-only fields (not reset by resetDefaults())
    private int quadArenaCapacitySlots = DEFAULT_QUAD_ARENA_CAPACITY_SLOTS;
    private int maxResidentSections = DEFAULT_MAX_RESIDENT_SECTIONS;

    // Manual override tracking for auto-tuned solver fields
    private boolean maxFrustumDistanceOverridden;
    private boolean retentionDistanceOverridden;
    private boolean maxSetupQuadsOverridden;
    private boolean quadArenaCapacityOverridden;
    private boolean maxResidentSectionsOverridden;

    public DebugViewMode viewMode() {
        return viewMode;
    }

    public void setViewMode(DebugViewMode viewMode) {
        this.viewMode = Objects.requireNonNull(viewMode, "viewMode");
    }

    public boolean twoPhaseHiZEnabled() {
        return twoPhaseHiZEnabled;
    }

    public void setTwoPhaseHiZEnabled(boolean twoPhaseHiZEnabled) {
        this.twoPhaseHiZEnabled = twoPhaseHiZEnabled;
    }

    public boolean suppressVanillaFullBlocks() {
        return suppressVanillaFullBlocks;
    }

    public void setSuppressVanillaFullBlocks(boolean suppressVanillaFullBlocks) {
        this.suppressVanillaFullBlocks = suppressVanillaFullBlocks;
    }

    public boolean detailedF3Mode() {
        return detailedF3Mode;
    }

    public void setDetailedF3Mode(boolean detailedF3Mode) {
        this.detailedF3Mode = detailedF3Mode;
    }

    public int maxFrustumDistance() {
        return maxFrustumDistance;
    }

    public void setMaxFrustumDistance(int value) {
        requireIntRange("maxFrustumDistance", value, MIN_FRUSTUM_DISTANCE, MAX_FRUSTUM_DISTANCE);
        this.maxFrustumDistance = value;
        this.maxFrustumDistanceOverridden = true;
    }

    /**
     * Synchronizes {@link #maxFrustumDistance} with the client's active chunk render distance
     * unless the user has manually overridden {@code maxFrustumDistance}.
     *
     * @param chunkRenderDistance client render distance in chunks
     */
    public void applyAutoRenderDistance(int chunkRenderDistance) {
        if (!maxFrustumDistanceOverridden) {
            this.maxFrustumDistance = clampInt(
                    chunkRenderDistance, MIN_FRUSTUM_DISTANCE, MAX_FRUSTUM_DISTANCE);
        }
    }

    public int outOfFrustumRetentionDistance() {
        return outOfFrustumRetentionDistance;
    }

    public void setOutOfFrustumRetentionDistance(int value) {
        requireIntRange("outOfFrustumRetentionDistance", value, MIN_RETENTION_DISTANCE, MAX_RETENTION_DISTANCE);
        this.outOfFrustumRetentionDistance = value;
        this.retentionDistanceOverridden = true;
    }

    public int maxUploadsPerFrame() {
        return maxUploadsPerFrame;
    }

    public void setMaxUploadsPerFrame(int value) {
        if (value < MIN_UPLOADS_PER_FRAME) {
            throw new IllegalArgumentException("maxUploadsPerFrame must be >= 1, got " + value);
        }
        this.maxUploadsPerFrame = value;
    }

    public int maxSetupQuads() {
        return maxSetupQuads;
    }

    public void setMaxSetupQuads(int value) {
        requireIntRange("maxSetupQuads", value, MIN_SETUP_QUADS, MAX_SETUP_QUADS);
        this.maxSetupQuads = value;
        this.maxSetupQuadsOverridden = true;
    }

    public float nearEpsilon() {
        return nearEpsilon;
    }

    public void setNearEpsilon(float value) {
        if (!Float.isFinite(value) || value <= MIN_NEAR_EPSILON_EXCLUSIVE || value > MAX_NEAR_EPSILON) {
            throw new IllegalArgumentException(
                    "nearEpsilon must be in (0.001, 1.0], got " + value
            );
        }
        this.nearEpsilon = value;
    }

    public float bobMargin() {
        return bobMargin;
    }

    public void setBobMargin(float value) {
        if (!Float.isFinite(value) || value < MIN_BOB_MARGIN || value > MAX_BOB_MARGIN) {
            throw new IllegalArgumentException(
                    "bobMargin must be in [0.0, 1.0], got " + value
            );
        }
        this.bobMargin = value;
    }

    public boolean cutoutLodEnabled() {
        return cutoutLodEnabled;
    }

    public void setCutoutLodEnabled(boolean cutoutLodEnabled) {
        this.cutoutLodEnabled = cutoutLodEnabled;
    }

    public int cutoutLodShell1MaxDist() {
        return cutoutLodShell1MaxDist;
    }

    public void setCutoutLodShell1MaxDist(int value) {
        requireIntRange("cutoutLodShell1MaxDist", value, 0, FrameUniformsLayout.CUTOUT_PARAM_MAX);
        this.cutoutLodShell1MaxDist = value;
    }

    public int cutoutLodShell2MaxDist() {
        return cutoutLodShell2MaxDist;
    }

    public void setCutoutLodShell2MaxDist(int value) {
        requireIntRange("cutoutLodShell2MaxDist", value, 0, FrameUniformsLayout.CUTOUT_PARAM_MAX);
        this.cutoutLodShell2MaxDist = value;
    }

    public int cutoutLodShell3MaxDist() {
        return cutoutLodShell3MaxDist;
    }

    public void setCutoutLodShell3MaxDist(int value) {
        requireIntRange("cutoutLodShell3MaxDist", value, 0, FrameUniformsLayout.CUTOUT_PARAM_MAX);
        this.cutoutLodShell3MaxDist = value;
    }

    public int cutoutLodClutterMaxDist() {
        return cutoutLodClutterMaxDist;
    }

    public void setCutoutLodClutterMaxDist(int value) {
        requireIntRange("cutoutLodClutterMaxDist", value, 0, FrameUniformsLayout.CUTOUT_PARAM_MAX);
        this.cutoutLodClutterMaxDist = value;
    }

    public int cutoutLodOpaquePromoMaxPixels() {
        return cutoutLodOpaquePromoMaxPixels;
    }

    public void setCutoutLodOpaquePromoMaxPixels(int value) {
        requireIntRange("cutoutLodOpaquePromoMaxPixels", value, 0, FrameUniformsLayout.CUTOUT_PARAM_MAX);
        this.cutoutLodOpaquePromoMaxPixels = value;
    }

    public int cutoutLodOverlayCullMaxPixels() {
        return cutoutLodOverlayCullMaxPixels;
    }

    public void setCutoutLodOverlayCullMaxPixels(int value) {
        requireIntRange("cutoutLodOverlayCullMaxPixels", value, 0, FrameUniformsLayout.CUTOUT_PARAM_MAX);
        this.cutoutLodOverlayCullMaxPixels = value;
    }

    /** Packs active Cutout LOD distance thresholds into {@code FrameUniforms.tuningParams.z}. */
    public int packCutoutLodDistances() {
        return FrameUniformsLayout.packCutoutLodDistances(
                cutoutLodShell1MaxDist,
                cutoutLodShell2MaxDist,
                cutoutLodShell3MaxDist,
                cutoutLodClutterMaxDist);
    }

    /** Packs active Cutout LOD promotion/cull/dither/flag values into {@code FrameUniforms.tuningParams.w}. */
    public int packCutoutLodParams() {
        int flags = cutoutLodEnabled ? FrameUniformsLayout.CUTOUT_LOD_FLAG_ENABLE_ALL : 0;
        return FrameUniformsLayout.packCutoutLodParams(
                cutoutLodOpaquePromoMaxPixels,
                cutoutLodOverlayCullMaxPixels,
                FrameUniformsLayout.DEFAULT_DITHER_HALF_BAND_METERS,
                flags);
    }

    public int quadArenaCapacitySlots() {
        return quadArenaCapacitySlots;
    }

    public void setQuadArenaCapacitySlots(int value) {
        if (value <= 0) {
            throw new IllegalArgumentException("quadArenaCapacitySlots must be > 0, got " + value);
        }
        this.quadArenaCapacitySlots = value;
        this.quadArenaCapacityOverridden = true;
    }

    public int maxResidentSections() {
        return maxResidentSections;
    }

    public void setMaxResidentSections(int value) {
        requireIntRange("maxResidentSections", value, MIN_RESIDENT_SECTIONS, MAX_RESIDENT_SECTIONS);
        this.maxResidentSections = value;
        this.maxResidentSectionsOverridden = true;
    }

    /**
     * Returns whether vanilla terrain rendering is effectively suppressed given the active mode and F10 toggle.
     *
     * @return {@code true} if vanilla full blocks should be suppressed
     */
    public boolean isVanillaSuppressionEffective() {
        if (viewMode.autoSuppressesVanilla()) {
            return true;
        }
        return viewMode.isOverlay() && suppressVanillaFullBlocks;
    }

    /**
     * Applies solved hardware baseline values before GPU arena allocation, respecting any fields
     * that were manually overridden.
     *
     * @param solved adaptive solver output
     */
    public void applyAutoBaseline(AdaptiveParameterSolver.SolvedParameters solved) {
        Objects.requireNonNull(solved, "solved");
        if (!maxFrustumDistanceOverridden) {
            this.maxFrustumDistance = clampInt(
                    solved.maxFrustumDistance(),
                    MIN_FRUSTUM_DISTANCE,
                    MAX_FRUSTUM_DISTANCE
            );
        }
        if (!retentionDistanceOverridden) {
            this.outOfFrustumRetentionDistance = clampInt(
                    solved.outOfFrustumRetentionDistance(),
                    MIN_RETENTION_DISTANCE,
                    MAX_RETENTION_DISTANCE
            );
        }
        if (!maxSetupQuadsOverridden) {
            this.maxSetupQuads = clampInt(solved.maxSetupQuads(), MIN_SETUP_QUADS, MAX_SETUP_QUADS);
        }
        if (!quadArenaCapacityOverridden) {
            this.quadArenaCapacitySlots = Math.max(1, solved.quadArenaCapacitySlots());
        }
        if (!maxResidentSectionsOverridden) {
            this.maxResidentSections = clampInt(
                    solved.maxResidentSections(),
                    MIN_RESIDENT_SECTIONS,
                    MAX_RESIDENT_SECTIONS
            );
        }
    }

    /**
     * Resets all mutable runtime settings to Spec Section 3.6 defaults while preserving startup-only
     * arena capacity fields ({@link #quadArenaCapacitySlots()} and {@link #maxResidentSections()}).
     */
    public void resetDefaults() {
        this.viewMode = DEFAULT_VIEW_MODE;
        this.twoPhaseHiZEnabled = DEFAULT_TWO_PHASE_HIZ;
        this.suppressVanillaFullBlocks = DEFAULT_SUPPRESS_VANILLA;
        this.detailedF3Mode = DEFAULT_DETAILED_F3;
        this.maxFrustumDistance = DEFAULT_MAX_FRUSTUM_DISTANCE;
        this.outOfFrustumRetentionDistance = DEFAULT_OUT_OF_FRUSTUM_RETENTION_DISTANCE;
        this.maxUploadsPerFrame = DEFAULT_MAX_UPLOADS_PER_FRAME;
        this.maxSetupQuads = DEFAULT_MAX_SETUP_QUADS;
        this.nearEpsilon = DEFAULT_NEAR_EPSILON;
        this.bobMargin = DEFAULT_BOB_MARGIN;
        this.cutoutLodEnabled = ControlHostBridge.DEFAULT_CUTOUT_LOD_ENABLED;
        this.cutoutLodShell1MaxDist = ControlHostBridge.DEFAULT_CUTOUT_LOD_SHELL1_MAX_DIST;
        this.cutoutLodShell2MaxDist = ControlHostBridge.DEFAULT_CUTOUT_LOD_SHELL2_MAX_DIST;
        this.cutoutLodShell3MaxDist = ControlHostBridge.DEFAULT_CUTOUT_LOD_SHELL3_MAX_DIST;
        this.cutoutLodClutterMaxDist = ControlHostBridge.DEFAULT_CUTOUT_LOD_CLUTTER_MAX_DIST;
        this.cutoutLodOpaquePromoMaxPixels = ControlHostBridge.DEFAULT_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS;
        this.cutoutLodOverlayCullMaxPixels = ControlHostBridge.DEFAULT_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS;
        this.maxFrustumDistanceOverridden = false;
        this.retentionDistanceOverridden = false;
        this.maxSetupQuadsOverridden = false;
    }

    private static void requireIntRange(String name, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(
                    name + " must be in [" + min + ", " + max + "], got " + value
            );
        }
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
