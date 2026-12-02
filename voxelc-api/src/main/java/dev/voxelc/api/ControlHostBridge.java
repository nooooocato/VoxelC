package dev.voxelc.api;

import java.util.Map;

/**
 * Runtime control bridge exposed by the client host to an attached {@code voxelc-agent} Web Inspector.
 */
public interface ControlHostBridge {

    /** Config key for Cutout LOD master enable flag. */
    String KEY_CUTOUT_LOD_ENABLED = "cutoutLodEnabled";
    /** Config key for Volumetric Shell 1 max distance (meters). */
    String KEY_CUTOUT_LOD_SHELL1_MAX_DIST = "cutoutLodShell1MaxDist";
    /** Config key for Volumetric Shell 2 max distance (meters). */
    String KEY_CUTOUT_LOD_SHELL2_MAX_DIST = "cutoutLodShell2MaxDist";
    /** Config key for Volumetric Shell 3 max distance (meters). */
    String KEY_CUTOUT_LOD_SHELL3_MAX_DIST = "cutoutLodShell3MaxDist";
    /** Config key for Non-Solid Clutter thinning distance (meters). */
    String KEY_CUTOUT_LOD_CLUTTER_MAX_DIST = "cutoutLodClutterMaxDist";
    /** Config key for Shell 0 opaque promotion pixel-area threshold. */
    String KEY_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS = "cutoutLodOpaquePromoMaxPixels";
    /** Config key for Solid-Backed Overlay culling pixel-area threshold. */
    String KEY_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS = "cutoutLodOverlayCullMaxPixels";

    /** Upper bound for uint8-packed Cutout LOD parameters. */
    int CUTOUT_LOD_PARAM_MAX = 255;

    /** Default Cutout LOD master enable state. */
    boolean DEFAULT_CUTOUT_LOD_ENABLED = true;
    /** Default Shell 1 max culling distance (meters, anchored above 1080p Nyquist ~48m). */
    int DEFAULT_CUTOUT_LOD_SHELL1_MAX_DIST = 72;
    /** Default Shell 2 max culling distance (meters). */
    int DEFAULT_CUTOUT_LOD_SHELL2_MAX_DIST = 44;
    /** Default Shell 3 max culling distance (meters). */
    int DEFAULT_CUTOUT_LOD_SHELL3_MAX_DIST = 24;
    /** Default Non-Solid Clutter thinning distance (meters). */
    int DEFAULT_CUTOUT_LOD_CLUTTER_MAX_DIST = 72;
    /** Default Shell 0 opaque promotion threshold (pixels). */
    int DEFAULT_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS = 16;
    /** Default Solid-Backed Overlay culling threshold (pixels). */
    int DEFAULT_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS = 1;

    /**
     * Zero-allocation no-op bridge used when no client host is registered.
     */
    ControlHostBridge NO_OP = new ControlHostBridge() {
        @Override
        public DebugViewMode viewMode() {
            return DebugViewMode.OFF;
        }

        @Override
        public void setViewMode(DebugViewMode mode) {
        }

        @Override
        public boolean isVanillaSuppressionEffective() {
            return false;
        }

        @Override
        public boolean rebuildSections() {
            return false;
        }

        @Override
        public boolean reloadShaders() {
            return false;
        }

        @Override
        public boolean resetDefaults() {
            return false;
        }

        @Override
        public Map<String, Object> configValues() {
            return Map.of();
        }

        @Override
        public Map<String, Object> configDefaults() {
            return Map.of();
        }

        @Override
        public boolean applyConfigPatch(Map<String, Object> patch) {
            return false;
        }
    };

    /**
     * Returns the active {@link DebugViewMode}.
     *
     * @return current view mode
     */
    DebugViewMode viewMode();

    /**
     * Updates the active {@link DebugViewMode}.
     *
     * @param mode target view mode
     */
    void setViewMode(DebugViewMode mode);

    /**
     * Returns whether vanilla terrain suppression is effectively active for the current mode and F10 toggle.
     *
     * @return {@code true} if vanilla terrain is currently suppressed
     */
    boolean isVanillaSuppressionEffective();

    /**
     * Requests a full terrain section rebuild on the client thread.
     *
     * @return {@code true} if the rebuild request was accepted
     */
    boolean rebuildSections();

    /**
     * Queues an asynchronous shader hot-reload.
     *
     * @return {@code true} if the reload request was accepted
     */
    boolean reloadShaders();

    /**
     * Resets mutable runtime configuration parameters to their defaults.
     *
     * @return {@code true} if defaults were restored
     */
    boolean resetDefaults();

    /**
     * Returns an immutable snapshot of current runtime configuration values.
     *
     * @return current configuration map
     */
    Map<String, Object> configValues();

    /**
     * Returns an immutable snapshot of default runtime configuration values.
     *
     * @return default configuration map
     */
    Map<String, Object> configDefaults();

