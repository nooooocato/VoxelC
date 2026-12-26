package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InstanceDiscoveryAndVvlCaptureTest {

    @Test
    void writesReadsUpdatesAndPurgesStalePidInstanceJson(@TempDir Path gameDir) throws Exception {
        InstanceDiscoveryManager manager =
                new InstanceDiscoveryManager(
                        gameDir, 42424L, 1_700_000_000_000L, 1_700_000_000_500L, true);

        manager.publishBoundPort(26_312);
        Path file = InstanceDiscoveryManager.instanceFilePath(gameDir);
        assertTrue(Files.isRegularFile(file));

        Optional<InstanceDiscoveryManager.InstanceRecord> alive =
                InstanceDiscoveryManager.readLiveInstance(gameDir, pid -> pid == 42424L);
        assertTrue(alive.isPresent());
        assertEquals(42424L, alive.get().pid());
        assertEquals(26_312, alive.get().port());
        assertEquals(1_700_000_000_500L, alive.get().javaBuildStamp());
        assertTrue(alive.get().automationMode());
        assertEquals("", alive.get().worldName());

        manager.updateWorldName("voxelc_autotest");
        Optional<InstanceDiscoveryManager.InstanceRecord> updated =
                InstanceDiscoveryManager.readLiveInstance(gameDir, pid -> pid == 42424L);
        assertTrue(updated.isPresent());
        assertEquals("voxelc_autotest", updated.get().worldName());

        // Dead PID check must delete stale instance.json and return empty
        Optional<InstanceDiscoveryManager.InstanceRecord> dead =
                InstanceDiscoveryManager.readLiveInstance(gameDir, _ -> false);
        assertTrue(dead.isEmpty());
        assertFalse(
                Files.exists(file), "Stale dead-PID instance.json must be removed automatically");

        // Re-publish and verify close() removes instance.json cleanly
        manager.publishBoundPort(26_300);
        assertTrue(Files.isRegularFile(file));
        manager.close();
        assertFalse(Files.exists(file));
    }

    @Test
    void detectsStaleJavaBuildStampAgainstModifiedSourceTree(@TempDir Path repoDir)
            throws Exception {
        Path srcFile = repoDir.resolve("voxelc-core/src/main/java/dev/voxelc/core/Sample.java");
        Files.createDirectories(srcFile.getParent());
        Files.writeString(
                srcFile, "package dev.voxelc.core; class Sample {}", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(srcFile, FileTime.fromMillis(10_000L));

        assertFalse(
                InstanceDiscoveryManager.isJavaRuntimeStale(
                        List.of(repoDir.resolve("voxelc-core/src")), 10_000L));
        assertFalse(
                InstanceDiscoveryManager.isJavaRuntimeStale(
                        List.of(repoDir.resolve("voxelc-core/src")), 15_000L));

        Files.setLastModifiedTime(srcFile, FileTime.fromMillis(20_000L));
        assertTrue(
                InstanceDiscoveryManager.isJavaRuntimeStale(
                        List.of(repoDir.resolve("voxelc-core/src")), 15_000L));
    }

    @Test
    void capturesDirectAndIncrementalLogVvlErrorsWithCheckpointDelta(@TempDir Path gameDir)
            throws Exception {
        Path logsDir = gameDir.resolve("logs");
        Files.createDirectories(logsDir);
        Path latestLog = logsDir.resolve("latest.log");
        Files.writeString(
                latestLog,
                "[22:00:00] [Render thread/INFO]: Normal startup line\n"
                        + "[22:00:01] [Render thread/ERROR]: Validation Error: [ VUID-vkCmdDispatch-None-08600 ] Object 0: handle = 0x1\n",
                StandardCharsets.UTF_8);

        VvlErrorTracker tracker = new VvlErrorTracker(latestLog);
        tracker.pollLogFile();
        assertEquals(1, tracker.totalErrorCount());
        assertEquals(1, tracker.recentErrors().size());
        assertTrue(tracker.recentErrors().getFirst().contains("VUID-vkCmdDispatch-None-08600"));

        int checkpoint = tracker.totalErrorCount();
        assertTrue(tracker.errorsSince(checkpoint).isEmpty());

        // Append normal lines + 1 new VVL error + 1 direct callback error
        Files.writeString(
                latestLog,
                "[22:00:02] [Render thread/INFO]: Frame steady\n"
                        + "[22:00:03] [Render thread/WARN]: VUID-VkImageMemoryBarrier2-oldLayout-01197 layout mismatch\n",
                StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);
        tracker.pollLogFile();
        tracker.recordValidationMessage(
                "Validation Error: [ VUID-vkCmdCopyBuffer-size-00112 ] out of bounds");

        assertEquals(3, tracker.totalErrorCount());
        List<String> delta = tracker.errorsSince(checkpoint);
        assertEquals(2, delta.size());
        assertTrue(delta.get(0).contains("VUID-VkImageMemoryBarrier2-oldLayout-01197"));
        assertTrue(delta.get(1).contains("VUID-vkCmdCopyBuffer-size-00112"));

        // Bounded retention caps memory while totalErrorCount remains monotonic and errorsSince
        // slices accurately
        int beforeBurst = tracker.totalErrorCount();
        for (int i = 0; i < 600; i++) {
            tracker.recordValidationMessage("VUID-Burst-Error-" + i);
        }
        assertEquals(beforeBurst + 600, tracker.totalErrorCount());
        assertEquals(32, tracker.recentErrors().size());
        List<String> tailDelta = tracker.errorsSince(beforeBurst + 595);
        assertEquals(5, tailDelta.size());
        assertTrue(tailDelta.getLast().contains("VUID-Burst-Error-599"));
    }

    @Test
    void enforcesSingleLiveAutomationInstanceViaOsFileLock(@TempDir Path gameDir) throws Exception {
        InstanceDiscoveryManager firstDiscovery =
                new InstanceDiscoveryManager(
                        gameDir,
                        ProcessHandle.current().pid(),
                        1_700_000_000_000L,
                        1_700_000_000_100L,
                        true);
        firstDiscovery.publishBoundPort(26_300);

        try (AutomationInstanceLock lock1 = AutomationInstanceLock.acquireOrThrow(gameDir)) {
            assertTrue(Files.isRegularFile(AutomationInstanceLock.lockFilePath(gameDir)));

            IllegalStateException dup =
                    assertThrows(
                            IllegalStateException.class,
                            () -> AutomationInstanceLock.acquireOrThrow(gameDir));
            assertTrue(
                    dup.getMessage().contains("26300")
                            || dup.getMessage().contains("already running"),
                    "Duplicate launch failure must report existing instance details: "
                            + dup.getMessage());
        } finally {
            firstDiscovery.close();
        }

        // After releasing lock1, a new instance must acquire cleanly
        try (AutomationInstanceLock lock2 = AutomationInstanceLock.acquireOrThrow(gameDir)) {
            assertTrue(Files.isRegularFile(AutomationInstanceLock.lockFilePath(gameDir)));
        }
    }
}
