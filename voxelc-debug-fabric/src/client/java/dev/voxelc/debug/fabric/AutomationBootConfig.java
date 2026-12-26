package dev.voxelc.debug.fabric;

import java.util.Objects;
import java.util.Properties;
import org.lwjgl.sdl.SDLHints;
import org.lwjgl.sdl.SDLVideo;

/**
 * Immutable automation boot configuration parsed from JVM system properties without mutating user
 * {@code options.txt} on disk.
 *
 * @param automationEnabled {@code true} when {@code -Dvoxelc.automation=true}
 * @param autoWorldEnabled {@code true} when auto-creating/opening {@value #AUTOTEST_WORLD_NAME}
 * @param explicitWorldName explicit singleplayer save folder name, or empty string
 * @param viewportWidth fixed non-minimized viewport width (default {@code 1280})
 * @param viewportHeight fixed non-minimized viewport height (default {@code 720})
 * @param javaBuildStamp max Java source build timestamp in epoch milliseconds ({@code 0L} if unset)
 */
public record AutomationBootConfig(
        boolean automationEnabled,
        boolean autoWorldEnabled,
        String explicitWorldName,
        int viewportWidth,
        int viewportHeight,
        long javaBuildStamp,
        String autotestPreset,
        String e2aNonce,
        int e2aTtlSeconds,
        int e2aIdleSeconds,
        long e2aParentPid,
        int syncValRenderDistance,
        int idleThrottleSeconds,
        int idleThrottleFps,
        boolean uncapFps) {

    /** JVM system property enabling unobtrusive background automation mode. */
    public static final String PROP_AUTOMATION = "voxelc.automation";

    /** JVM system property setting automation viewport dimensions ({@code WxH}). */
    public static final String PROP_AUTOMATION_SIZE = "voxelc.automationSize";

    /** JVM system property enabling built-in auto-test world boot. */
    public static final String PROP_AUTO_WORLD = "voxelc.autoWorld";

    /**
     * JVM system property selecting auto-test world preset ({@code terrain} default, {@code
     * amplified} or {@code flat} opt-in).
     */
    public static final String PROP_AUTOTEST_PRESET = "voxelc.autotest.preset";

    /** JVM system property specifying an explicit singleplayer save folder name. */
    public static final String PROP_WORLD = "voxelc.world";

    /** JVM system property carrying build-time max {@code .java} source mtime in epoch millis. */
    public static final String PROP_JAVA_BUILD_STAMP = "voxelc.javaBuildStamp";

    /** JVM system property carrying the orchestrator nonce for formal E2A runs. */
    public static final String PROP_E2A_NONCE = "voxelc.e2a.nonce";

    /** JVM system property setting in-client E2A hard TTL seconds. */
    public static final String PROP_E2A_TTL_SECONDS = "voxelc.e2a.ttlSeconds";

    /** JVM system property setting in-client E2A HTTP idle timeout seconds. */
    public static final String PROP_E2A_IDLE_SECONDS = "voxelc.e2a.idleSeconds";

    /** JVM system property passing parent orchestrator PID for exit watchdog monitoring. */
    public static final String PROP_E2A_PARENT_PID = "voxelc.e2a.parentPid";

    /** JVM system property clamping render distance under {@code runClientSyncVal}. */
    public static final String PROP_SYNCVAL_RENDER_DISTANCE = "voxelc.syncVal.renderDistance";

    /**
     * JVM system property clamping in-memory render distance under automation mode (default {@code
     * 8}; {@code 0} inherits {@code options.txt}).
     */
    public static final String PROP_AUTOMATION_RENDER_DISTANCE = "voxelc.automation.renderDistance";

    /**
     * Default deterministic in-memory render distance for 3D terrain automation runs (pass {@code
     * -Dvoxelc.automation.renderDistance=16} or {@code 0} to stress higher RD).
     */
    public static final int DEFAULT_AUTOMATION_RENDER_DISTANCE = 8;

    /** JVM system property configuring idle FPS throttle delay in seconds ({@code 0} disables). */
    public static final String PROP_IDLE_THROTTLE_SECONDS = "voxelc.automation.idleThrottleSec";

    /**
     * JVM system property configuring idle FPS cap (clamped &amp; rounded to legal 10-FPS steps in
     * {@code [10, 60]}).
     */
    public static final String PROP_IDLE_THROTTLE_FPS = "voxelc.automation.idleThrottleFps";

    /** Default automation idle FPS throttle delay in seconds. */
    public static final int DEFAULT_IDLE_THROTTLE_SECONDS =
            IdleFpsThrottle.DEFAULT_IDLE_DELAY_SECONDS;

    /** Maximum configurable automation idle FPS throttle delay in seconds (24 hours). */
    public static final int MAX_IDLE_THROTTLE_SECONDS = IdleFpsThrottle.MAX_IDLE_DELAY_SECONDS;

    /** Default automation idle FPS cap. */
    public static final int DEFAULT_IDLE_THROTTLE_FPS = IdleFpsThrottle.DEFAULT_IDLE_FPS;

    /**
     * JVM system property enabling uncapped ({@code 260}) active FPS for Lane 4 performance runs
     * (default {@code false} = 120 FPS).
     */
    public static final String PROP_UNCAP_FPS = "voxelc.automation.uncapFps";

    /** Pure-ASCII folder name of the persisted fixed-seed 3D terrain test world (default). */
    public static final String AUTOTEST_TERRAIN_WORLD_NAME = "voxelc_autotest_terrain";

    /**
     * Pure-ASCII folder name of the opt-in Amplified 3D terrain test world ({@code
     * -Dvoxelc.autotest.preset=amplified}).
     */
    public static final String AUTOTEST_AMPLIFIED_WORLD_NAME = "voxelc_autotest_amplified";

    /**
     * Pure-ASCII folder name of the opt-in superflat test world ({@code
     * -Dvoxelc.autotest.preset=flat}).
     */
    public static final String AUTOTEST_FLAT_WORLD_NAME = "voxelc_autotest";

    /** Default auto-test world folder name ({@value #AUTOTEST_TERRAIN_WORLD_NAME}). */
    public static final String AUTOTEST_WORLD_NAME = AUTOTEST_TERRAIN_WORLD_NAME;

    /** Default automation viewport width. */
    public static final int DEFAULT_WIDTH = 1280;

    /** Default automation viewport height. */
    public static final int DEFAULT_HEIGHT = 720;

    /** Validates and normalizes record components. */
    public AutomationBootConfig {
        explicitWorldName = Objects.requireNonNullElse(explicitWorldName, "").trim();
        viewportWidth = Math.max(320, viewportWidth);
        viewportHeight = Math.max(240, viewportHeight);
        String rawPreset = Objects.requireNonNullElse(autotestPreset, "").trim();
        autotestPreset =
                "flat".equalsIgnoreCase(rawPreset)
                        ? "flat"
                        : ("amplified".equalsIgnoreCase(rawPreset) ? "amplified" : "terrain");
        e2aNonce = Objects.requireNonNullElse(e2aNonce, "").trim();
        e2aTtlSeconds = e2aTtlSeconds > 0 ? e2aTtlSeconds : E2aWatchdog.DEFAULT_TTL_SECONDS;
        e2aIdleSeconds = e2aIdleSeconds > 0 ? e2aIdleSeconds : E2aWatchdog.DEFAULT_IDLE_SECONDS;
        e2aParentPid = Math.max(0L, e2aParentPid);
        syncValRenderDistance = Math.max(0, syncValRenderDistance);
        idleThrottleSeconds =
                automationEnabled
                        ? Math.clamp(idleThrottleSeconds, 0, MAX_IDLE_THROTTLE_SECONDS)
                        : 0;
        idleThrottleFps = IdleFpsThrottle.normalizeIdleFps(idleThrottleFps);
    }

    /** Backwards-compatible constructor using default terrain preset and unarmed E2A watchdog. */
    public AutomationBootConfig(
            boolean automationEnabled,
            boolean autoWorldEnabled,
            String explicitWorldName,
            int viewportWidth,
            int viewportHeight,
            long javaBuildStamp) {
        this(
                automationEnabled,
                autoWorldEnabled,
                explicitWorldName,
                viewportWidth,
                viewportHeight,
                javaBuildStamp,
                "terrain",
                "",
                E2aWatchdog.DEFAULT_TTL_SECONDS,
                E2aWatchdog.DEFAULT_IDLE_SECONDS,
                0L,
                0,
                automationEnabled ? DEFAULT_IDLE_THROTTLE_SECONDS : 0,
                DEFAULT_IDLE_THROTTLE_FPS,
                false);
    }

    /** Backwards-compatible 12-arg constructor preserving default idle FPS throttle policy. */
    public AutomationBootConfig(
            boolean automationEnabled,
            boolean autoWorldEnabled,
            String explicitWorldName,
            int viewportWidth,
            int viewportHeight,
            long javaBuildStamp,
            String autotestPreset,
            String e2aNonce,
            int e2aTtlSeconds,
            int e2aIdleSeconds,
            long e2aParentPid,
            int syncValRenderDistance) {
        this(
                automationEnabled,
                autoWorldEnabled,
                explicitWorldName,
                viewportWidth,
                viewportHeight,
                javaBuildStamp,
                autotestPreset,
                e2aNonce,
                e2aTtlSeconds,
                e2aIdleSeconds,
                e2aParentPid,
                syncValRenderDistance,
                automationEnabled ? DEFAULT_IDLE_THROTTLE_SECONDS : 0,
                DEFAULT_IDLE_THROTTLE_FPS,
                false);
    }

    /** Backwards-compatible 14-arg constructor preserving default 120 FPS active cap. */
    public AutomationBootConfig(
            boolean automationEnabled,
            boolean autoWorldEnabled,
            String explicitWorldName,
            int viewportWidth,
            int viewportHeight,
            long javaBuildStamp,
            String autotestPreset,
            String e2aNonce,
            int e2aTtlSeconds,
            int e2aIdleSeconds,
            long e2aParentPid,
            int syncValRenderDistance,
            int idleThrottleSeconds,
            int idleThrottleFps) {
        this(
                automationEnabled,
                autoWorldEnabled,
                explicitWorldName,
                viewportWidth,
                viewportHeight,
                javaBuildStamp,
                autotestPreset,
                e2aNonce,
                e2aTtlSeconds,
                e2aIdleSeconds,
                e2aParentPid,
                syncValRenderDistance,
                idleThrottleSeconds,
                idleThrottleFps,
                false);
    }

    /**
     * Parses live JVM {@link System#getProperties()}.
     *
     * @return current {@link AutomationBootConfig}
     */
    public static AutomationBootConfig fromSystemProperties() {
        return fromProperties(System.getProperties());
    }

    /**
     * Parses an {@link AutomationBootConfig} from {@code props}.
     *
     * @param props source properties map
     * @return parsed immutable configuration
     */
    public static AutomationBootConfig fromProperties(Properties props) {
        Objects.requireNonNull(props, "props");
        boolean automation =
                Boolean.parseBoolean(props.getProperty(PROP_AUTOMATION, "false").trim());
        String explicitWorld = props.getProperty(PROP_WORLD, "").trim();
        String autoWorldRaw = props.getProperty(PROP_AUTO_WORLD);
        boolean autoWorld =
                autoWorldRaw != null
                        ? Boolean.parseBoolean(autoWorldRaw.trim())
                        : (automation && explicitWorld.isEmpty());
        if (!explicitWorld.isEmpty()) {
            autoWorld = false;
        }

        int width = DEFAULT_WIDTH;
        int height = DEFAULT_HEIGHT;
        String sizeRaw = props.getProperty(PROP_AUTOMATION_SIZE, "").trim();
        int sep = sizeRaw.indexOf('x');
        if (sep < 0) {
            sep = sizeRaw.indexOf('X');
        }
        if (sep > 0 && sep + 1 < sizeRaw.length()) {
            try {
                int parsedW = Integer.parseInt(sizeRaw.substring(0, sep).trim());
                int parsedH = Integer.parseInt(sizeRaw.substring(sep + 1).trim());
                if (parsedW >= 320 && parsedH >= 240) {
                    width = parsedW;
                    height = parsedH;
                }
            } catch (NumberFormatException _) {
                // Keep 1280x720 fallback
            }
        }

        long buildStamp = parseLongProp(props, PROP_JAVA_BUILD_STAMP, 0L);
        String preset = props.getProperty(PROP_AUTOTEST_PRESET, "terrain").trim();
        String nonce = props.getProperty(PROP_E2A_NONCE, "").trim();
        int ttlSec =
                (int) parseLongProp(props, PROP_E2A_TTL_SECONDS, E2aWatchdog.DEFAULT_TTL_SECONDS);
        int idleSec =
                (int) parseLongProp(props, PROP_E2A_IDLE_SECONDS, E2aWatchdog.DEFAULT_IDLE_SECONDS);
        long parentPid = parseLongProp(props, PROP_E2A_PARENT_PID, 0L);
        int syncValRd = (int) parseLongProp(props, PROP_SYNCVAL_RENDER_DISTANCE, 0L);
        int autoRd =
                syncValRd > 0
                        ? syncValRd
                        : (int)
                                parseLongProp(
                                        props,
                                        PROP_AUTOMATION_RENDER_DISTANCE,
                                        automation ? DEFAULT_AUTOMATION_RENDER_DISTANCE : 0L);
        int idleThrottleSec =
                automation
                        ? (int)
                                Math.clamp(
                                        parseLongProp(
                                                props,
                                                PROP_IDLE_THROTTLE_SECONDS,
                                                DEFAULT_IDLE_THROTTLE_SECONDS),
                                        0L,
                                        MAX_IDLE_THROTTLE_SECONDS)
                        : 0;
        long rawIdleThrottleFps =
                parseLongProp(props, PROP_IDLE_THROTTLE_FPS, DEFAULT_IDLE_THROTTLE_FPS);
        int idleThrottleFps =
                IdleFpsThrottle.normalizeIdleFps(
                        Math.clamp(
                                rawIdleThrottleFps,
                                IdleFpsThrottle.MIN_IDLE_FPS,
                                IdleFpsThrottle.MAX_IDLE_FPS));
        boolean uncapFps = Boolean.parseBoolean(props.getProperty(PROP_UNCAP_FPS, "false").trim());
        return new AutomationBootConfig(
                automation,
                autoWorld,
                explicitWorld,
                width,
                height,
                buildStamp,
                preset,
                nonce,
                ttlSec,
                idleSec,
                parentPid,
                autoRd,
                idleThrottleSec,
                idleThrottleFps,
                uncapFps);
    }

    private static long parseLongProp(Properties props, String key, long def) {
        String raw = props.getProperty(key, "").trim();
        if (raw.isEmpty()) {
            return def;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException _) {
            return def;
        }
    }

    /**
     * @return {@code true} when {@code -Dvoxelc.autotest.preset=flat} opt-in superflat mode is
     *     active.
     */
    public boolean isFlatPreset() {
        return "flat".equalsIgnoreCase(autotestPreset);
    }

    /**
     * @return {@code true} when {@code -Dvoxelc.autotest.preset=amplified} opt-in Amplified 3D
     *     terrain mode is active.
     */
    public boolean isAmplifiedPreset() {
        return "amplified".equalsIgnoreCase(autotestPreset);
    }

    /**
     * @return {@code true} when background automation idle FPS throttling is active.
     */
    public boolean isIdleThrottleEnabled() {
        return automationEnabled && idleThrottleSeconds > 0;
    }

    /**
     * @return active framerate target ({@code 260} when {@code uncapFps=true}, otherwise {@code
     *     120}).
     */
    public int activeFpsTarget() {
        return uncapFps ? IdleFpsThrottle.ACTIVE_UNLIMITED_FPS : IdleFpsThrottle.DEFAULT_ACTIVE_FPS;
    }

    /**
     * @return default 5-station testbench {@code originY} ({@code 260} Sky-Deck on terrain, {@code
     *     -60} on flat).
     */
    public int defaultTestbenchOriginY() {
        return AutoTestWorldCreator.defaultTestbenchOriginY(isFlatPreset());
    }

    /**
     * Returns the effective target singleplayer world folder name, or empty string if none.
     *
     * @return target world folder name
     */
    public String targetWorldName() {
        if (!explicitWorldName.isEmpty()) {
            return explicitWorldName;
        }
        if (!autoWorldEnabled) {
            return "";
        }
        if (isFlatPreset()) {
            return AUTOTEST_FLAT_WORLD_NAME;
        }
        return isAmplifiedPreset() ? AUTOTEST_AMPLIFIED_WORLD_NAME : AUTOTEST_TERRAIN_WORLD_NAME;
    }

    /**
     * @return {@code true} when physical OS mouse cursor grabbing must be suppressed.
     */
    public boolean shouldSuppressMouseGrab() {
        return automationEnabled;
    }

    /**
     * @return {@code true} when pause-on-focus-loss must be suppressed in memory.
     */
    public boolean shouldSuppressFocusLossPause() {
        return automationEnabled;
    }

    /**
     * @return {@code true} when master audio should be muted strictly in memory.
     */
    public boolean shouldMuteMasterInMemory() {
        return automationEnabled;
    }

    /**
     * Keeps the automation window visible in the OS taskbar and user-closable (clearing {@code
     * SDL_WINDOW_MINIMIZED} and {@code SDL_WINDOW_HIDDEN} without setting {@code
     * SDL_WINDOW_NOT_FOCUSABLE}), while {@link #applyNativeWindowHints()} prevents OS focus theft
     * on launch.
     *
     * @param baseFlags original SDL window flags
     * @return adjusted SDL window flags
     */
    public long applyWindowFlags(long baseFlags) {
        if (!automationEnabled) {
            return baseFlags;
        }
        return baseFlags
                & ~(SDLVideo.SDL_WINDOW_MINIMIZED
                        | SDLVideo.SDL_WINDOW_HIDDEN
                        | SDLVideo.SDL_WINDOW_NOT_FOCUSABLE);
    }

    /**
     * Appends an automation badge to the OS window title so the user can always identify and close
     * the background automation client from the taskbar.
     *
     * @param baseTitle original Minecraft window title
     * @return labeled window title when automation is active
     */
    public String formatWindowTitle(String baseTitle) {
        if (!automationEnabled) {
            return baseTitle;
        }
        String safe = Objects.requireNonNullElse(baseTitle, "Minecraft");
        return safe.contains("[VoxelC Automation]") ? safe : safe + " [VoxelC Automation]";
    }

    /**
     * Applies SDL3 window-activation and mouse-capture hints before native window creation so the
     * background client never steals OS keyboard focus or minimizes on focus loss.
     */
    public void applyNativeWindowHints() {
        if (!automationEnabled) {
            return;
        }
        SDLHints.SDL_SetHint(SDLHints.SDL_HINT_WINDOW_ACTIVATE_WHEN_SHOWN, "0");
        SDLHints.SDL_SetHint(SDLHints.SDL_HINT_WINDOW_ACTIVATE_WHEN_RAISED, "0");
        SDLHints.SDL_SetHint(SDLHints.SDL_HINT_VIDEO_MINIMIZE_ON_FOCUS_LOSS, "0");
        SDLHints.SDL_SetHint(SDLHints.SDL_HINT_MOUSE_AUTO_CAPTURE, "0");
    }
}
