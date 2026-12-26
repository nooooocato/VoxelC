package dev.voxelc.adapter.control;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.LodPreset;
import dev.voxelc.core.config.ConfigResolver;
import dev.voxelc.core.config.VulkanCapabilityClamp;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.streaming.StreamingFreezeState;
import dev.voxelc.core.visibility.RenderDebugFilter;
import dev.voxelc.lod.LodPresetSolver;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runtime control controller implementing {@link ControlHostBridge} over the 7-layer {@link
 * ConfigTable} spine for F7–F10 keybinds, Web Inspector {@code SESSION}-only mutations, and
 * fail-safe {@code INIT_FAILED} recovery.
 */
public final class VoxelCControlController implements ControlHostBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");
    private static final int[] DEFAULT_BITS = ConfigTable.defaults().snapshotRawBits();

    /**
     * Client-side side-effect hooks decoupled from Minecraft runtime singletons for headless
     * testing.
     */
    public interface ClientRuntimeHooks {
        /** Triggers {@code LevelRenderer.allChanged()} / full terrain section rebuild. */
        boolean rebuildSections();

        /**
         * Forces an unconditional section geometry rebuild (used by Web Inspector Rebuild Sections
         * action).
         */
        default boolean forceRebuildSections() {
            return rebuildSections();
        }

        /** Queues an asynchronous shader reload for the next active frame. */
        boolean queueShaderReloadNextFrame();

        /**
         * Notifies the host that an uncaught frame error forced fallback to {@code INIT_FAILED}.
         */
        default void onInitFailed(Throwable error) {}

        /** Inspects the crosshair target block/entity and returns a formatted diagnostic report. */
        default String inspectCrosshair() {
            return "";
        }

        /** Notifies lifecycle participants whenever resolved {@link ConfigTable} changes. */
        default void onConfigChanged(ConfigTable config) {}
    }

    private final ConfigTable[] layers = new ConfigTable[ConfigKey.LAYER_COUNT];
    private final ConfigTable activeConfig;
    private final ClientRuntimeHooks hooks;
    private VulkanCapabilityClamp.HardwareLimits hardwareLimits;
    private HardwareSnapshot hardwareSnapshot;
    private AdaptiveParameterSolver.SolvedParameters lastSolvedBaseline;
    private int lastClientRenderDistance;
    private volatile CapabilityEvaluator.BackendStatus backendStatus =
            CapabilityEvaluator.BackendStatus.ACTIVE;
    private volatile String failureReason = "";
    private volatile RenderDebugFilter renderDebugFilter = RenderDebugFilter.ALL;
    private final StreamingFreezeState streamingFreezeState = new StreamingFreezeState();

    /**
     * Creates a control controller initialized from an existing {@link ConfigTable} (primarily for
     * tests).
     */
    public VoxelCControlController(ConfigTable initialConfig, ClientRuntimeHooks hooks) {
        this(initialConfig, null, VulkanCapabilityClamp.HardwareLimits.UNCONSTRAINED, hooks);
    }

    /**
     * Creates a control controller backed by explicit layered {@link ConfigTable}s and hardware
     * limits.
     */
    public VoxelCControlController(
            ConfigTable initialConfig,
            ConfigTable[] initialLayers,
            VulkanCapabilityClamp.HardwareLimits hardwareLimits,
            ClientRuntimeHooks hooks) {
        this.hooks = Objects.requireNonNull(hooks, "hooks");
        this.hardwareLimits =
                hardwareLimits != null
                        ? hardwareLimits
                        : VulkanCapabilityClamp.HardwareLimits.UNCONSTRAINED;
        for (int i = 0; i < ConfigKey.LAYER_COUNT; i++) {
            this.layers[i] =
                    (initialLayers != null && i < initialLayers.length && initialLayers[i] != null)
                            ? initialLayers[i].copy()
                            : (i == ConfigKey.LAYER_BUILTIN
                                    ? ConfigTable.defaults()
                                    : ConfigTable.emptyLayer());
        }
        if (initialConfig != null) {
            seedLayersFromInitial(initialConfig);
            this.activeConfig = initialConfig;
            reResolveIntoActive();
        } else {
            this.activeConfig = ConfigResolver.resolve(this.layers, this.hardwareLimits);
        }
    }

    private void seedLayersFromInitial(ConfigTable src) {
        for (ConfigKey key : ConfigKey.values()) {
            int layer = src.sourceLayer(key);
            if (layer > ConfigKey.LAYER_BUILTIN
                    && layer < ConfigKey.LAYER_COUNT
                    && src.isPresent(key)) {
                layers[layer].setRawBitsClamped(key, src.rawBits(key), layer, false);
            }
        }
    }

    private void reResolveIntoActive() {
        ConfigTable resolved = ConfigResolver.resolve(layers, hardwareLimits);
        activeConfig.copyFrom(resolved);
    }

    /**
     * Returns the standalone {@link StreamingFreezeState} FSM for dev streaming freeze &amp;
     * unfreeze reconciliation.
     */
    public StreamingFreezeState streamingFreezeState() {
        return streamingFreezeState;
    }

    /**
     * Returns the active orthogonal {@link RenderDebugFilter} (defaults to {@link
     * RenderDebugFilter#ALL}).
     */
    public RenderDebugFilter renderDebugFilter() {
        return renderDebugFilter;
    }

    /**
     * Updates the orthogonal {@link RenderDebugFilter} ({@code null} resets to {@link
     * RenderDebugFilter#ALL}).
     */
    public void setRenderDebugFilter(RenderDebugFilter filter) {
        this.renderDebugFilter = filter != null ? filter : RenderDebugFilter.ALL;
    }

    /**
     * Resolves the effective {@link RenderDebugFilter} for {@code mode}, mapping {@code F10} {@code
     * diffCompare} cleanly onto {@link RenderDebugFilter#ONLY_LOD0}.
     */
    public RenderDebugFilter effectiveRenderDebugFilter(DebugViewMode mode) {
        return isDiffCompareActive(mode, activeConfig)
                ? RenderDebugFilter.ONLY_LOD0
                : renderDebugFilter;
    }

    /** Returns the resolved active {@link ConfigTable}. */
    public ConfigTable config() {
        return activeConfig;
    }

    /** Records the probed {@link HardwareSnapshot} for VRAM-safe UI preset horizon capping. */
    public void setHardwareSnapshot(HardwareSnapshot snapshot) {
        this.hardwareSnapshot = snapshot;
    }

    /** Updates active hardware limits and re-resolves {@link #config()}. */
    public void setHardwareLimits(VulkanCapabilityClamp.HardwareLimits limits) {
        this.hardwareLimits =
                limits != null ? limits : VulkanCapabilityClamp.HardwareLimits.UNCONSTRAINED;
        reResolveIntoActive();
        hooks.onConfigChanged(activeConfig);
    }

    /**
     * Applies hardware solver baseline into {@code LAYER_SOLVER} without overriding higher layers.
     */
    public void applyAutoBaseline(AdaptiveParameterSolver.SolvedParameters solved) {
        this.lastSolvedBaseline = Objects.requireNonNull(solved, "solved");
        ConfigResolver.applyAutoBaseline(layers[ConfigKey.LAYER_SOLVER], solved);
        if (lastClientRenderDistance > 0) {
            ConfigResolver.applyAutoRenderDistance(
                    layers[ConfigKey.LAYER_SOLVER], lastClientRenderDistance);
        }
        reResolveIntoActive();
        hooks.onConfigChanged(activeConfig);
    }

    /**
     * Synchronizes client chunk render distance into {@code LAYER_SOLVER} without shrinking the
     * Clipmap horizon.
     */
    public void applyAutoRenderDistance(int chunkRenderDistance) {
        this.lastClientRenderDistance = chunkRenderDistance;
        if (lastSolvedBaseline != null) {
            ConfigResolver.applyAutoBaseline(layers[ConfigKey.LAYER_SOLVER], lastSolvedBaseline);
        }
        ConfigResolver.applyAutoRenderDistance(layers[ConfigKey.LAYER_SOLVER], chunkRenderDistance);
        reResolveIntoActive();
        hooks.onConfigChanged(activeConfig);
    }

    /**
     * Swaps resource-pack {@code assets/voxelc/lod.json} values into {@code LAYER_PACK} (3 art keys
     * only).
     */
    public void applyPackLodLayer(ConfigTable packLayer) {
        layers[ConfigKey.LAYER_PACK] =
                packLayer != null ? packLayer.copy() : ConfigTable.emptyLayer();
        reResolveIntoActive();
        hooks.onConfigChanged(activeConfig);
    }

    public CapabilityEvaluator.BackendStatus backendStatus() {
        return backendStatus;
    }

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
                LOGGER.warn(
                        "[VoxelC] Backend status: {} -> {} ({})",
                        previous,
                        status,
                        normalizedReason);
            }
        }
    }

    public String failureReason() {
        return failureReason;
    }

    /** Handles F7: toggles detailed F3 diagnostic mode (SESSION layer only). */
    public boolean toggleDetailedF3() {
        boolean next = !activeConfig.getBool(ConfigKey.DETAILED_F3_MODE);
        layers[ConfigKey.LAYER_SESSION].setBool(
                ConfigKey.DETAILED_F3_MODE, next, ConfigKey.LAYER_SESSION);
        reResolveIntoActive();
        hooks.onConfigChanged(activeConfig);
        boolean attached = DiagnosticsSpi.isAgentAttached();
        LOGGER.info(
                "[VoxelC] F7 detailed F3: {} (agentAttached={})", next ? "ON" : "OFF", attached);
        if (next && !attached) {
            LOGGER.warn(
                    "[VoxelC] F7 detailed F3 is ON, but voxelc-agent is NOT attached; launch with :voxelc-adapter:runClientWithAgent for the 19-line HUD and Web Inspector.");
        }
        return next;
    }

    /** Handles F8 / Shift+F8: cycles {@link DebugViewMode}. */
    public DebugViewMode cycleViewMode(boolean reverse) {
        DebugViewMode current = activeConfig.getViewMode();
        DebugViewMode next = reverse ? current.previous() : current.next();
        setViewMode(next);
        return next;
    }

    /** Handles F10: toggles manual vanilla full-block suppression (SESSION layer only). */
    public boolean toggleManualVanillaSuppression() {
        boolean wasSuppressed = isVanillaSuppressionEffective();
        boolean next = !activeConfig.getBool(ConfigKey.SUPPRESS_VANILLA_FULL_BLOCKS);
        layers[ConfigKey.LAYER_SESSION].setBool(
                ConfigKey.SUPPRESS_VANILLA_FULL_BLOCKS, next, ConfigKey.LAYER_SESSION);
        reResolveIntoActive();
        hooks.onConfigChanged(activeConfig);
        boolean effective = isVanillaSuppressionEffective();
        LOGGER.info(
                "[VoxelC] F10 manual vanilla suppression: {} (viewMode={}, effective={})",
                next ? "ON" : "OFF",
                activeConfig.getViewMode().name(),
                effective);
        if (wasSuppressed != effective) {
            hooks.rebuildSections();
        }
        return next;
    }

    /**
     * Fail-safe handler invoked on uncaught frame throwable: switches to OFF and marks INIT_FAILED.
     */
    public void onFrameThrowable(Throwable error) {
        Objects.requireNonNull(error, "error");
        boolean wasSuppressed = isVanillaSuppressionEffective();
        String msg =
                error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
        this.backendStatus = CapabilityEvaluator.BackendStatus.INIT_FAILED;
        this.failureReason = msg;
        layers[ConfigKey.LAYER_SESSION].setViewMode(DebugViewMode.OFF, ConfigKey.LAYER_SESSION);
        reResolveIntoActive();
        hooks.onConfigChanged(activeConfig);
        LOGGER.error(
                "VoxelC frame execution failed; falling back to vanilla rendering: {}", msg, error);
        if (wasSuppressed) {
            hooks.rebuildSections();
        }
        hooks.onInitFailed(error);
    }

    @Override
    public DebugViewMode viewMode() {
        return activeConfig.getViewMode();
    }

    @Override
    public void setViewMode(DebugViewMode mode) {
        Objects.requireNonNull(mode, "mode");
        DebugViewMode previous = activeConfig.getViewMode();
        boolean wasSuppressed = isVanillaSuppressionEffective();
        layers[ConfigKey.LAYER_SESSION].setViewMode(mode, ConfigKey.LAYER_SESSION);
        reResolveIntoActive();
        hooks.onConfigChanged(activeConfig);
        boolean nowSuppressed = isVanillaSuppressionEffective();
        LOGGER.info(
                "[VoxelC] ViewMode: {} -> {} (backend={}, suppression={})",
                previous.name(),
                mode.name(),
                backendStatus.name(),
                nowSuppressed ? "ON" : "OFF");
        if (mode.isEnabled() && backendStatus != CapabilityEvaluator.BackendStatus.ACTIVE) {
            LOGGER.warn(
                    "[VoxelC] ViewMode {} selected while backend is {} ({})",
                    mode.name(),
                    backendStatus.name(),
                    failureReason.isBlank() ? "no detail" : failureReason);
        }
        if (wasSuppressed != nowSuppressed) {
            hooks.rebuildSections();
        }
    }

    @Override
    public boolean isVanillaSuppressionEffective() {
        return backendStatus == CapabilityEvaluator.BackendStatus.ACTIVE
                && activeConfig.isVanillaSuppressionEffective();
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
        layers[ConfigKey.LAYER_SESSION].clearAll();
        // Reset session-mutable keys across runtime layers while preserving startup-only
        // arena/thread settings
        for (int layer = ConfigKey.LAYER_SOLVER; layer < ConfigKey.LAYER_SESSION; layer++) {
            for (ConfigKey key : ConfigKey.values()) {
                if (key.isSessionMutable()) {
                    layers[layer].clear(key);
                }
            }
        }
        reResolveIntoActive();
        hooks.onConfigChanged(activeConfig);
        boolean nowSuppressed = isVanillaSuppressionEffective();
        if (wasSuppressed != nowSuppressed) {
            hooks.rebuildSections();
        }
        return true;
    }

    @Override
    public int[] configRawBits() {
        return activeConfig.snapshotRawBits();
    }

    @Override
    public int[] configDefaultBits() {
        return DEFAULT_BITS.clone();
    }

    @Override
    public long configClampedMask() {
        return activeConfig.clampedMask();
    }

    @Override
    public boolean applyConfigRawPatch(int[] rawBits, long presentMask) {
        if (presentMask == 0L) {
            return true;
        }
        boolean wasSuppressed = isVanillaSuppressionEffective();
        // Atomic validation & write strictly into SESSION layer (never mutating USER/client.json)
        ConfigTable session = layers[ConfigKey.LAYER_SESSION];
        session.applyRawPatch(rawBits, presentMask, ConfigKey.LAYER_SESSION);
        boolean presetTouched = (presentMask & ConfigKey.LOD_PRESET.bit()) != 0L;
        long knobMask =
                ConfigKey.HORIZON_MAX_DISTANCE.bit()
                        | ConfigKey.QUALITY_ERROR_PX.bit()
                        | ConfigKey.VEGETATION_QUALITY.bit();
        boolean knobsTouched = (presentMask & knobMask) != 0L;
        if (presetTouched && !knobsTouched) {
            LodPreset chosen = LodPreset.fromOrdinal(session.getInt(ConfigKey.LOD_PRESET));
            if (chosen != LodPreset.CUSTOM) {
                int rd = lastClientRenderDistance > 0 ? lastClientRenderDistance : 12;
                LodPresetSolver.applyPreset(
                        session, chosen, hardwareSnapshot, rd, ConfigKey.LAYER_SESSION);
            }
        } else if (knobsTouched) {
            if ((presentMask & ConfigKey.VEGETATION_QUALITY.bit()) != 0L
                    && (presentMask & ConfigKey.MICRO_LOD_SCALE.bit()) == 0L) {
                session.setFloat(
                        ConfigKey.MICRO_LOD_SCALE,
                        LodPresetSolver.microLodScaleForVegetationQuality(
                                session.getInt(ConfigKey.VEGETATION_QUALITY)),
                        ConfigKey.LAYER_SESSION);
            }
            if (!presetTouched) {
                ConfigTable preview = ConfigResolver.resolve(layers, hardwareLimits);
                session.setInt(
                        ConfigKey.LOD_PRESET,
                        LodPresetSolver.inferEffectivePreset(preview).configOrdinal(),
                        ConfigKey.LAYER_SESSION);
            }
        }
        reResolveIntoActive();
        hooks.onConfigChanged(activeConfig);
        boolean nowSuppressed = isVanillaSuppressionEffective();
        if (wasSuppressed != nowSuppressed) {
            hooks.rebuildSections();
        }
        return true;
    }

    /** Returns whether the real-time Vanilla pixel-diff heatmap is active (SHADED + F10 ON). */
    public static boolean isDiffCompareActive(DebugViewMode mode, ConfigTable config) {
        return mode == DebugViewMode.SHADED
                && config != null
                && config.getBool(ConfigKey.SUPPRESS_VANILLA_FULL_BLOCKS);
    }
}
