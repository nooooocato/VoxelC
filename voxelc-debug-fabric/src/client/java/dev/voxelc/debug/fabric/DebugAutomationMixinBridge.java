package dev.voxelc.debug.fabric;

import net.minecraft.client.Minecraft;

/**
 * Thin Mixin bridge for dev-only automation Mixins in {@code voxelc-debug-fabric}. Delegates to
 * {@link AutomationBootConfig#fromSystemProperties()} prior to runtime attachment and to the live
 * {@link ClientAutomationController} once attached.
 */
public final class DebugAutomationMixinBridge {

    private static volatile ClientAutomationController activeController;

    private DebugAutomationMixinBridge() {
    }

    static void bind(ClientAutomationController controller) {
        activeController = controller;
    }

    static void unbind(ClientAutomationController controller) {
        if (activeController == controller) {
            activeController = null;
        }
    }

    /** Applies SDL3 unobtrusive window hints prior to native window creation when automation is active. */
    public static void onBeforeCreateWindow() {
        AutomationBootConfig.fromSystemProperties().applyNativeWindowHints();
    }

    /** Adjusts native SDL3 window title with automation badge when automation is active. */
    public static String formatWindowTitle(String baseTitle) {
        ClientAutomationController ctrl = activeController;
        AutomationBootConfig cfg = ctrl != null ? ctrl.bootConfig() : AutomationBootConfig.fromSystemProperties();
        return cfg.formatWindowTitle(baseTitle);
    }

    /** Adjusts native SDL3 window flags (visible, non-minimized) when automation is active. */
    public static long adjustWindowCreateFlags(long baseFlags) {
        ClientAutomationController ctrl = activeController;
        AutomationBootConfig cfg = ctrl != null ? ctrl.bootConfig() : AutomationBootConfig.fromSystemProperties();
        return cfg.applyWindowFlags(baseFlags);
    }

    /** Returns whether physical OS mouse grabbing should be suppressed in automation mode. */
    public static boolean shouldSuppressMouseGrab() {
        ClientAutomationController ctrl = activeController;
        return ctrl != null
                ? ctrl.bootConfig().shouldSuppressMouseGrab()
                : AutomationBootConfig.fromSystemProperties().shouldSuppressMouseGrab();
    }

    /** Returns whether pause-on-lost-focus should be suppressed in memory in automation mode. */
    public static boolean shouldSuppressFocusLossPause() {
        ClientAutomationController ctrl = activeController;
        return ctrl != null
                ? ctrl.bootConfig().shouldSuppressFocusLossPause()
                : AutomationBootConfig.fromSystemProperties().shouldSuppressFocusLossPause();
    }

    /** Returns whether deterministic Pose Lock is currently active. */
    public static boolean isPoseLockActive() {
        ClientAutomationController ctrl = activeController;
        return ctrl != null && ctrl.puppetController().poseLockState().isLocked();
    }

    /** Returns the active Pose Lock optical FOV modifier ({@code 1.0f} when unlocked or unzoomed). */
    public static float activePoseFovModifier() {
        ClientAutomationController ctrl = activeController;
        return ctrl != null ? ctrl.puppetController().poseLockState().activeFovModifier() : 1.0f;
    }

    /**
     * Returns whether persisting {@code options.txt} to disk should be suppressed so temporary
     * in-memory automation/Pose-Lock overrides (FOV, view bobbing, camera perspective) never leak
     * into the user's Minecraft config file.
     */
    public static boolean shouldSuppressOptionsSave() {
        ClientAutomationController ctrl = activeController;
        if (ctrl != null) {
            return ctrl.bootConfig().automationEnabled()
                    || ctrl.puppetController().poseLockState().isLocked();
        }
        return AutomationBootConfig.fromSystemProperties().automationEnabled();
    }

    /** Returns whether deterministic Pose Lock is active with underwater immersion. */
    public static boolean isUnderwaterPoseLocked() {
        ClientAutomationController ctrl = activeController;
        return ctrl != null && ctrl.puppetController().poseLockState().isUnderwaterLocked();
    }

    /** Auto-creates {@code voxelc_autotest} if missing when QuickPlay boots in automation auto-world mode. */
    public static boolean tryCreateAutoTestWorldIfMissing(Minecraft mc, String worldId) {
        ClientAutomationController ctrl = activeController;
        AutomationBootConfig cfg = ctrl != null ? ctrl.bootConfig() : AutomationBootConfig.fromSystemProperties();
        return AutoTestWorldCreator.tryCreateIfMissing(mc, cfg, worldId);
    }
}
