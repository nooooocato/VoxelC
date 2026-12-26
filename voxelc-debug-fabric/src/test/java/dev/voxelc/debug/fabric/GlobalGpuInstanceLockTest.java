package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TDD suite for host-wide cross-worktree GPU mutual exclusion in {@link AutomationInstanceLock},
 * including real cross-process OS {@link FileLock} contention and forcible-kill auto-release.
 */
final class GlobalGpuInstanceLockTest {

    /**
     * Minimal child JVM entrypoint that acquires a real OS kernel FileLock + owner sidecar until
     * killed.
     */
    public static final class CrossProcessLockHolder {
        public static void main(String[] args) throws Exception {
            Path gameDir = Path.of(args[0]).toAbsolutePath().normalize();
            Path globalLock = Path.of(args[1]).toAbsolutePath().normalize();
            Files.createDirectories(globalLock.getParent());
            try (FileChannel ch =
                            FileChannel.open(
                                    globalLock,
                                    StandardOpenOption.CREATE,
                                    StandardOpenOption.WRITE);
                    FileLock lock = ch.tryLock()) {
                if (lock == null) {
                    System.out.println("LOCK_BUSY");
                    System.out.flush();
                    System.exit(2);
                }
                Path owner = AutomationInstanceLock.ownerMetadataPath(globalLock);
                Files.writeString(
                        owner,
                        "pid=" + ProcessHandle.current().pid() + "\ngameDir=" + gameDir + "\n",
                        StandardCharsets.UTF_8);
                System.out.println("LOCKED:" + ProcessHandle.current().pid());
                System.out.flush();
                Thread.sleep(60_000L);
            }
        }
    }

