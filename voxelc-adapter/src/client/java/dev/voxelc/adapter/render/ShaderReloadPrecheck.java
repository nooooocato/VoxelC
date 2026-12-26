package dev.voxelc.adapter.render;

/**
 * Snapshot of client window/world state checked before queuing an awaitable shader hot-reload so
 * callers fail fast instead of hanging when world render frames cannot execute.
 *
 * @param worldLoaded whether a client world is currently loaded
 * @param currentScreenClass active GUI screen class name, or {@code null} when in-world without
 *     screen
 * @param windowIconified whether the GLFW window is minimized / {@code 0x0}
 * @param renderModeEnabled whether VoxelC rendering is currently enabled ({@code viewMode != OFF})
 */
public record ShaderReloadPrecheck(
        boolean worldLoaded,
        String currentScreenClass,
        boolean windowIconified,
        boolean renderModeEnabled) {

    /** Ready precheck constant for active in-world rendering. */
    public static final ShaderReloadPrecheck READY =
            new ShaderReloadPrecheck(true, null, false, true);

    /**
     * Returns a human-readable diagnostic reason if world frames cannot currently execute, or
     * {@code null} when hot-reload can proceed.
     *
     * @return blocking diagnostic error, or {@code null}
     */
    public String blockingReason() {
        if (!worldLoaded) {
            String screenSuffix =
                    currentScreenClass != null && !currentScreenClass.isBlank()
                            ? " (currentScreen=" + currentScreenClass + ")"
                            : "";
            return "Cannot reload shaders: no active world is loaded" + screenSuffix;
        }
        if (windowIconified) {
            return "Cannot reload shaders while client window is iconified/minimized (0x0 viewport)";
        }
        if (currentScreenClass != null && !currentScreenClass.isBlank()) {
            return "Cannot reload shaders while blocking GUI screen is open: " + currentScreenClass;
        }
        if (!renderModeEnabled) {
            return "Cannot reload shaders while VoxelC debugViewMode is OFF";
        }
        return null;
    }
}
