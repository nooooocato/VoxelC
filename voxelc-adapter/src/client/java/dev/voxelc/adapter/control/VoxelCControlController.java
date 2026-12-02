package dev.voxelc.adapter.control;

import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runtime control controller implementing {@link ControlHostBridge} for F7–F10 keybinds,
 * Web Inspector configuration mutations, and fail-safe {@code INIT_FAILED} recovery
 * (Spec Sections 3.1, 3.2, 3.6 &amp; 4.5).
 */
public final class VoxelCControlController implements ControlHostBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");

    /**
     * Client-side side-effect hooks invoked by {@link VoxelCControlController}, decoupled from
     * Minecraft runtime singletons for headless unit testing.
     */
    public interface ClientRuntimeHooks {
        /** Triggers {@code LevelRenderer.allChanged()} / full terrain section rebuild. */
        boolean rebuildSections();

        /** Forces an unconditional section geometry rebuild (used by Web Inspector Rebuild Sections action). */
        default boolean forceRebuildSections() {
            return rebuildSections();
        }

        /** Executes an immediate shader reload (used when {@link DebugViewMode#OFF}). */
        boolean reloadShadersImmediate();

        /** Queues an asynchronous shader reload for the next active frame. */
        boolean queueShaderReloadNextFrame();

        /** Notifies the host that an uncaught frame error forced fallback to {@code INIT_FAILED}. */
        default void onInitFailed(Throwable error) {
        }

        /** Inspects the crosshair target block/entity and returns a formatted diagnostic report. */
        default String inspectCrosshair() {
            return "";
        }
    }

    private final TerrainConfig config;
    private final ClientRuntimeHooks hooks;
    private volatile CapabilityEvaluator.BackendStatus backendStatus = CapabilityEvaluator.BackendStatus.ACTIVE;
    private volatile String failureReason = "";

    /**
     * Creates a new control controller bound to {@code config} and {@code hooks}.
     *
     * @param config mutable terrain configuration
     * @param hooks  client runtime hooks
     */
    public VoxelCControlController(TerrainConfig config, ClientRuntimeHooks hooks) {
        this.config = Objects.requireNonNull(config, "config");
        this.hooks = Objects.requireNonNull(hooks, "hooks");
    }

    /**
     * Returns the underlying {@link TerrainConfig}.
     *
     * @return terrain configuration
     */
    public TerrainConfig config() {
        return config;
    }

    /**
     * Returns the current backend capability/failure status.
     *
     * @return backend status
     */
    public CapabilityEvaluator.BackendStatus backendStatus() {
        return backendStatus;
    }

    /**
     * Updates the current backend status (e.g. after hardware capability evaluation).
     *
     * @param status new backend status
     * @param reason diagnostic reason
     */
    public void setBackendStatus(CapabilityEvaluator.BackendStatus status, String reason) {
        Objects.requireNonNull(status, "status");
        String normalizedReason = reason == null ? "" : reason;
        CapabilityEvaluator.BackendStatus previous = this.backendStatus;
        this.backendStatus = status;
        this.failureReason = normalizedReason;
        if (previous != status) {
            if (status == CapabilityEvaluator.BackendStatus.ACTIVE) {
                LOGGER.info("[VoxelC] Backend status: {} -> ACTIVE", previous);
            } else {
                LOGGER.warn("[VoxelC] Backend status: {} -> {} ({})", previous, status, normalizedReason);
            }
        }
    }

    /**
     * Returns the failure reason when {@link #backendStatus()} is {@code INIT_FAILED} or inactive.
     *
     * @return diagnostic reason (empty if active)
     */
    public String failureReason() {
        return failureReason;
    }

    /**
     * Handles F7: toggles detailed F3 diagnostic mode.
     *
     * @return new detailed F3 state
     */
    public boolean toggleDetailedF3() {
        boolean next = !config.detailedF3Mode();
        config.setDetailedF3Mode(next);
        boolean attached = DiagnosticsSpi.isAgentAttached();
        LOGGER.info("[VoxelC] F7 detailed F3: {} (agentAttached={})", next ? "ON" : "OFF", attached);
        if (next && !attached) {
            LOGGER.warn("[VoxelC] F7 detailed F3 is ON, but voxelc-agent is NOT attached; launch with :voxelc-adapter:runClientWithAgent for the 19-line HUD and Web Inspector.");
        }
        return next;
    }

    /**
     * Handles F8 ({@code reverse == false}) and Shift+F8 ({@code reverse == true}): cycles
     * {@link DebugViewMode} and rebuilds terrain sections whenever effective vanilla suppression flips.
     *
     * @param reverse {@code true} for Shift+F8 backward cycle
     * @return newly selected {@link DebugViewMode}
     */
    public DebugViewMode cycleViewMode(boolean reverse) {
        DebugViewMode next = reverse ? config.viewMode().previous() : config.viewMode().next();
        setViewMode(next);
        return next;
    }

    /**
     * Handles F10: toggles manual vanilla full-block suppression in debug views and triggers
     * a section rebuild ({@code allChanged()}).
     *
     * @return new manual suppression toggle state
     */
    public boolean toggleManualVanillaSuppression() {
        boolean wasSuppressed = isVanillaSuppressionEffective();
        boolean next = !config.suppressVanillaFullBlocks();
        config.setSuppressVanillaFullBlocks(next);
        boolean effective = isVanillaSuppressionEffective();
        LOGGER.info(
                "[VoxelC] F10 manual vanilla suppression: {} (viewMode={}, effective={})",
                next ? "ON" : "OFF",
                config.viewMode().name(),
                effective
        );
        if (wasSuppressed != effective) {
            hooks.rebuildSections();
        }
        return next;
    }

    /**
     * Fail-safe handler invoked on any uncaught {@link Throwable} during frame execution (Spec Section 4.5).
     * Immediately marks {@link CapabilityEvaluator.BackendStatus#INIT_FAILED}, switches to
     * {@link DebugViewMode#OFF}, restores vanilla terrain rendering, and logs the failure.
     *
     * @param error uncaught throwable from frame execution
     */
    public void onFrameThrowable(Throwable error) {
        Objects.requireNonNull(error, "error");
        boolean wasSuppressed = isVanillaSuppressionEffective();
        String msg = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
        this.backendStatus = CapabilityEvaluator.BackendStatus.INIT_FAILED;
        this.failureReason = msg;
        config.setViewMode(DebugViewMode.OFF);
        LOGGER.error("VoxelC frame execution failed; falling back to vanilla rendering: {}", msg, error);
        if (wasSuppressed) {
            hooks.rebuildSections();
        }
        hooks.onInitFailed(error);
    }

    @Override
    public DebugViewMode viewMode() {
        return config.viewMode();
    }

    @Override
    public void setViewMode(DebugViewMode mode) {
        Objects.requireNonNull(mode, "mode");
        DebugViewMode previous = config.viewMode();
        boolean wasSuppressed = isVanillaSuppressionEffective();
        config.setViewMode(mode);
        boolean nowSuppressed = isVanillaSuppressionEffective();
        LOGGER.info(
                "[VoxelC] ViewMode: {} -> {} (backend={}, suppression={})",
                previous.name(),
                mode.name(),
                backendStatus.name(),
                nowSuppressed ? "ON" : "OFF"
        );
        if (mode.isEnabled() && backendStatus != CapabilityEvaluator.BackendStatus.ACTIVE) {
            LOGGER.warn(
                    "[VoxelC] ViewMode {} selected while backend is {} ({})",
                    mode.name(),
                    backendStatus.name(),
                    failureReason.isBlank() ? "no detail" : failureReason
            );
        }
        if (wasSuppressed != nowSuppressed) {
            hooks.rebuildSections();
        }
    }

    @Override
    public boolean isVanillaSuppressionEffective() {
        if (backendStatus != CapabilityEvaluator.BackendStatus.ACTIVE) {
            return false;
        }
        return config.isVanillaSuppressionEffective();
    }

    @Override
    public boolean rebuildSections() {
        return hooks.forceRebuildSections();
    }

    @Override
    public boolean reloadShaders() {
        boolean accepted = hooks.queueShaderReloadNextFrame();
        LOGGER.info("[VoxelC] F9 shader reload (async-queued): accepted={}", accepted);
        return accepted;
    }

    @Override
    public String inspectCrosshair() {
        return hooks.inspectCrosshair();
    }

    @Override
    public boolean resetDefaults() {
        boolean wasSuppressed = isVanillaSuppressionEffective();
        config.resetDefaults();
        boolean nowSuppressed = isVanillaSuppressionEffective();
        if (wasSuppressed != nowSuppressed) {
            hooks.rebuildSections();
        }
        return true;
    }

    @Override
    public Map<String, Object> configValues() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("viewMode", config.viewMode().name());
        values.put("twoPhaseHiZEnabled", config.twoPhaseHiZEnabled());
        values.put("suppressVanillaFullBlocks", config.suppressVanillaFullBlocks());
        values.put("detailedF3Mode", config.detailedF3Mode());
        values.put("maxFrustumDistance", config.maxFrustumDistance());
        values.put("outOfFrustumRetentionDistance", config.outOfFrustumRetentionDistance());
        values.put("maxUploadsPerFrame", config.maxUploadsPerFrame());
        values.put("maxSetupQuads", config.maxSetupQuads());
        values.put("nearEpsilon", config.nearEpsilon());
        values.put("bobMargin", config.bobMargin());
        values.put(KEY_CUTOUT_LOD_ENABLED, config.cutoutLodEnabled());
        values.put(KEY_CUTOUT_LOD_SHELL1_MAX_DIST, config.cutoutLodShell1MaxDist());
        values.put(KEY_CUTOUT_LOD_SHELL2_MAX_DIST, config.cutoutLodShell2MaxDist());
        values.put(KEY_CUTOUT_LOD_SHELL3_MAX_DIST, config.cutoutLodShell3MaxDist());
        values.put(KEY_CUTOUT_LOD_CLUTTER_MAX_DIST, config.cutoutLodClutterMaxDist());
        values.put(KEY_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS, config.cutoutLodOpaquePromoMaxPixels());
        values.put(KEY_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS, config.cutoutLodOverlayCullMaxPixels());
        values.put("quadArenaCapacitySlots", config.quadArenaCapacitySlots());
        values.put("maxResidentSections", config.maxResidentSections());
        return Map.copyOf(values);
    }

    @Override
    public Map<String, Object> configDefaults() {
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("viewMode", TerrainConfig.DEFAULT_VIEW_MODE.name());
        defaults.put("twoPhaseHiZEnabled", TerrainConfig.DEFAULT_TWO_PHASE_HIZ);
        defaults.put("suppressVanillaFullBlocks", TerrainConfig.DEFAULT_SUPPRESS_VANILLA);
        defaults.put("detailedF3Mode", TerrainConfig.DEFAULT_DETAILED_F3);
        defaults.put("maxFrustumDistance", TerrainConfig.DEFAULT_MAX_FRUSTUM_DISTANCE);
        defaults.put("outOfFrustumRetentionDistance", TerrainConfig.DEFAULT_OUT_OF_FRUSTUM_RETENTION_DISTANCE);
        defaults.put("maxUploadsPerFrame", TerrainConfig.DEFAULT_MAX_UPLOADS_PER_FRAME);
        defaults.put("maxSetupQuads", TerrainConfig.DEFAULT_MAX_SETUP_QUADS);
        defaults.put("nearEpsilon", TerrainConfig.DEFAULT_NEAR_EPSILON);
        defaults.put("bobMargin", TerrainConfig.DEFAULT_BOB_MARGIN);
        defaults.put(KEY_CUTOUT_LOD_ENABLED, DEFAULT_CUTOUT_LOD_ENABLED);
        defaults.put(KEY_CUTOUT_LOD_SHELL1_MAX_DIST, DEFAULT_CUTOUT_LOD_SHELL1_MAX_DIST);
        defaults.put(KEY_CUTOUT_LOD_SHELL2_MAX_DIST, DEFAULT_CUTOUT_LOD_SHELL2_MAX_DIST);
        defaults.put(KEY_CUTOUT_LOD_SHELL3_MAX_DIST, DEFAULT_CUTOUT_LOD_SHELL3_MAX_DIST);
        defaults.put(KEY_CUTOUT_LOD_CLUTTER_MAX_DIST, DEFAULT_CUTOUT_LOD_CLUTTER_MAX_DIST);
        defaults.put(KEY_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS, DEFAULT_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS);
        defaults.put(KEY_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS, DEFAULT_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS);
        defaults.put("quadArenaCapacitySlots", TerrainConfig.DEFAULT_QUAD_ARENA_CAPACITY_SLOTS);
        defaults.put("maxResidentSections", TerrainConfig.DEFAULT_MAX_RESIDENT_SECTIONS);
        return Map.copyOf(defaults);
    }

    @Override
    public boolean applyConfigPatch(Map<String, Object> patch) {
        Objects.requireNonNull(patch, "patch");
        if (patch.isEmpty()) {
            return true;
        }
        // Validate all entries before mutating config (atomic update per Spec Section 3.6).
        TerrainConfig staged = copyMutableConfig(config);
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            applySingleKey(staged, entry.getKey(), entry.getValue());
        }

        boolean wasSuppressed = isVanillaSuppressionEffective();
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            applySingleKey(config, entry.getKey(), entry.getValue());
        }
        boolean nowSuppressed = isVanillaSuppressionEffective();
        if (wasSuppressed != nowSuppressed) {
            hooks.rebuildSections();
        }
        return true;
    }

    private static TerrainConfig copyMutableConfig(TerrainConfig src) {
        TerrainConfig copy = new TerrainConfig();
        copy.setViewMode(src.viewMode());
        copy.setTwoPhaseHiZEnabled(src.twoPhaseHiZEnabled());
        copy.setSuppressVanillaFullBlocks(src.suppressVanillaFullBlocks());
        copy.setDetailedF3Mode(src.detailedF3Mode());
        copy.setMaxFrustumDistance(src.maxFrustumDistance());
        copy.setOutOfFrustumRetentionDistance(src.outOfFrustumRetentionDistance());
        copy.setMaxUploadsPerFrame(src.maxUploadsPerFrame());
        copy.setMaxSetupQuads(src.maxSetupQuads());
        copy.setNearEpsilon(src.nearEpsilon());
        copy.setBobMargin(src.bobMargin());
        copy.setCutoutLodEnabled(src.cutoutLodEnabled());
        copy.setCutoutLodShell1MaxDist(src.cutoutLodShell1MaxDist());
        copy.setCutoutLodShell2MaxDist(src.cutoutLodShell2MaxDist());
        copy.setCutoutLodShell3MaxDist(src.cutoutLodShell3MaxDist());
        copy.setCutoutLodClutterMaxDist(src.cutoutLodClutterMaxDist());
        copy.setCutoutLodOpaquePromoMaxPixels(src.cutoutLodOpaquePromoMaxPixels());
        copy.setCutoutLodOverlayCullMaxPixels(src.cutoutLodOverlayCullMaxPixels());
        return copy;
    }

    private static void applySingleKey(TerrainConfig target, String key, Object rawValue) {
        if (rawValue == null) {
            throw new IllegalArgumentException("Null value for config key: " + key);
        }
        switch (key) {
            case "viewMode" -> {
                if (rawValue instanceof DebugViewMode mode) {
                    target.setViewMode(mode);
                } else if (rawValue instanceof String name) {
                    DebugViewMode parsed = DebugViewMode.fromNameIgnoreCase(name)
                            .orElseThrow(() -> new IllegalArgumentException("Unknown viewMode: " + name));
                    target.setViewMode(parsed);
                } else {
                    throw new IllegalArgumentException("Invalid viewMode value type");
                }
            }
            case "twoPhaseHiZEnabled" -> target.setTwoPhaseHiZEnabled(requireBoolean(key, rawValue));
            case "suppressVanillaFullBlocks" -> target.setSuppressVanillaFullBlocks(requireBoolean(key, rawValue));
            case "detailedF3Mode" -> target.setDetailedF3Mode(requireBoolean(key, rawValue));
            case "maxFrustumDistance" -> target.setMaxFrustumDistance(requireInt(key, rawValue));
            case "outOfFrustumRetentionDistance" -> target.setOutOfFrustumRetentionDistance(requireInt(key, rawValue));
            case "maxUploadsPerFrame" -> {
                int v = requireInt(key, rawValue);
                if (v > TerrainConfig.MAX_UPLOADS_PER_FRAME_API) {
                    throw new IllegalArgumentException("maxUploadsPerFrame exceeds API max 256: " + v);
                }
                target.setMaxUploadsPerFrame(v);
            }
            case "maxSetupQuads" -> target.setMaxSetupQuads(requireInt(key, rawValue));
            case "nearEpsilon" -> target.setNearEpsilon(requireFloat(key, rawValue));
            case "bobMargin" -> target.setBobMargin(requireFloat(key, rawValue));
            case KEY_CUTOUT_LOD_ENABLED -> target.setCutoutLodEnabled(requireBoolean(key, rawValue));
            case KEY_CUTOUT_LOD_SHELL1_MAX_DIST -> target.setCutoutLodShell1MaxDist(requireInt(key, rawValue));
            case KEY_CUTOUT_LOD_SHELL2_MAX_DIST -> target.setCutoutLodShell2MaxDist(requireInt(key, rawValue));
            case KEY_CUTOUT_LOD_SHELL3_MAX_DIST -> target.setCutoutLodShell3MaxDist(requireInt(key, rawValue));
            case KEY_CUTOUT_LOD_CLUTTER_MAX_DIST -> target.setCutoutLodClutterMaxDist(requireInt(key, rawValue));
            case KEY_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS ->
                    target.setCutoutLodOpaquePromoMaxPixels(requireInt(key, rawValue));
            case KEY_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS ->
                    target.setCutoutLodOverlayCullMaxPixels(requireInt(key, rawValue));
            default -> throw new IllegalArgumentException("Unknown or startup-only config key: " + key);
        }
    }

    private static boolean requireBoolean(String key, Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        throw new IllegalArgumentException("Expected boolean for " + key);
    }

    private static int requireInt(String key, Object value) {
        if (value instanceof Integer i) {
            return i;
        }
        if (value instanceof Long l && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
            return l.intValue();
        }
        throw new IllegalArgumentException("Expected integer for " + key);
    }

    private static float requireFloat(String key, Object value) {
        if (value instanceof Number n) {
            return n.floatValue();
        }
        throw new IllegalArgumentException("Expected float for " + key);
    }
}