    /**
     * Applies a validated partial runtime configuration patch atomically.
     *
     * @param patch key-value configuration updates
     * @return {@code true} if the patch was applied
     */
    boolean applyConfigPatch(Map<String, Object> patch);

    /**
     * Inspects the block or entity currently targeted by the client crosshair and returns a
     * formatted diagnostic report (or empty string if unavailable).
     *
     * @return diagnostic report text
     */
    default String inspectCrosshair() {
        return "";
    }

    /** @return whether Cutout LOD is enabled. */
    default boolean cutoutLodEnabled() {
        return configValues().get(KEY_CUTOUT_LOD_ENABLED) instanceof Boolean b
                ? b
                : DEFAULT_CUTOUT_LOD_ENABLED;
    }

    /** @param enabled master Cutout LOD enable flag. */
    default void setCutoutLodEnabled(boolean enabled) {
        applyConfigPatch(Map.of(KEY_CUTOUT_LOD_ENABLED, enabled));
    }

    /** @return Shell 1 max distance in meters ({@code 0..255}). */
    default int cutoutLodShell1MaxDist() {
        return readUint8Config(KEY_CUTOUT_LOD_SHELL1_MAX_DIST, DEFAULT_CUTOUT_LOD_SHELL1_MAX_DIST);
    }

    /** @param meters Shell 1 max distance in meters ({@code 0..255}). */
    default void setCutoutLodShell1MaxDist(int meters) {
        writeUint8Config(KEY_CUTOUT_LOD_SHELL1_MAX_DIST, meters);
    }

    /** @return Shell 2 max distance in meters ({@code 0..255}). */
    default int cutoutLodShell2MaxDist() {
        return readUint8Config(KEY_CUTOUT_LOD_SHELL2_MAX_DIST, DEFAULT_CUTOUT_LOD_SHELL2_MAX_DIST);
    }

    /** @param meters Shell 2 max distance in meters ({@code 0..255}). */
    default void setCutoutLodShell2MaxDist(int meters) {
        writeUint8Config(KEY_CUTOUT_LOD_SHELL2_MAX_DIST, meters);
    }

    /** @return Shell 3 max distance in meters ({@code 0..255}). */
    default int cutoutLodShell3MaxDist() {
        return readUint8Config(KEY_CUTOUT_LOD_SHELL3_MAX_DIST, DEFAULT_CUTOUT_LOD_SHELL3_MAX_DIST);
    }

    /** @param meters Shell 3 max distance in meters ({@code 0..255}). */
    default void setCutoutLodShell3MaxDist(int meters) {
        writeUint8Config(KEY_CUTOUT_LOD_SHELL3_MAX_DIST, meters);
    }

    /** @return Non-Solid Clutter thinning distance in meters ({@code 0..255}). */
    default int cutoutLodClutterMaxDist() {
        return readUint8Config(KEY_CUTOUT_LOD_CLUTTER_MAX_DIST, DEFAULT_CUTOUT_LOD_CLUTTER_MAX_DIST);
    }

    /** @param meters Non-Solid Clutter thinning distance in meters ({@code 0..255}). */
    default void setCutoutLodClutterMaxDist(int meters) {
        writeUint8Config(KEY_CUTOUT_LOD_CLUTTER_MAX_DIST, meters);
    }

    /** @return Shell 0 opaque promotion pixel-area threshold ({@code 0..255}). */
    default int cutoutLodOpaquePromoMaxPixels() {
        return readUint8Config(
                KEY_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS, DEFAULT_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS);
    }

    /** @param maxPixels Shell 0 opaque promotion pixel-area threshold ({@code 0..255}). */
    default void setCutoutLodOpaquePromoMaxPixels(int maxPixels) {
        writeUint8Config(KEY_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS, maxPixels);
    }

    /** @return Solid-Backed Overlay culling pixel-area threshold ({@code 0..255}). */
    default int cutoutLodOverlayCullMaxPixels() {
        return readUint8Config(
                KEY_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS, DEFAULT_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS);
    }

    /** @param maxPixels Solid-Backed Overlay culling pixel-area threshold ({@code 0..255}). */
    default void setCutoutLodOverlayCullMaxPixels(int maxPixels) {
        writeUint8Config(KEY_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS, maxPixels);
    }

    private int readUint8Config(String key, int fallback) {
        return configValues().get(key) instanceof Number n ? n.intValue() : fallback;
    }

    private void writeUint8Config(String key, int value) {
        if (value < 0 || value > CUTOUT_LOD_PARAM_MAX) {
            throw new IllegalArgumentException(
                    key + " must be in [0, " + CUTOUT_LOD_PARAM_MAX + "], got " + value);
        }
        applyConfigPatch(Map.of(key, value));
    }
}
