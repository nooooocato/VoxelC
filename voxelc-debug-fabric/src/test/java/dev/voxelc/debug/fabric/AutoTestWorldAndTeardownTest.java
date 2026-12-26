package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for persisted 3D {@code voxelc_autotest_terrain} defaults, opt-in flat preset, 4
 * auto-seeded 3D bookmarks, {@code Y=260} Sky-Deck default, and {@link E2aWatchdog} / teardown.
 */
class AutoTestWorldAndTeardownTest {

    @Test
    void defaultsToPersistedTerrainWorldWithSkyDeckAndSupportsFlatFallback() {
        Properties terrainProps = new Properties();
        terrainProps.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        AutomationBootConfig terrainCfg = AutomationBootConfig.fromProperties(terrainProps);

        assertFalse(terrainCfg.isFlatPreset());
        assertEquals(
                AutomationBootConfig.AUTOTEST_TERRAIN_WORLD_NAME, terrainCfg.targetWorldName());
        assertEquals("voxelc_autotest_terrain", terrainCfg.targetWorldName());
        assertEquals(AutoTestWorldCreator.SKY_DECK_ORIGIN_Y, terrainCfg.defaultTestbenchOriginY());
        assertEquals(260, AutoTestWorldCreator.defaultTestbenchOriginY(false));
        assertEquals(20260326L, AutoTestWorldCreator.TERRAIN_WORLD_SEED);

        Properties flatProps = new Properties();
        flatProps.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        flatProps.setProperty(AutomationBootConfig.PROP_AUTOTEST_PRESET, "flat");
        AutomationBootConfig flatCfg = AutomationBootConfig.fromProperties(flatProps);

        assertTrue(flatCfg.isFlatPreset());
        assertFalse(flatCfg.isAmplifiedPreset());
        assertEquals(AutomationBootConfig.AUTOTEST_FLAT_WORLD_NAME, flatCfg.targetWorldName());
        assertEquals("voxelc_autotest", flatCfg.targetWorldName());
        assertEquals(AutoTestWorldCreator.FLAT_ORIGIN_Y, flatCfg.defaultTestbenchOriginY());
        assertEquals(-60, AutoTestWorldCreator.defaultTestbenchOriginY(true));

        Properties ampProps = new Properties();
        ampProps.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        ampProps.setProperty(AutomationBootConfig.PROP_AUTOTEST_PRESET, "amplified");
        AutomationBootConfig ampCfg = AutomationBootConfig.fromProperties(ampProps);

        assertTrue(ampCfg.isAmplifiedPreset());
        assertFalse(ampCfg.isFlatPreset());
        assertEquals(AutomationBootConfig.AUTOTEST_AMPLIFIED_WORLD_NAME, ampCfg.targetWorldName());
        assertEquals("voxelc_autotest_amplified", ampCfg.targetWorldName());
        assertTrue(AutoTestWorldCreator.isAutoTestWorldName("voxelc_autotest_amplified"));
        assertEquals(AutoTestWorldCreator.SKY_DECK_ORIGIN_Y, ampCfg.defaultTestbenchOriginY());
    }

    @Test
    void seedsFourDeterministic3DTerrainBookmarksIdempotently(@TempDir Path gameDir) {
        List<BookmarkStore.SceneBookmark> defaults = AutoTestWorldCreator.defaultTerrainBookmarks();
        assertEquals(4, defaults.size());

        BookmarkStore store = new BookmarkStore(gameDir);
        store.seedMissing(defaults);

        assertTrue(store.get("terrain_overlook").isPresent());
        assertTrue(store.get("terrain_canopy").isPresent());
        assertTrue(store.get("terrain_cave").isPresent());
        assertTrue(store.get("terrain_aerial_y320").isPresent());
        assertEquals(320.0, store.get("terrain_aerial_y320").orElseThrow().pose().y());

        // Custom user edit must not be clobbered on subsequent seedMissing calls
        BookmarkStore.SceneBookmark custom =
                new BookmarkStore.SceneBookmark(
                        "terrain_overlook",
                        "custom",
                        PoseLockState.PoseSpec.simple(99.0, 150.0, -42.0, 10.0f, 5.0f),
                        "");
        store.put(custom);
        store.seedMissing(defaults);
        assertEquals(99.0, store.get("terrain_overlook").orElseThrow().pose().x());
    }

