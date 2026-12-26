package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.lwjgl.sdl.SDLVideo;

class AutomationBootConfigTest {

    @Test
    void defaultsToDisabledWithZeroSideEffectsWhenPropertyUnset() {
        AutomationBootConfig cfg = AutomationBootConfig.fromProperties(new Properties());
        assertFalse(cfg.automationEnabled());
        assertFalse(cfg.autoWorldEnabled());
        assertFalse(cfg.shouldSuppressMouseGrab());
        assertFalse(cfg.shouldSuppressFocusLossPause());
        assertFalse(cfg.shouldMuteMasterInMemory());
        assertEquals(1280, cfg.viewportWidth());
        assertEquals(720, cfg.viewportHeight());
        assertEquals("", cfg.targetWorldName());

        long baseFlags = SDLVideo.SDL_WINDOW_RESIZABLE | SDLVideo.SDL_WINDOW_MINIMIZED;
        assertEquals(baseFlags, cfg.applyWindowFlags(baseFlags));
    }

    @Test
    void parsesAutomationFlagsViewportAndAutoTestWorldSelection() {
        Properties props = new Properties();
        props.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        props.setProperty(AutomationBootConfig.PROP_AUTOMATION_SIZE, "1600x900");

        AutomationBootConfig autoCfg = AutomationBootConfig.fromProperties(props);
        assertTrue(autoCfg.automationEnabled());
        assertTrue(autoCfg.autoWorldEnabled());
        assertEquals(AutomationBootConfig.AUTOTEST_WORLD_NAME, autoCfg.targetWorldName());
        assertTrue(
                AutomationBootConfig.AUTOTEST_WORLD_NAME.chars().allMatch(c -> c < 128),
                "Auto-test world folder name must be strictly pure ASCII");
        assertEquals(1600, autoCfg.viewportWidth());
        assertEquals(900, autoCfg.viewportHeight());
        assertTrue(autoCfg.shouldSuppressMouseGrab());
        assertTrue(autoCfg.shouldSuppressFocusLossPause());
        assertTrue(autoCfg.shouldMuteMasterInMemory());

        long adjusted =
                autoCfg.applyWindowFlags(
                        SDLVideo.SDL_WINDOW_RESIZABLE
                                | SDLVideo.SDL_WINDOW_MINIMIZED
                                | SDLVideo.SDL_WINDOW_HIDDEN);
        assertEquals(
                0L,
                adjusted & SDLVideo.SDL_WINDOW_NOT_FOCUSABLE,
                "Automation window must stay taskbar-visible and user-closable (do not set SDL_WINDOW_NOT_FOCUSABLE)");
        assertEquals(
                0L, adjusted & SDLVideo.SDL_WINDOW_HIDDEN, "Automation window must not be hidden");
        assertEquals(
                0L,
                adjusted & SDLVideo.SDL_WINDOW_MINIMIZED,
                "Automation window must clear SDL_WINDOW_MINIMIZED to prevent 0x0 viewport deadlock");
        assertTrue((adjusted & SDLVideo.SDL_WINDOW_RESIZABLE) != 0L);
    }

    @Test
    void explicitWorldOverridesAutoWorldAndInvalidViewportFallsBackTo1280x720() {
        Properties props = new Properties();
        props.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        props.setProperty(AutomationBootConfig.PROP_WORLD, "custom_save");
        props.setProperty(AutomationBootConfig.PROP_AUTOMATION_SIZE, "bad-size");
        props.setProperty(AutomationBootConfig.PROP_JAVA_BUILD_STAMP, "1765000000123");

        AutomationBootConfig cfg = AutomationBootConfig.fromProperties(props);
        assertTrue(cfg.automationEnabled());
        assertFalse(cfg.autoWorldEnabled());
        assertEquals("custom_save", cfg.targetWorldName());
        assertEquals(1280, cfg.viewportWidth());
        assertEquals(720, cfg.viewportHeight());
        assertEquals(1765000000123L, cfg.javaBuildStamp());
        assertFalse(cfg.uncapFps());
        assertEquals(120, cfg.activeFpsTarget());

        props.setProperty(AutomationBootConfig.PROP_UNCAP_FPS, "true");
        AutomationBootConfig uncapCfg = AutomationBootConfig.fromProperties(props);
        assertTrue(uncapCfg.uncapFps());
        assertEquals(260, uncapCfg.activeFpsTarget());
    }
}
