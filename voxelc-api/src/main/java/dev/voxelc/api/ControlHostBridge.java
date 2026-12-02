package dev.voxelc.api;

import java.util.Map;

/**
 * Runtime control bridge exposed by the client host to an attached {@code voxelc-agent} Web Inspector.
 */
public interface ControlHostBridge {

    /** Config key for Cutout LOD master enable flag. */
    String KEY_CUTOUT_LOD_ENABLED = "cutoutLodEnabled";

    /** Default Cutout LOD master enable state. */
    boolean DEFAULT_CUTOUT_LOD_ENABLED = true;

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
}