    @Test
    void e2aWatchdogTriggersGracefulThenHaltOnIdleTtlAndParentDeath() {
        AtomicLong nowMs = new AtomicLong(1_000L);
        AtomicInteger gracefulCalls = new AtomicInteger();
        AtomicInteger haltCode = new AtomicInteger(-1);
        AtomicBoolean parentAlive = new AtomicBoolean(true);

        // Inactive when nonce is blank
        E2aWatchdog inactive =
                new E2aWatchdog(
                        "",
                        600_000L,
                        120_000L,
                        10_000L,
                        nowMs::get,
                        parentAlive::get,
                        gracefulCalls::incrementAndGet,
                        haltCode::set);
        assertFalse(inactive.isArmed());
        nowMs.addAndGet(900_000L);
        inactive.pollOnce();
        assertEquals(0, gracefulCalls.get());
        assertEquals(-1, haltCode.get());

        // Armed watchdog: idle timeout fires graceful stop, then halt(2) after grace window
        nowMs.set(10_000L);
        E2aWatchdog watchdog =
                new E2aWatchdog(
                        "nonce-123",
                        600_000L,
                        120_000L,
                        10_000L,
                        nowMs::get,
                        parentAlive::get,
                        gracefulCalls::incrementAndGet,
                        haltCode::set);
        assertTrue(watchdog.isArmed());

        nowMs.addAndGet(100_000L);
        watchdog.touchActivity();
        watchdog.pollOnce();
        assertEquals(0, gracefulCalls.get(), "touchActivity must reset idle timer");

        nowMs.addAndGet(121_000L);
        watchdog.pollOnce();
        assertEquals(1, gracefulCalls.get(), "Idle expiry must trigger graceful stop");
        assertEquals(-1, haltCode.get(), "Halt must wait for 10s grace window");

        nowMs.addAndGet(10_500L);
        watchdog.pollOnce();
        assertEquals(
                2,
                haltCode.get(),
                "Halt(2) must fire if JVM ignores graceful stop past grace window");

        // Parent process exit triggers immediate graceful stop
        gracefulCalls.set(0);
        haltCode.set(-1);
        nowMs.set(50_000L);
        parentAlive.set(false);
        E2aWatchdog parentWatch =
                new E2aWatchdog(
                        "nonce-456",
                        600_000L,
                        120_000L,
                        10_000L,
                        nowMs::get,
                        parentAlive::get,
                        gracefulCalls::incrementAndGet,
                        haltCode::set);
        parentWatch.pollOnce();
        assertEquals(
                1,
                gracefulCalls.get(),
                "Dead parent launcher must trigger immediate graceful stop");
    }

    @Test
    void processIdentityMatchAcceptsWithinFiveSecondsAndRejectsRecycledPid() {
        assertTrue(E2aWatchdog.matchesProcessStartInstant(1_700_000_000_000L, 1_700_000_004_900L));
        assertTrue(E2aWatchdog.matchesProcessStartInstant(1_700_000_000_000L, 1_699_999_995_100L));
        assertFalse(E2aWatchdog.matchesProcessStartInstant(1_700_000_000_000L, 1_700_000_010_000L));
        assertFalse(E2aWatchdog.matchesProcessStartInstant(0L, 1_700_000_000_000L));
    }

    @Test
    void instanceDiscoveryPreservesFileUntilCloseNotPrematureShutdown(@TempDir Path gameDir)
            throws Exception {
        InstanceDiscoveryManager mgr =
                new InstanceDiscoveryManager(
                        gameDir,
                        ProcessHandle.current().pid(),
                        1_700_000_000_000L,
                        1_700_000_000_100L,
                        true);
        mgr.publishBoundPort(26_300);
        Path instFile = InstanceDiscoveryManager.instanceFilePath(gameDir);
        assertTrue(Files.isRegularFile(instFile));
        mgr.markShuttingDown();
        assertTrue(
                Files.isRegularFile(instFile),
                "instance.json must remain on disk during graceful shutdown until JVM exit/close()");
        mgr.close();
        assertFalse(Files.exists(instFile));
    }
}
