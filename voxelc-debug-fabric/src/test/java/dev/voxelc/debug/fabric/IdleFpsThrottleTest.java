package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.adapter.VoxelCClientRuntime;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.automation.AutomationHostBridge;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IdleFpsThrottleTest {

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void normalizeIdleFpsClampsAndRoundsToMinecraftTenFpsSteps() {
        assertEquals(10, IdleFpsThrottle.DEFAULT_IDLE_DELAY_SECONDS);
        assertEquals(10, IdleFpsThrottle.DEFAULT_IDLE_FPS);
        assertEquals(10, IdleFpsThrottle.MIN_IDLE_FPS);
        assertEquals(60, IdleFpsThrottle.MAX_IDLE_FPS);
        assertEquals(120, IdleFpsThrottle.DEFAULT_ACTIVE_FPS);
        assertEquals(260, IdleFpsThrottle.ACTIVE_UNLIMITED_FPS);

        int[][] cases = {
            {-5, 10},
            {0, 10},
            {1, 10},
            {5, 10},
            {10, 10},
            {14, 10},
            {15, 20},
            {24, 20},
            {25, 30},
            {30, 30},
            {55, 60},
            {60, 60},
            {120, 60},
            {260, 60},
            {999, 60}
        };
        for (int[] c : cases) {
            assertEquals(
                    c[1],
                    IdleFpsThrottle.normalizeIdleFps(c[0]),
                    "normalizeIdleFps("
                            + c[0]
                            + ") must clamp to [10, 60] and round to nearest 10");
        }
    }

    @Test
    void disabledOrNonPositiveDelayNeverThrottlesEvenAfterOneHour() {
        long oneHourMs = TimeUnit.HOURS.toMillis(1);

        AtomicLong clockDisabled = new AtomicLong(1_000L);
        List<Integer> disabledCallbacks = new ArrayList<>();
        IdleFpsThrottle disabled =
                new IdleFpsThrottle(
                        false,
                        10_000L,
                        IdleFpsThrottle.DEFAULT_IDLE_FPS,
                        IdleFpsThrottle.ACTIVE_UNLIMITED_FPS,
                        clockDisabled::get,
                        disabledCallbacks::add);

        assertFalse(disabled.isEnabled());
        assertFalse(disabled.isThrottled());
        assertEquals(IdleFpsThrottle.ACTIVE_UNLIMITED_FPS, disabled.currentTargetFps());

        clockDisabled.addAndGet(oneHourMs);
        assertFalse(disabled.evaluateTick(true));
        assertFalse(disabled.isThrottled());
        assertEquals(IdleFpsThrottle.ACTIVE_UNLIMITED_FPS, disabled.currentTargetFps());
        assertTrue(disabledCallbacks.isEmpty());

        for (long nonPositiveDelay : new long[] {0L, -5_000L}) {
            AtomicLong clock = new AtomicLong(5_000L);
            List<Integer> callbacks = new ArrayList<>();
            IdleFpsThrottle throttle =
                    new IdleFpsThrottle(
                            true,
                            nonPositiveDelay,
                            IdleFpsThrottle.DEFAULT_IDLE_FPS,
                            IdleFpsThrottle.ACTIVE_UNLIMITED_FPS,
                            clock::get,
                            callbacks::add);

            assertFalse(
                    throttle.isEnabled(), "delayMs=" + nonPositiveDelay + " must disable throttle");
            clock.addAndGet(oneHourMs);
            assertFalse(throttle.evaluateTick(true));
            assertFalse(throttle.isThrottled());
            assertEquals(IdleFpsThrottle.ACTIVE_UNLIMITED_FPS, throttle.currentTargetFps());
            assertTrue(
                    callbacks.isEmpty(), "Non-positive delay must never fire FPS target callback");
        }
    }

    @Test
    void stateMachineTransitionsAtExactDelayIsIdempotentAndWakesImmediatelyOnActivity() {
        AtomicLong clock = new AtomicLong(1_000L);
        List<Integer> callbacks = new ArrayList<>();
        long delayMs = 10_000L;

        IdleFpsThrottle throttle =
                new IdleFpsThrottle(
                        true,
                        delayMs,
                        IdleFpsThrottle.DEFAULT_IDLE_FPS,
                        IdleFpsThrottle.ACTIVE_UNLIMITED_FPS,
                        clock::get,
                        callbacks::add);

        assertTrue(throttle.isEnabled());
        assertFalse(throttle.isThrottled());
        assertEquals(10, throttle.idleFps());
        assertEquals(260, throttle.activeFps());
        assertEquals(delayMs, throttle.idleDelayMs());
        assertEquals(0L, throttle.idleElapsedMs());
        assertEquals(260, throttle.currentTargetFps());

        // Below threshold (delayMs - 1) must remain active with zero callbacks
        clock.set(1_000L + delayMs - 1L);
        assertEquals(delayMs - 1L, throttle.idleElapsedMs());
        assertFalse(throttle.evaluateTick(true));
        assertFalse(throttle.isThrottled());
        assertEquals(260, throttle.currentTargetFps());
        assertTrue(callbacks.isEmpty());

        // Exact threshold transitions to idleFps and fires callback exactly once
        clock.set(1_000L + delayMs);
        assertEquals(delayMs, throttle.idleElapsedMs());
        assertTrue(throttle.evaluateTick(true));
        assertTrue(throttle.isThrottled());
        assertEquals(10, throttle.currentTargetFps());
        assertEquals(List.of(10), callbacks);

        // Repeated ticks while already throttled must be idempotent (no callback spam)
        clock.addAndGet(5_000L);
        assertFalse(throttle.evaluateTick(true));
        clock.addAndGet(30_000L);
        assertFalse(throttle.evaluateTick(true));
        assertTrue(throttle.isThrottled());
        assertEquals(List.of(10), callbacks);

        // touchActivity() while throttled immediately wakes to activeFps and resets idle timer
        long wakeTime = clock.get();
        assertTrue(throttle.touchActivity());
        assertFalse(throttle.isThrottled());
        assertEquals(260, throttle.currentTargetFps());
        assertEquals(0L, throttle.idleElapsedMs());
        assertEquals(List.of(10, 260), callbacks);

        // touchActivity() while already active returns false and does not fire callback
        assertFalse(throttle.touchActivity());
        assertEquals(List.of(10, 260), callbacks);

        // Remains awake for delayMs - 1 after wakeTime
        clock.set(wakeTime + delayMs - 1L);
        assertFalse(throttle.evaluateTick(true));
        assertFalse(throttle.isThrottled());
        assertEquals(List.of(10, 260), callbacks);

        // Re-throttles at exact wakeTime + delayMs
        clock.set(wakeTime + delayMs);
        assertTrue(throttle.evaluateTick(true));
        assertTrue(throttle.isThrottled());
        assertEquals(10, throttle.currentTargetFps());
        assertEquals(List.of(10, 260, 10), callbacks);
    }

    @Test
    void busyTicksPreventThrottlingDuringLongFlightsAndImmediatelyWakeIfThrottled() {
        AtomicLong clock = new AtomicLong(10_000L);
        List<Integer> callbacks = new ArrayList<>();
        long delayMs = 10_000L;

        IdleFpsThrottle throttle =
                new IdleFpsThrottle(true, delayMs, 10, 260, clock::get, callbacks::add);

        // Simulate a 30-second continuous e2a-live flight with canThrottle=false every 500ms
        for (int i = 0; i < 60; i++) {
            clock.addAndGet(500L);
            assertFalse(throttle.evaluateTick(false));
            assertFalse(throttle.isThrottled());
            assertEquals(0L, throttle.idleElapsedMs());
        }
        assertTrue(callbacks.isEmpty(), "Long busy flight must never trigger idle throttle");

        // Idle timer must start only AFTER work finishes
        long workFinishedAt = clock.get();
        clock.set(workFinishedAt + delayMs - 1L);
        assertFalse(throttle.evaluateTick(true));
        assertFalse(throttle.isThrottled());

        clock.set(workFinishedAt + delayMs);
        assertTrue(throttle.evaluateTick(true));
        assertTrue(throttle.isThrottled());
        assertEquals(List.of(10), callbacks);

        // If already throttled, evaluateTick(false) (e.g. chunk load / motion / shader reload)
        // wakes immediately
        clock.addAndGet(2_000L);
        assertFalse(throttle.evaluateTick(false));
        assertFalse(throttle.isThrottled());
        assertEquals(260, throttle.currentTargetFps());
        assertEquals(0L, throttle.idleElapsedMs());
        assertEquals(List.of(10, 260), callbacks);
    }

    @Test
    void resetClearsThrottledStateWithoutInvokingCallbackAndElapsedMsIsNonNegative() {
        AtomicLong clock = new AtomicLong(50_000L);
        List<Integer> callbacks = new ArrayList<>();

        IdleFpsThrottle throttle =
                new IdleFpsThrottle(true, 10_000L, 10, 260, clock::get, callbacks::add);

        // Defensive check: backwards clock jump must not yield negative idleElapsedMs
        clock.set(45_000L);
        assertTrue(throttle.idleElapsedMs() >= 0L, "idleElapsedMs must never be negative");

        // Enter throttled state
        clock.set(60_000L);
        assertTrue(throttle.evaluateTick(true));
        assertTrue(throttle.isThrottled());
        assertEquals(List.of(10), callbacks);

        // reset() clears throttled flag without firing callback
        throttle.reset();
        assertFalse(throttle.isThrottled());
        assertEquals(260, throttle.currentTargetFps());
        assertEquals(List.of(10), callbacks, "reset() must not invoke onFpsTargetChanged");

        // Subsequent touchActivity() sees active state and returns false with no extra callback
        assertFalse(throttle.touchActivity());
        assertEquals(List.of(10), callbacks);
    }

    @Test
    void concurrentTouchActivityAndEvaluateTickPreserveAlternatingTargetsWithoutLostWakeups()
            throws Exception {
        AtomicLong clock = new AtomicLong(1_000L);
        List<Integer> appliedTargets = Collections.synchronizedList(new ArrayList<>());

        IdleFpsThrottle throttle =
                new IdleFpsThrottle(true, 10_000L, 10, 260, clock::get, appliedTargets::add);

        int iterations = 1_500;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> ticker =
                    pool.submit(() -> {
                        awaitLatch(startGate);
                        for (int i = 0; i < iterations; i++) {
                            clock.addAndGet(15_000L);
                            throttle.evaluateTick(true);
                        }
                    });
            Future<?> waker =
                    pool.submit(() -> {
                        awaitLatch(startGate);
                        for (int i = 0; i < iterations; i++) {
                            throttle.touchActivity();
                        }
                    });
            Future<?> busyWorker =
                    pool.submit(() -> {
                        awaitLatch(startGate);
                        for (int i = 0; i < iterations; i++) {
                            throttle.evaluateTick((i & 1) == 0);
                        }
                    });

            startGate.countDown();
            ticker.get(5, TimeUnit.SECONDS);
            waker.get(5, TimeUnit.SECONDS);
            busyWorker.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        // Quiescent wakeup must always leave throttle awake and last applied target at activeFps
        throttle.touchActivity();
        assertFalse(throttle.isThrottled());
        assertEquals(260, throttle.currentTargetFps());

        List<Integer> snapshot;
        synchronized (appliedTargets) {
            snapshot = new ArrayList<>(appliedTargets);
        }
        for (int i = 0; i < snapshot.size(); i++) {
            int target = snapshot.get(i);
            assertTrue(
                    target == 10 || target == 260,
                    "Unexpected FPS target emitted under contention: " + target);
            if (i == 0) {
                assertEquals(10, target, "First FPS transition must enter idleFps");
            } else {
                assertTrue(
                        target != snapshot.get(i - 1),
                        "Consecutive duplicate FPS callbacks detected at index "
                                + i
                                + ": "
                                + target);
            }
        }
        if (!snapshot.isEmpty()) {
            assertEquals(
                    260,
                    snapshot.getLast(),
                    "Final callback after quiescent touchActivity() must be activeFps (no lost wakeup)");
        }
    }

    @Test
    void automationBootConfigParsesIdleThrottlePropertiesNormalizesAndKeepsLegacyConstructors() {
        assertEquals(
                "voxelc.automation.idleThrottleSec",
                AutomationBootConfig.PROP_IDLE_THROTTLE_SECONDS);
        assertEquals(
                "voxelc.automation.idleThrottleFps", AutomationBootConfig.PROP_IDLE_THROTTLE_FPS);
        assertEquals(
                IdleFpsThrottle.DEFAULT_IDLE_DELAY_SECONDS,
                AutomationBootConfig.DEFAULT_IDLE_THROTTLE_SECONDS);
        assertEquals(
                IdleFpsThrottle.DEFAULT_IDLE_FPS, AutomationBootConfig.DEFAULT_IDLE_THROTTLE_FPS);

        // 1. Default non-automation -> disabled
        AutomationBootConfig nonAuto = AutomationBootConfig.fromProperties(new Properties());
        assertEquals(0, nonAuto.idleThrottleSeconds());
        assertEquals(10, nonAuto.idleThrottleFps());
        assertFalse(nonAuto.isIdleThrottleEnabled());

        // Non-automation with explicit positive seconds must still keep idle throttle disabled
        Properties nonAutoExplicit = new Properties();
        nonAutoExplicit.setProperty(AutomationBootConfig.PROP_IDLE_THROTTLE_SECONDS, "15");
        AutomationBootConfig nonAutoWithProp = AutomationBootConfig.fromProperties(nonAutoExplicit);
        assertFalse(nonAutoWithProp.isIdleThrottleEnabled());

        // 2. Default automation -> 10s, 10fps, enabled
        Properties autoDefaults = new Properties();
        autoDefaults.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        AutomationBootConfig autoCfg = AutomationBootConfig.fromProperties(autoDefaults);
        assertEquals(10, autoCfg.idleThrottleSeconds());
        assertEquals(10, autoCfg.idleThrottleFps());
        assertTrue(autoCfg.isIdleThrottleEnabled());

        // 3. Explicit 0 or negative -> disabled
        for (String disabledVal : new String[] {"0", "-5"}) {
            Properties props = new Properties();
            props.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
            props.setProperty(AutomationBootConfig.PROP_IDLE_THROTTLE_SECONDS, disabledVal);
            AutomationBootConfig cfg = AutomationBootConfig.fromProperties(props);
            assertEquals(
                    0,
                    cfg.idleThrottleSeconds(),
                    "Value '" + disabledVal + "' must disable throttle");
            assertFalse(cfg.isIdleThrottleEnabled());
        }

        // 4. Explicit custom delay + rounded idle FPS
        Properties customProps = new Properties();
        customProps.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        customProps.setProperty(AutomationBootConfig.PROP_IDLE_THROTTLE_SECONDS, "25");
        customProps.setProperty(AutomationBootConfig.PROP_IDLE_THROTTLE_FPS, "15");
        AutomationBootConfig customCfg = AutomationBootConfig.fromProperties(customProps);
        assertEquals(25, customCfg.idleThrottleSeconds());
        assertEquals(20, customCfg.idleThrottleFps());
        assertTrue(customCfg.isIdleThrottleEnabled());

        // 5. Invalid non-numeric strings fall back cleanly to defaults
        Properties invalidProps = new Properties();
        invalidProps.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        invalidProps.setProperty(AutomationBootConfig.PROP_IDLE_THROTTLE_SECONDS, "abc");
        invalidProps.setProperty(AutomationBootConfig.PROP_IDLE_THROTTLE_FPS, "xyz");
        AutomationBootConfig invalidCfg = AutomationBootConfig.fromProperties(invalidProps);
        assertEquals(10, invalidCfg.idleThrottleSeconds());
        assertEquals(10, invalidCfg.idleThrottleFps());
        assertTrue(invalidCfg.isIdleThrottleEnabled());

        // 5b. Huge values exceeding int range must clamp safely (never wrap negative or truncate)
        Properties hugeProps = new Properties();
        hugeProps.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        hugeProps.setProperty(AutomationBootConfig.PROP_IDLE_THROTTLE_SECONDS, "3000000000");
        hugeProps.setProperty(AutomationBootConfig.PROP_IDLE_THROTTLE_FPS, "3000000000");
        AutomationBootConfig hugeCfg = AutomationBootConfig.fromProperties(hugeProps);
        assertEquals(AutomationBootConfig.MAX_IDLE_THROTTLE_SECONDS, hugeCfg.idleThrottleSeconds());
        assertEquals(IdleFpsThrottle.MAX_IDLE_FPS, hugeCfg.idleThrottleFps());
        assertTrue(hugeCfg.isIdleThrottleEnabled());

        Properties wrapToMidFpsProps = new Properties();
        wrapToMidFpsProps.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        wrapToMidFpsProps.setProperty(
                AutomationBootConfig.PROP_IDLE_THROTTLE_SECONDS, "9999999999");
        wrapToMidFpsProps.setProperty(
                AutomationBootConfig.PROP_IDLE_THROTTLE_FPS, "4294967326"); // 2^32 + 30
        AutomationBootConfig wrapCfg = AutomationBootConfig.fromProperties(wrapToMidFpsProps);
        assertEquals(AutomationBootConfig.MAX_IDLE_THROTTLE_SECONDS, wrapCfg.idleThrottleSeconds());
        assertEquals(IdleFpsThrottle.MAX_IDLE_FPS, wrapCfg.idleThrottleFps());

        Properties hugeNegProps = new Properties();
        hugeNegProps.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        hugeNegProps.setProperty(AutomationBootConfig.PROP_IDLE_THROTTLE_SECONDS, "-9999999999");
        hugeNegProps.setProperty(AutomationBootConfig.PROP_IDLE_THROTTLE_FPS, "-9999999999");
        AutomationBootConfig hugeNegCfg = AutomationBootConfig.fromProperties(hugeNegProps);
        assertEquals(0, hugeNegCfg.idleThrottleSeconds());
        assertFalse(hugeNegCfg.isIdleThrottleEnabled());
        assertEquals(IdleFpsThrottle.MIN_IDLE_FPS, hugeNegCfg.idleThrottleFps());

        // Direct record construction also clamps Integer.MAX_VALUE seconds safely to 24h cap
        AutomationBootConfig directMax =
                new AutomationBootConfig(
                        true,
                        true,
                        "",
                        1280,
                        720,
                        0L,
                        "terrain",
                        "",
                        300,
                        120,
                        0L,
                        8,
                        Integer.MAX_VALUE,
                        Integer.MAX_VALUE);
        assertEquals(
                AutomationBootConfig.MAX_IDLE_THROTTLE_SECONDS, directMax.idleThrottleSeconds());
        assertEquals(IdleFpsThrottle.MAX_IDLE_FPS, directMax.idleThrottleFps());
        assertEquals(
                AutomationBootConfig.MAX_IDLE_THROTTLE_SECONDS * 1_000L,
                IdleFpsThrottle.fromBootConfig(directMax, _ -> {}).idleDelayMs());

        // 6. Legacy 6-arg and 12-arg constructors remain source-compatible with sensible defaults
        AutomationBootConfig legacy6Auto = new AutomationBootConfig(true, true, "", 1280, 720, 0L);
        assertEquals(10, legacy6Auto.idleThrottleSeconds());
        assertEquals(10, legacy6Auto.idleThrottleFps());
        assertTrue(legacy6Auto.isIdleThrottleEnabled());

        AutomationBootConfig legacy6NonAuto =
                new AutomationBootConfig(false, false, "", 1280, 720, 0L);
        assertEquals(0, legacy6NonAuto.idleThrottleSeconds());
        assertEquals(10, legacy6NonAuto.idleThrottleFps());
        assertFalse(legacy6NonAuto.isIdleThrottleEnabled());

        AutomationBootConfig legacy12Auto =
                new AutomationBootConfig(
                        true, true, "", 1280, 720, 0L, "terrain", "", 300, 120, 0L, 8);
        assertEquals(10, legacy12Auto.idleThrottleSeconds());
        assertEquals(10, legacy12Auto.idleThrottleFps());
        assertTrue(legacy12Auto.isIdleThrottleEnabled());

        AutomationBootConfig legacy12NonAuto =
                new AutomationBootConfig(
                        false, false, "", 1280, 720, 0L, "terrain", "", 300, 120, 0L, 0);
        assertEquals(0, legacy12NonAuto.idleThrottleSeconds());
        assertEquals(10, legacy12NonAuto.idleThrottleFps());
        assertFalse(legacy12NonAuto.isIdleThrottleEnabled());

        // 7. IdleFpsThrottle.fromBootConfig reflects AutomationBootConfig accurately (120 default,
        // 260 when uncapFps=true)
        IdleFpsThrottle fromCustom = IdleFpsThrottle.fromBootConfig(customCfg, _ -> {});
        assertTrue(fromCustom.isEnabled());
        assertEquals(25_000L, fromCustom.idleDelayMs());
        assertEquals(20, fromCustom.idleFps());
        assertEquals(IdleFpsThrottle.DEFAULT_ACTIVE_FPS, fromCustom.activeFps());
        assertFalse(fromCustom.isThrottled());
        assertEquals(IdleFpsThrottle.DEFAULT_ACTIVE_FPS, fromCustom.currentTargetFps());

        Properties uncapProps = new Properties(customProps);
        uncapProps.setProperty(AutomationBootConfig.PROP_UNCAP_FPS, "true");
        IdleFpsThrottle fromUncapped =
                IdleFpsThrottle.fromBootConfig(
                        AutomationBootConfig.fromProperties(uncapProps), _ -> {});
        assertEquals(IdleFpsThrottle.ACTIVE_UNLIMITED_FPS, fromUncapped.activeFps());
        assertEquals(IdleFpsThrottle.ACTIVE_UNLIMITED_FPS, fromUncapped.currentTargetFps());

        IdleFpsThrottle fromNonAuto = IdleFpsThrottle.fromBootConfig(nonAuto, _ -> {});
        assertFalse(fromNonAuto.isEnabled());
        assertEquals(0L, fromNonAuto.idleDelayMs());
        assertFalse(fromNonAuto.isThrottled());
    }

    @Test
    void clientAutomationControllerStatusJsonExposesIdleThrottleFieldsForEnabledAndDisabledConfigs(
            @TempDir Path gameDir) throws Exception {
        // Enabled (default automation)
        Properties enabledProps = new Properties();
        enabledProps.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        AutomationBootConfig enabledCfg = AutomationBootConfig.fromProperties(enabledProps);

        JsonObject enabledStatus = queryStatusJson(gameDir.resolve("enabled"), enabledCfg);
        assertTrue(
                enabledStatus.has("idleThrottleEnabled"),
                "statusJson must expose idleThrottleEnabled");
        assertTrue(enabledStatus.has("idleThrottled"), "statusJson must expose idleThrottled");
        assertTrue(enabledStatus.has("idleThrottleFps"), "statusJson must expose idleThrottleFps");
        assertTrue(
                enabledStatus.has("idleThrottleDelayMs"),
                "statusJson must expose idleThrottleDelayMs");
        assertTrue(enabledStatus.get("idleThrottleEnabled").getAsBoolean());
        assertFalse(enabledStatus.get("idleThrottled").getAsBoolean());
        assertEquals(10, enabledStatus.get("idleThrottleFps").getAsInt());
        assertEquals(10_000L, enabledStatus.get("idleThrottleDelayMs").getAsLong());

        // Disabled via voxelc.automation.idleThrottleSec=0
        Properties disabledProps = new Properties();
        disabledProps.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        disabledProps.setProperty(AutomationBootConfig.PROP_IDLE_THROTTLE_SECONDS, "0");
        AutomationBootConfig disabledCfg = AutomationBootConfig.fromProperties(disabledProps);

        JsonObject disabledStatus = queryStatusJson(gameDir.resolve("disabled"), disabledCfg);
        assertFalse(disabledStatus.get("idleThrottleEnabled").getAsBoolean());
        assertFalse(disabledStatus.get("idleThrottled").getAsBoolean());
        assertEquals(10, disabledStatus.get("idleThrottleFps").getAsInt());
        assertEquals(0L, disabledStatus.get("idleThrottleDelayMs").getAsLong());
    }

    @Test
    void statusJsonExecuteAsyncAndClientCommandsImmediatelyWakeThrottledControllerToActiveFps(
            @TempDir Path gameDir) throws Exception {
        verifyThrottleWakeTarget(
                gameDir.resolve("capped120"), false, IdleFpsThrottle.DEFAULT_ACTIVE_FPS);
        verifyThrottleWakeTarget(
                gameDir.resolve("uncap260"), true, IdleFpsThrottle.ACTIVE_UNLIMITED_FPS);
    }

    private static void verifyThrottleWakeTarget(
            Path gameDir, boolean uncapFps, int expectedActiveFps) throws Exception {
        Properties props = new Properties();
        props.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        if (uncapFps) {
            props.setProperty(AutomationBootConfig.PROP_UNCAP_FPS, "true");
        }
        AutomationBootConfig bootCfg = AutomationBootConfig.fromProperties(props);
        AtomicLong clock = new AtomicLong(1_000L);

        HostGraphicsPort fakeGraphics = fakeGraphicsPort();
        try (VoxelCClientRuntime runtime =
                VoxelCClientRuntime.createForTesting(
                        ConfigTable.defaults(),
                        fakeGraphics,
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {

            ClientAutomationController controller =
                    new ClientAutomationController(
                            bootCfg,
                            gameDir,
                            runtime.controller(),
                            new TerrainCoordinator(runtime.config()),
                            runtime.framePipeline().shaderPipelineManager(),
                            runtime.framePipeline(),
                            runtime.hostClientPort(),
                            clock::get);
            try {
                IdleFpsThrottle throttle = controller.idleThrottleForTesting();
                assertTrue(throttle.isEnabled());
                assertFalse(throttle.isThrottled());
                assertEquals(expectedActiveFps, throttle.activeFps());

                // 1. Advance 10s -> controller transitions into 10 FPS idle throttle
                clock.addAndGet(10_000L);
                assertTrue(throttle.evaluateTick(true));
                assertTrue(throttle.isThrottled());
                assertEquals(10, throttle.currentTargetFps());

                // 2. statusJson() must immediately wake controller and report idleThrottled=false,
                // maxFps=expectedActiveFps
                JsonObject wokeByStatus =
                        JsonParser.parseString(controller.statusJson()).getAsJsonObject();
                assertFalse(throttle.isThrottled());
                assertFalse(wokeByStatus.get("idleThrottled").getAsBoolean());
                assertEquals(expectedActiveFps, wokeByStatus.get("maxFps").getAsInt());

                // 3. Re-throttle after another 10s, then wake via executeAsync(...)
                clock.addAndGet(10_000L);
                assertTrue(throttle.evaluateTick(true));
                assertTrue(throttle.isThrottled());

                String tbResp =
                        controller
                                .executeAsync(
                                        AutomationHostBridge.ACTION_TESTBENCH,
                                        "{\"action\":\"status\"}",
                                        1_000L)
                                .get(2, TimeUnit.SECONDS);
                assertTrue(
                        JsonParser.parseString(tbResp).getAsJsonObject().get("ok").getAsBoolean());
                assertFalse(throttle.isThrottled());
                assertEquals(expectedActiveFps, throttle.currentTargetFps());

                // Subsequent statusJson() reflects expectedActiveFps
                JsonObject afterExec =
                        JsonParser.parseString(controller.statusJson()).getAsJsonObject();
                assertFalse(afterExec.get("idleThrottled").getAsBoolean());
                assertEquals(expectedActiveFps, afterExec.get("maxFps").getAsInt());

                // 4. Re-throttle after another 10s, then wake via runCommandMutationAsync(...)
                clock.addAndGet(10_000L);
                assertTrue(throttle.evaluateTick(true));
                assertTrue(throttle.isThrottled());

                String cmdOut =
                        controller
                                .runCommandMutationAsync(
                                        "testWake", () -> CompletableFuture.completedFuture("ok"))
                                .get(2, TimeUnit.SECONDS);
                assertEquals("ok", cmdOut);
                assertFalse(throttle.isThrottled());
                assertEquals(expectedActiveFps, throttle.currentTargetFps());
            } finally {
                controller.close();
            }
        }
    }

    private static HostGraphicsPort fakeGraphicsPort() {
        return new HostGraphicsPort() {
            @Override
            public boolean isVulkanBackendActive() {
                return true;
            }

            @Override
            public long physicalDeviceHandle() {
                return 0x100L;
            }

            @Override
            public long deviceHandle() {
                return 0x200L;
            }

            @Override
            public long currentCommandBufferHandle() {
                return 0L;
            }

            @Override
            public Set<String> enabledFeatures() {
                return Set.of("bufferInt64Atomics");
            }

            @Override
            public boolean isBufferInt64AtomicsEnabled() {
                return true;
            }

            @Override
            public boolean isSharedInt64AtomicsEnabled() {
                return false;
            }

            @Override
            public boolean isBindlessTexturesEnabled() {
                return false;
            }

            @Override
            public boolean isSubgroupSizeControlEnabled() {
                return false;
            }
        };
    }

    private static JsonObject queryStatusJson(Path gameDir, AutomationBootConfig bootCfg) {
        HostGraphicsPort fakeGraphics = fakeGraphicsPort();

        try (VoxelCClientRuntime runtime =
                VoxelCClientRuntime.createForTesting(
                        ConfigTable.defaults(),
                        fakeGraphics,
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {

            ClientAutomationController controller =
                    new ClientAutomationController(
                            bootCfg,
                            gameDir,
                            runtime.controller(),
                            new TerrainCoordinator(runtime.config()),
                            runtime.framePipeline().shaderPipelineManager(),
                            runtime.framePipeline(),
                            runtime.hostClientPort());
            try {
                DiagnosticsSpi.registerAutomationHost(controller);
                return JsonParser.parseString(controller.statusJson()).getAsJsonObject();
            } finally {
                controller.close();
                DiagnosticsSpi.reset();
            }
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting on start gate", e);
        }
    }
}