    @Test
    void resolveGlobalLockPathSupportsDefaultOverrideNoneAndContextualInvalidPath(
            @TempDir Path tempDir) {
        Properties defaultProps = new Properties();
        defaultProps.setProperty("user.home", tempDir.toString());
        assertEquals(
                tempDir.resolve(".voxelc")
                        .resolve(AutomationInstanceLock.GLOBAL_LOCK_FILE_NAME)
                        .toAbsolutePath()
                        .normalize(),
                AutomationInstanceLock.resolveGlobalLockPath(defaultProps));

        Properties overrideProps = new Properties();
        Path custom = tempDir.resolve("custom/gpu.lock");
        overrideProps.setProperty(AutomationInstanceLock.PROP_GLOBAL_LOCK_FILE, custom.toString());
        assertEquals(
                custom.toAbsolutePath().normalize(),
                AutomationInstanceLock.resolveGlobalLockPath(overrideProps));

        for (String optOut : new String[] {"none", "NONE", "off"}) {
            Properties optOutProps = new Properties();
            optOutProps.setProperty("user.home", tempDir.toString());
            optOutProps.setProperty(AutomationInstanceLock.PROP_GLOBAL_LOCK_FILE, optOut);
            assertNull(
                    AutomationInstanceLock.resolveGlobalLockPath(optOutProps),
                    "Value '" + optOut + "' must disable host-wide lock");
        }

        Properties badProps = new Properties();
        badProps.setProperty(
                AutomationInstanceLock.PROP_GLOBAL_LOCK_FILE, "bad\u0000path/gpu.lock");
        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> AutomationInstanceLock.resolveGlobalLockPath(badProps));
        assertTrue(
                ex.getMessage().contains(AutomationInstanceLock.PROP_GLOBAL_LOCK_FILE),
                ex.getMessage());
    }

    @Test
    void customLockFilenamesIsolateOwnerMetadataSidecars(@TempDir Path tempDir) throws Exception {
        Path sharedDir = tempDir.resolve("shared");
        Path seatA = sharedDir.resolve("seat-a.lock");
        Path seatB = sharedDir.resolve("seat-b.lock");
        Path defaultLock = sharedDir.resolve("gpu-client.lock");

        assertEquals(
                sharedDir.resolve("gpu-client.owner"),
                AutomationInstanceLock.ownerMetadataPath(defaultLock));
        assertEquals(
                sharedDir.resolve("seat-a.owner"), AutomationInstanceLock.ownerMetadataPath(seatA));
        assertEquals(
                sharedDir.resolve("seat-b.owner"), AutomationInstanceLock.ownerMetadataPath(seatB));

        Path wtA = tempDir.resolve("wt-a/run");
        Path wtB = tempDir.resolve("wt-b/run");
        try (AutomationInstanceLock lockA = AutomationInstanceLock.acquireOrThrow(wtA, seatA)) {
            assertNotNull(lockA);
            try (AutomationInstanceLock lockB = AutomationInstanceLock.acquireOrThrow(wtB, seatB)) {
                assertNotNull(lockB);
                assertTrue(Files.isRegularFile(sharedDir.resolve("seat-a.owner")));
                assertTrue(Files.isRegularFile(sharedDir.resolve("seat-b.owner")));
            }
            // Closing seatB must NOT delete seatA's owner sidecar
            assertTrue(Files.isRegularFile(sharedDir.resolve("seat-a.owner")));
            assertFalse(Files.exists(sharedDir.resolve("seat-b.owner")));
        }
        assertFalse(Files.exists(sharedDir.resolve("seat-a.owner")));
    }

    @Test
    void blocksSecondWorktreeFailFastWithOwnerDiagnosticsAndDoubleCloseIsIdempotent(
            @TempDir Path tempDir) throws Exception {
        Path worktreeA = tempDir.resolve("wt-a/run");
        Path worktreeB = tempDir.resolve("wt-b/run");
        Path globalLock = tempDir.resolve("shared/gpu-client.lock");
        Path ownerFile = AutomationInstanceLock.ownerMetadataPath(globalLock);

        AutomationInstanceLock lockA = AutomationInstanceLock.acquireOrThrow(worktreeA, globalLock);
        try {
            assertTrue(Files.isRegularFile(globalLock));
            assertTrue(Files.isRegularFile(ownerFile));
            String ownerMeta = Files.readString(ownerFile, StandardCharsets.UTF_8);
            assertTrue(ownerMeta.contains("pid=" + ProcessHandle.current().pid()), ownerMeta);
            assertTrue(
                    ownerMeta.contains("gameDir=" + worktreeA.toAbsolutePath().normalize()),
                    ownerMeta);

            IllegalStateException ex =
                    assertThrows(
                            IllegalStateException.class,
                            () -> AutomationInstanceLock.acquireOrThrow(worktreeB, globalLock));
            assertTrue(
                    ex.getMessage().contains(globalLock.toAbsolutePath().normalize().toString()),
                    ex.getMessage());
            assertTrue(
                    ex.getMessage().contains(worktreeA.toAbsolutePath().normalize().toString()),
                    ex.getMessage());
            assertTrue(
                    ex.getMessage().contains("pid=" + ProcessHandle.current().pid()),
                    ex.getMessage());
            assertFalse(Files.exists(AutomationInstanceLock.lockFilePath(worktreeB)));
        } finally {
            lockA.close();
            lockA.close(); // Idempotent double-close
        }

        assertFalse(
                Files.exists(ownerFile), "Owner sidecar should be cleaned up on graceful close");
        try (AutomationInstanceLock lockB =
                AutomationInstanceLock.acquireOrThrow(worktreeB, globalLock)) {
            assertNotNull(lockB);
            assertTrue(Files.isRegularFile(ownerFile));
            String ownerMetaB = Files.readString(ownerFile, StandardCharsets.UTF_8);
            assertTrue(
                    ownerMetaB.contains("gameDir=" + worktreeB.toAbsolutePath().normalize()),
                    ownerMetaB);
        }
    }

    @Test
    void rejectsGlobalLockSameAsLocalLockAndDirectoryGlobalLockWithAccuratePath(
            @TempDir Path tempDir) throws Exception {
        Path worktree = tempDir.resolve("wt-same/run");
        Path localLock = AutomationInstanceLock.lockFilePath(worktree);

        IllegalArgumentException sameEx =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> AutomationInstanceLock.acquireOrThrow(worktree, localLock));
        assertTrue(
                sameEx.getMessage().contains(localLock.toAbsolutePath().normalize().toString()),
                sameEx.getMessage());

        Path dirAsLock = tempDir.resolve("dir-lock");
        Files.createDirectories(dirAsLock);
        IllegalStateException dirEx =
                assertThrows(
                        IllegalStateException.class,
                        () -> AutomationInstanceLock.acquireOrThrow(worktree, dirAsLock));
        assertTrue(
                dirEx.getMessage().contains(dirAsLock.toAbsolutePath().normalize().toString()),
                "Directory global lock error must blame globalLockPath, got: "
                        + dirEx.getMessage());
    }

    @Test
    void localLockFailureReleasesPreviouslyAcquiredGlobalLockAndLeavesOwnerUntouched(
            @TempDir Path tempDir) {
        Path worktree = tempDir.resolve("wt-local-held/run");
        Path globalLock = tempDir.resolve("shared/gpu-client.lock");
        Path ownerFile = AutomationInstanceLock.ownerMetadataPath(globalLock);

        // Hold local lock only (global = null)
        try (AutomationInstanceLock localOnly =
                AutomationInstanceLock.acquireOrThrow(worktree, null)) {
            assertNotNull(localOnly);
            // Acquiring with globalLock acquires global first, fails on local -> MUST release
            // global & skip owner write
            assertThrows(
                    IllegalStateException.class,
                    () -> AutomationInstanceLock.acquireOrThrow(worktree, globalLock));
            assertFalse(Files.exists(ownerFile), "Failed acquisition must not write owner sidecar");

            // Another worktree MUST be able to acquire globalLock immediately (proving globalLock
            // was released!)
            try (AutomationInstanceLock other =
                    AutomationInstanceLock.acquireOrThrow(
                            tempDir.resolve("wt-other/run"), globalLock)) {
                assertNotNull(other);
            }
        }
    }

    @Test
    void crossProcessKernelLockBlocksParentReadsOwnerSidecarAndAutoReleasesOnForcibleKill(
            @TempDir Path tempDir) throws Exception {
        Path childWorktree = tempDir.resolve("wt-child/run");
        Path parentWorktree = tempDir.resolve("wt-parent/run");
        Path globalLock = tempDir.resolve("shared/gpu-client.lock");
        Path ownerFile = AutomationInstanceLock.ownerMetadataPath(globalLock);

        String javaBin =
                ProcessHandle.current()
                        .info()
                        .command()
                        .orElseThrow(
                                () -> new IllegalStateException("Cannot locate java executable"));
        String cp = System.getProperty("java.class.path");

        ProcessBuilder pb =
                new ProcessBuilder(
                        javaBin,
                        "-Xmx64m",
                        "-cp",
                        cp,
                        CrossProcessLockHolder.class.getName(),
                        childWorktree.toAbsolutePath().toString(),
                        globalLock.toAbsolutePath().toString());
        pb.redirectErrorStream(true);
        Process child = pb.start();
        try {
            String readyLine;
            try (BufferedReader br =
                    new BufferedReader(
                            new InputStreamReader(
                                    child.getInputStream(), StandardCharsets.UTF_8))) {
                readyLine = br.readLine();
            }
            assertNotNull(readyLine, "Child lock holder exited before printing LOCKED");
            assertTrue(readyLine.startsWith("LOCKED:"), "Unexpected child output: " + readyLine);
            String childPid = readyLine.substring("LOCKED:".length()).trim();

            // Parent MUST fail fast via real OS FileLock (not OverlappingFileLockException) and
            // read child owner sidecar
            IllegalStateException ex =
                    assertThrows(
                            IllegalStateException.class,
                            () ->
                                    AutomationInstanceLock.acquireOrThrow(
                                            parentWorktree, globalLock));
            assertTrue(ex.getMessage().contains("pid=" + childPid), ex.getMessage());
            assertTrue(
                    ex.getMessage().contains(childWorktree.toAbsolutePath().normalize().toString()),
                    ex.getMessage());

            // Hard-kill child (leaving stale .owner sidecar on disk) -> OS kernel MUST release
            // FileLock immediately
            child.destroyForcibly();
            assertTrue(
                    child.waitFor(5, TimeUnit.SECONDS),
                    "Child process did not exit after destroyForcibly()");
            assertTrue(
                    Files.isRegularFile(ownerFile),
                    "Stale owner file should remain after hard kill");

            try (AutomationInstanceLock parentLock =
                    AutomationInstanceLock.acquireOrThrow(parentWorktree, globalLock)) {
                assertNotNull(parentLock);
                String updated = Files.readString(ownerFile, StandardCharsets.UTF_8);
                assertTrue(updated.contains("pid=" + ProcessHandle.current().pid()), updated);
                assertTrue(
                        updated.contains("gameDir=" + parentWorktree.toAbsolutePath().normalize()),
                        updated);
            }
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void nullGlobalLockPathStillEnforcesPerGameDirLock(@TempDir Path tempDir) {
        Path worktreeA = tempDir.resolve("wt-a/run");
        Path worktreeB = tempDir.resolve("wt-b/run");

        try (AutomationInstanceLock lockA = AutomationInstanceLock.acquireOrThrow(worktreeA, null);
                AutomationInstanceLock lockB =
                        AutomationInstanceLock.acquireOrThrow(worktreeB, null)) {
            assertNotNull(lockA);
            assertNotNull(lockB);
            assertThrows(
                    IllegalStateException.class,
                    () -> AutomationInstanceLock.acquireOrThrow(worktreeA, null));
        }
    }
}
