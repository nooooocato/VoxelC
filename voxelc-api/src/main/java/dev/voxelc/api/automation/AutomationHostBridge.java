package dev.voxelc.api.automation;

import java.util.concurrent.CompletableFuture;

/**
 * Pure {@code java.base} JSON automation bridge connecting {@code voxelc-agent} HTTP routes with
 * the singleplayer client runtime in {@code voxelc-adapter}.
 *
 * <p>All method parameters and return values use {@code java.base} primitives, {@link String}, or
 * {@link CompletableFuture} so calls cross Bootstrap/App vs. Fabric {@code KnotClassLoader}
 * boundaries without custom DTO reflective marshaling.
 */
public interface AutomationHostBridge {

    /** Action name for retrieving live automation status JSON. */
    String ACTION_STATUS = "status";

    /** Action name for graceful client shutdown ({@code mc.stop()}). */
    String ACTION_SHUTDOWN = "shutdown";

    /**
     * Action name for programmatic window state control (e.g. un-minimizing an iconified SDL3
     * window).
     */
    String ACTION_WINDOW = "window";

    /** Action name for dual-pipeline steady-frame convergence barrier. */
    String ACTION_AWAIT_STEADY_FRAME = "awaitSteadyFrame";

    /** Action name for live {@code .slang} hot-reload awaiting PSO swap and ISA refresh. */
    String ACTION_RELOAD_SHADERS = "reloadShaders";

    /** Action name for camera pose and determinism lock control. */
    String ACTION_POSE = "pose";

    /** Action name for built-in multi-scenario environment presets (list / apply). */
    String ACTION_SCENARIO = "scenario";

    /** Action name for server-authoritative singleplayer command execution. */
    String ACTION_COMMAND = "command";

    /** Action name for semantic world/entity/hand actions. */
    String ACTION_WORLD_ACTION = "worldAction";

    /** Action name for scene bookmark management. */
    String ACTION_BOOKMARKS = "bookmarks";

    /** Action name for zero-stall single-slab temporal probe bursts. */
    String ACTION_CAPTURE_PROBE = "captureProbe";

    /** Action name for deterministic 5-station render testbench construction. */
    String ACTION_TESTBENCH = "testbench";

    /** Action name for full-state undo snapshot rollback. */
    String ACTION_ROLLBACK = "rollback";

    /** Action name for cold-path visual diff or pass-boundary capture. */
    String ACTION_CAPTURE_RUN = "captureRun";

    /** Action name for exporting headless {@code .voxelc-repro} bundles. */
    String ACTION_CAPTURE_REPRO = "captureRepro";

    /** Action name for arbitrary-pixel full-chain X-ray inspection. */
    String ACTION_INSPECT_PIXEL = "inspectPixel";

    /** Action name for single-frame VRAM + full-screen VIS_BUFFER + transition-band audit. */
    String ACTION_INSPECT_FRAME_AUDIT = "inspectFrameAudit";

    /**
     * Action name for 4-layer vertical column &amp; quadtree profile ({@code /api/inspect/column}).
     */
    String ACTION_INSPECT_COLUMN = "inspectColumn";

    /**
     * Action name for compact 2D top-down quadtree &amp; column LOD map ({@code
     * /api/inspect/lod-map}).
     */
    String ACTION_INSPECT_LOD_MAP = "inspectLodMap";

    /**
     * Action name returning latest hotkey/crosshair 4-layer X-ray broadcast ({@code
     * /api/inspect/xray-latest}).
     */
    String ACTION_INSPECT_XRAY_LATEST = "inspectXrayLatest";

    /**
     * Action name for locking/unfreezing world &amp; LOD streaming ({@code /api/control/freeze}).
     */
    String ACTION_CONTROL_FREEZE = "controlFreeze";

    /** Action name for detached inspection FreeCam control ({@code /api/control/freecam}). */
    String ACTION_CONTROL_FREECAM = "controlFreecam";

    /**
     * Action name for orthogonal 5-bit LOD/Stream render-debug filter ({@code
     * /api/control/render-filter}).
     */
    String ACTION_CONTROL_RENDER_FILTER = "controlRenderFilter";

    /** Action name for offline {@code .vclod5} inspection routes ({@code /api/offline/*}). */
    String ACTION_OFFLINE_INSPECT = "offlineInspect";

    /** Constant JSON status returned when no automation host is registered. */
    String NO_OP_STATUS_JSON = "{\"available\":false,\"ready\":false}";

    /** Constant JSON error payload returned when no automation host is registered. */
    String NO_OP_ERROR_JSON = "{\"ok\":false,\"error\":\"AUTOMATION_HOST_UNAVAILABLE\"}";

    /** Pre-completed shared future returned by {@link #NO_OP} with zero per-call allocation. */
    CompletableFuture<String> NO_OP_FUTURE = CompletableFuture.completedFuture(NO_OP_ERROR_JSON);

    /** Zero-allocation no-op bridge returned when no client automation host is attached. */
    AutomationHostBridge NO_OP =
            new AutomationHostBridge() {
                @Override
                public boolean isAvailable() {
                    return false;
                }

                @Override
                public String statusJson() {
                    return NO_OP_STATUS_JSON;
                }

                @Override
                public CompletableFuture<String> executeAsync(
                        String action, String requestJson, long timeoutMs) {
                    return NO_OP_FUTURE;
                }
            };

    /**
     * Returns whether an active client automation host is registered.
     *
     * @return {@code true} when backed by a live client runtime
     */
    boolean isAvailable();

    /**
     * Returns a non-blocking JSON snapshot of current client readiness, viewport, queues, and VVL
     * state.
     *
     * @return JSON status payload
     */
    String statusJson();

    /**
     * Dispatches an asynchronous automation, capture, or inspection command on the appropriate host
     * thread.
     *
     * @param action canonical action identifier
     * @param requestJson JSON request body (or {@code "{}"} when empty)
     * @param timeoutMs maximum execution timeout in milliseconds
     * @return future completing with a JSON response payload
     */
    CompletableFuture<String> executeAsync(String action, String requestJson, long timeoutMs);

    /**
     * Notifies the host when the {@code voxelc-agent} Web Inspector binds or closes its HTTP port.
     *
     * @param boundPort bound TCP port, or {@code -1} when unbound
     */
    default void onInspectorPortChanged(int boundPort) {}
}
