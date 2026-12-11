package dev.voxelc.debug.fabric;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TDD suite for host-wide cross-worktree GPU mutual exclusion in {@link AutomationInstanceLock}.
 */
final class GlobalGpuInstanceLockTest {

    @Test
    void resolveGlobalLockPathSupportsDefaultOverrideAndNoneOptOut(@TempDir Path tempDir) {
        Properties defaultProps = new Properties();
        defaultProps.setProperty("user.home", tempDir.toString());
        assertEquals(
                tempDir.resolve(".voxelc").resolve(AutomationInstanceLock.GLOBAL_LOCK_FILE_NAME)
                        .toAbsolutePath().normalize(),
                AutomationInstanceLock.resolveGlobalLockPath(defaultProps));

        Properties overrideProps = new Properties();
        Path custom = tempDir.resolve("custom/gpu.lock");
        overrideProps.setProperty(AutomationInstanceLock.PROP_GLOBAL_LOCK_FILE, custom.toString());
        assertEquals(custom.toAbsolutePath().normalize(), AutomationInstanceLock.resolveGlobalLockPath(overrideProps));

        for (String optOut : new String[]{"none", "NONE", "off"}) {
            Properties optOutProps = new Properties();
            optOutProps.setProperty("user.home", tempDir.toString());
            optOutProps.setProperty(AutomationInstanceLock.PROP_GLOBAL_LOCK_FILE, optOut);
            assertNull(AutomationInstanceLock.resolveGlobalLockPath(optOutProps),
                    "Value '" + optOut + "' must disable host-wide lock");
        }
    }

    @Test
    void blocksSecondWorktreeFailFastWithOwnerDiagnosticsAndReleasesCleanly(@TempDir Path tempDir) throws Exception {
        Path worktreeA = tempDir.resolve("wt-a/run");
        Path worktreeB = tempDir.resolve("wt-b/run");
        Path globalLock = tempDir.resolve("shared/gpu-client.lock");
        Path ownerFile = AutomationInstanceLock.ownerMetadataPath(globalLock);

        try (AutomationInstanceLock lockA = AutomationInstanceLock.acquireOrThrow(worktreeA, globalLock)) {
            assertNotNull(lockA);
            assertTrue(Files.isRegularFile(globalLock));
            assertTrue(Files.isRegularFile(ownerFile));
            String ownerMeta = Files.readString(ownerFile, StandardCharsets.UTF_8);
            assertTrue(ownerMeta.contains("pid=" + ProcessHandle.current().pid()), ownerMeta);
            assertTrue(ownerMeta.contains("gameDir=" + worktreeA.toAbsolutePath().normalize()), ownerMeta);

            // Second worktree must fail fast with actionable owner info
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> AutomationInstanceLock.acquireOrThrow(worktreeB, globalLock));
            assertTrue(ex.getMessage().contains(globalLock.toAbsolutePath().normalize().toString()), ex.getMessage());
            assertTrue(ex.getMessage().contains(worktreeA.toAbsolutePath().normalize().toString()), ex.getMessage());
            assertTrue(ex.getMessage().contains("pid=" + ProcessHandle.current().pid()), ex.getMessage());
            // Failed second worktree must NOT leave its own local lock stuck open
            assertFalse(Files.exists(AutomationInstanceLock.lockFilePath(worktreeB)));
        }

        // Closing lockA removes owner sidecar and allows worktreeB to acquire immediately
        assertFalse(Files.exists(ownerFile), "Owner sidecar should be cleaned up on graceful close");
        try (AutomationInstanceLock lockB = AutomationInstanceLock.acquireOrThrow(worktreeB, globalLock)) {
            assertNotNull(lockB);
            assertTrue(Files.isRegularFile(ownerFile));
            String ownerMetaB = Files.readString(ownerFile, StandardCharsets.UTF_8);
            assertTrue(ownerMetaB.contains("gameDir=" + worktreeB.toAbsolutePath().normalize()), ownerMetaB);
        }
    }

    @Test
    void staleOwnerSidecarWithoutHeldKernelLockNeverBlocksNewAcquisition(@TempDir Path tempDir) throws Exception {
        Path worktree = tempDir.resolve("wt-fresh/run");
        Path globalLock = tempDir.resolve("shared/gpu-client.lock");
        Path ownerFile = AutomationInstanceLock.ownerMetadataPath(globalLock);
        Files.createDirectories(globalLock.getParent());
        Files.writeString(ownerFile, "pid=999999\ngameDir=/dead/worktree\n", StandardCharsets.UTF_8);

        try (AutomationInstanceLock lock = AutomationInstanceLock.acquireOrThrow(worktree, globalLock)) {
            assertNotNull(lock);
            String updated = Files.readString(ownerFile, StandardCharsets.UTF_8);
            assertTrue(updated.contains("pid=" + ProcessHandle.current().pid()), updated);
            assertTrue(updated.contains("gameDir=" + worktree.toAbsolutePath().normalize()), updated);
        }
    }

    @Test
    void nullGlobalLockPathStillEnforcesPerGameDirLock(@TempDir Path tempDir) {
        Path worktreeA = tempDir.resolve("wt-a/run");
        Path worktreeB = tempDir.resolve("wt-b/run");

        try (AutomationInstanceLock lockA = AutomationInstanceLock.acquireOrThrow(worktreeA, null);
             AutomationInstanceLock lockB = AutomationInstanceLock.acquireOrThrow(worktreeB, null)) {
            assertNotNull(lockA);
            assertNotNull(lockB);
            assertThrows(IllegalStateException.class,
                    () -> AutomationInstanceLock.acquireOrThrow(worktreeA, null));
        }
    }
}
