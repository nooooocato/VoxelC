package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Pure-Java {@code L0} tests verifying optional {@code zoomFactor} support on {@link
 * PoseLockState.PoseSpec} and {@link PoseLockState#activeFovModifier()}.
 */
@Tag("fast")
final class PoseZoomAndAuditStrict360Test {

    @Test
    void poseSpecConstructorsDefaultZoomFactorToNullAndClampEffectiveFovModifier() {
        // Backwards-compatible 11-arg constructor -> zoomFactor = null, effectiveFovModifier = 1.0f
        PoseLockState.PoseSpec p11 =
                new PoseLockState.PoseSpec(
                        10.0,
                        80.0,
                        20.0,
                        15.0f,
                        -5.0f,
                        70,
                        "FIRST_PERSON",
                        6_000L,
                        "clear",
                        true,
                        0.0f);
        assertNull(p11.zoomFactor());
        assertEquals(1.0f, p11.effectiveFovModifier(), 1e-6f);

        // Backwards-compatible 15-arg constructor -> zoomFactor = null, effectiveFovModifier = 1.0f
        PoseLockState.PoseSpec p15 =
                new PoseLockState.PoseSpec(
                        10.0,
                        80.0,
                        20.0,
                        15.0f,
                        -5.0f,
                        70,
                        "FIRST_PERSON",
                        6_000L,
                        "clear",
                        true,
                        0.0f,
                        "minecraft:overworld",
                        "plains",
                        null,
                        List.of());
        assertNull(p15.zoomFactor());
        assertEquals(1.0f, p15.effectiveFovModifier(), 1e-6f);

        // simple() factory -> zoomFactor = null, effectiveFovModifier = 1.0f
        PoseLockState.PoseSpec simple = PoseLockState.PoseSpec.simple(0.0, 64.0, 0.0, 0.0f, 0.0f);
        assertNull(simple.zoomFactor());
        assertEquals(1.0f, simple.effectiveFovModifier(), 1e-6f);

        // Canonical 16-arg constructor clamping zoomFactor to [1.0f, 20.0f]
        assertEquals(1.0f, poseWithZoom(null).effectiveFovModifier(), 1e-6f);
        assertEquals(1.0f, poseWithZoom(1.0f).effectiveFovModifier(), 1e-6f);
        assertEquals(1.0f, poseWithZoom(0.5f).effectiveFovModifier(), 1e-6f);
        assertEquals(1.0f, poseWithZoom(0.0f).effectiveFovModifier(), 1e-6f);
        assertEquals(1.0f, poseWithZoom(-4.0f).effectiveFovModifier(), 1e-6f);
        assertEquals(0.1f, poseWithZoom(10.0f).effectiveFovModifier(), 1e-6f);
        assertEquals(0.05f, poseWithZoom(20.0f).effectiveFovModifier(), 1e-6f);
        assertEquals(0.05f, poseWithZoom(50.0f).effectiveFovModifier(), 1e-6f);
    }

    @Test
    void poseLockStateActiveFovModifierTracksLockMotionAndUnlockLifecycle() {
        PoseLockState state = new PoseLockState();
        assertFalse(state.isLocked());
        assertEquals(
                1.0f,
                state.activeFovModifier(),
                1e-6f,
                "Unlocked state must return 1.0f FOV modifier");

        // Lock without zoom -> 1.0f
        state.lock(PoseLockState.PoseSpec.simple(10.0, 80.0, 20.0, 0.0f, 0.0f), 0.0f);
        assertTrue(state.isLocked());
        assertEquals(1.0f, state.activeFovModifier(), 1e-6f);

        // Lock with zoomFactor = 10.0f -> 0.1f
        PoseLockState.PoseSpec zoomed = poseWithZoom(10.0f);
        state.lock(zoomed, 0.0f);
        assertEquals(0.1f, state.activeFovModifier(), 1e-6f);

        // Preserved across startMotion() and stepRenderFrame()
        state.startMotion(zoomed, 2.0f, 0.5f, 0.25f, 0.0f, 0.0f, 4);
        assertEquals(0.1f, state.activeFovModifier(), 1e-6f);

        PoseLockState.PoseSpec s0 = state.stepRenderFrame();
        assertEquals(10.0f, s0.zoomFactor(), 1e-6f);
        assertEquals(0.1f, state.activeFovModifier(), 1e-6f);

        PoseLockState.PoseSpec s1 = state.stepRenderFrame();
        assertEquals(10.0f, s1.zoomFactor(), 1e-6f);
        assertEquals(0.1f, state.activeFovModifier(), 1e-6f);

        state.stopMotion();
        assertEquals(0.1f, state.activeFovModifier(), 1e-6f);

        // Resets to 1.0f after unlock()
        state.unlock();
        assertFalse(state.isLocked());
        assertEquals(
                1.0f,
                state.activeFovModifier(),
                1e-6f,
                "unlock() must reset activeFovModifier to 1.0f");
    }

    @Test
    void automationActionDispatcherParsesZoomFactorAliasClearsWhenOmittedAndRejectsInvalidValues() {
        PoseLockState state = new PoseLockState();

        // Explicit zoomFactor -> 10x zoom (0.1f FOV modifier)
        PoseLockState.PoseSpec zoomed =
                AutomationActionDispatcher.parsePoseSpec(
                        JsonParser.parseString("{\"x\":10,\"y\":80,\"z\":20,\"zoomFactor\":10.0}")
                                .getAsJsonObject());
        assertEquals(10.0f, zoomed.zoomFactor(), 1e-6f);
        state.lock(zoomed, 0.0f);
        assertEquals(0.1f, state.activeFovModifier(), 1e-6f);

        // Short alias "zoom" -> 4x zoom (0.25f FOV modifier)
        PoseLockState.PoseSpec aliasZoom =
                AutomationActionDispatcher.parsePoseSpec(
                        JsonParser.parseString("{\"x\":10,\"y\":80,\"z\":20,\"zoom\":4.0}")
                                .getAsJsonObject());
        assertEquals(4.0f, aliasZoom.zoomFactor(), 1e-6f);
        state.lock(aliasZoom, 0.0f);
        assertEquals(0.25f, state.activeFovModifier(), 1e-6f);

        // Omitting zoomFactor/zoom clears zoom back to null / 1.0f on re-lock
        PoseLockState.PoseSpec unzoomed =
                AutomationActionDispatcher.parsePoseSpec(
                        JsonParser.parseString("{\"x\":10,\"y\":80,\"z\":20}").getAsJsonObject());
        assertNull(unzoomed.zoomFactor());
        state.lock(unzoomed, 0.0f);
        assertEquals(1.0f, state.activeFovModifier(), 1e-6f);

        // Explicit null clears zoom
        PoseLockState.PoseSpec nullZoom =
                AutomationActionDispatcher.parsePoseSpec(
                        JsonParser.parseString("{\"x\":10,\"y\":80,\"z\":20,\"zoomFactor\":null}")
                                .getAsJsonObject());
        assertNull(nullZoom.zoomFactor());

        // Non-positive or non-numeric zoomFactor/zoom throws IllegalArgumentException (mapped to
        // INVALID_REQUEST)
        for (String badJson :
                List.of(
                        "{\"zoomFactor\":0}",
                        "{\"zoomFactor\":-2.5}",
                        "{\"zoom\":0}",
                        "{\"zoomFactor\":\"10\"}",
                        "{\"zoomFactor\":{}}",
                        "{\"zoom\":[10]}")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            AutomationActionDispatcher.parsePoseSpec(
                                    JsonParser.parseString(badJson).getAsJsonObject()),
                    "Dispatcher must reject invalid zoom payload: " + badJson);
        }
    }

    private static PoseLockState.PoseSpec poseWithZoom(Float zoomFactor) {
        return new PoseLockState.PoseSpec(
                10.0,
                80.0,
                20.0,
                0.0f,
                0.0f,
                70,
                "FIRST_PERSON",
                6_000L,
                "clear",
                true,
                0.0f,
                null,
                null,
                null,
                List.of(),
                zoomFactor);
    }
}
