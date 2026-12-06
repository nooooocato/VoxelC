package dev.voxelc.adapter.automation;

import org.lwjgl.sdl.SDLHints;
import org.lwjgl.sdl.SDLVideo;

import java.util.Objects;
import java.util.Properties;

/**
 * Immutable automation boot configuration parsed from JVM system properties without mutating
 * user {@code options.txt} on disk.
 *
 * @param automationEnabled {@code true} when {@code -Dvoxelc.automation=true}
 * @param autoWorldEnabled  {@code true} when auto-creating/opening {@value #AUTOTEST_WORLD_NAME}
 * @param explicitWorldName explicit singleplayer save folder name, or empty string
 * @param viewportWidth     fixed non-minimized viewport width (default {@code 1280})
 * @param viewportHeight    fixed non-minimized viewport height (default {@code 720})
 * @param javaBuildStamp    max Java source build timestamp in epoch milliseconds ({@code 0L} if unset)
 */
public record AutomationBootConfig(
        boolean automationEnabled,
        boolean autoWorldEnabled,
        String explicitWorldName,
        int viewportWidth,
        int viewportHeight,
        long javaBuildStamp
) {

    /** JVM system property enabling unobtrusive background automation mode. */
    public static final String PROP_AUTOMATION = "voxelc.automation";
    /** JVM system property setting automation viewport dimensions ({@code WxH}). */
    public static final String PROP_AUTOMATION_SIZE = "voxelc.automationSize";
    /** JVM system property enabling built-in auto-test world boot. */
    public static final String PROP_AUTO_WORLD = "voxelc.autoWorld";
    /** JVM system property specifying an explicit singleplayer save folder name. */
    public static final String PROP_WORLD = "voxelc.world";
    /** JVM system property carrying build-time max {@code .java} source mtime in epoch millis. */
    public static final String PROP_JAVA_BUILD_STAMP = "voxelc.javaBuildStamp";

    /** Pure-ASCII folder &amp; level name of the built-in deterministic superflat test world. */
    public static final String AUTOTEST_WORLD_NAME = "voxelc_autotest";
    /** Default automation viewport width. */
    public static final int DEFAULT_WIDTH = 1280;
    /** Default automation viewport height. */
    public static final int DEFAULT_HEIGHT = 720;

    /** Validates and normalizes record components. */
    public AutomationBootConfig {
        explicitWorldName = Objects.requireNonNullElse(explicitWorldName, "").trim();
        viewportWidth = Math.max(320, viewportWidth);
        viewportHeight = Math.max(240, viewportHeight);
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
        boolean automation = Boolean.parseBoolean(props.getProperty(PROP_AUTOMATION, "false").trim());
        String explicitWorld = props.getProperty(PROP_WORLD, "").trim();
        String autoWorldRaw = props.getProperty(PROP_AUTO_WORLD);
        boolean autoWorld = autoWorldRaw != null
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

        long buildStamp = 0L;
        String stampRaw = props.getProperty(PROP_JAVA_BUILD_STAMP, "").trim();
        if (!stampRaw.isEmpty()) {
            try {
                buildStamp = Long.parseLong(stampRaw);
            } catch (NumberFormatException _) {
                buildStamp = 0L;
            }
        }
        return new AutomationBootConfig(automation, autoWorld, explicitWorld, width, height, buildStamp);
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
        return autoWorldEnabled ? AUTOTEST_WORLD_NAME : "";
    }

    /** @return {@code true} when physical OS mouse cursor grabbing must be suppressed. */
    public boolean shouldSuppressMouseGrab() {
        return automationEnabled;
    }

    /** @return {@code true} when pause-on-focus-loss must be suppressed in memory. */
    public boolean shouldSuppressFocusLossPause() {
        return automationEnabled;
    }

    /** @return {@code true} when master audio should be muted strictly in memory. */
    public boolean shouldMuteMasterInMemory() {
        return automationEnabled;
    }

    /**
     * Keeps the automation window visible in the OS taskbar and user-closable (clearing
     * {@code SDL_WINDOW_MINIMIZED} and {@code SDL_WINDOW_HIDDEN} without setting
     * {@code SDL_WINDOW_NOT_FOCUSABLE}), while {@link #applyNativeWindowHints()} prevents
     * OS focus theft on launch.
     *
     * @param baseFlags original SDL window flags
     * @return adjusted SDL window flags
     */
    public long applyWindowFlags(long baseFlags) {
        if (!automationEnabled) {
            return baseFlags;
        }
        return baseFlags & ~(SDLVideo.SDL_WINDOW_MINIMIZED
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
