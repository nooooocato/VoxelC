package dev.voxelc.adapter.automation;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.Optional;

/**
 * OS-kernel-enforced single-instance exclusive lock ({@code <gameDir>/voxelc-automation/automation.lock})
 * preventing multiple {@code -Dvoxelc.automation=true} clients from running concurrently and
 * exhausting system RAM/VRAM.
 *
 * <p>Because {@link FileLock} is held by the OS kernel, hard-killing a process (e.g. {@code Ctrl+C}
 * or crash) releases the lock immediately without stale-lock deadlocks.
 */
public final class AutomationInstanceLock implements AutoCloseable {

    /** Exclusive lock file name under {@code <gameDir>/voxelc-automation/}. */
    public static final String LOCK_FILE_NAME = "automation.lock";

    private final FileChannel channel;
    private final FileLock lock;
    private boolean closed;

    private AutomationInstanceLock(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    /**
     * Resolves {@code <gameDir>/voxelc-automation/automation.lock}.
     *
     * @param gameDir Minecraft game directory
     * @return lock file path
     */
    public static Path lockFilePath(Path gameDir) {
        return Objects.requireNonNull(gameDir, "gameDir")
                .resolve(InstanceDiscoveryManager.AUTOMATION_DIR_NAME)
                .resolve(LOCK_FILE_NAME);
    }

    /**
     * Attempts to acquire the exclusive automation instance lock under {@code gameDir}. Fails fast
     * with an actionable diagnostic message if another live automation client already holds it.
     *
     * @param gameDir Minecraft game directory
     * @return acquired exclusive lock handle
     * @throws IllegalStateException if another automation instance is already running
     */
    public static AutomationInstanceLock acquireOrThrow(Path gameDir) {
        Path lockPath = lockFilePath(gameDir);
        FileChannel ch = null;
        try {
            Files.createDirectories(lockPath.getParent());
            ch = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock acquired;
            try {
                acquired = ch.tryLock();
            } catch (OverlappingFileLockException _) {
                acquired = null;
            }
            if (acquired == null) {
                closeQuietly(ch);
                throw new IllegalStateException(formatDuplicateMessage(gameDir, lockPath));
            }
            // Purge any stale instance.json left behind by a previously hard-killed process.
            InstanceDiscoveryManager.readLiveInstance(
                    gameDir,
                    pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
            return new AutomationInstanceLock(ch, acquired);
        } catch (IOException e) {
            closeQuietly(ch);
            throw new IllegalStateException("Failed to acquire automation single-instance lock: " + lockPath, e);
        }
    }

    private static String formatDuplicateMessage(Path gameDir, Path lockPath) {
        Optional<InstanceDiscoveryManager.InstanceRecord> existing = InstanceDiscoveryManager.readLiveInstance(
                gameDir,
                pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        if (existing.isPresent()) {
            InstanceDiscoveryManager.InstanceRecord rec = existing.get();
            return "Another VoxelC automation instance is already running (pid=" + rec.pid()
                    + ", port=" + rec.port() + ", world=" + rec.worldName()
                    + "). Shut it down first via POST http://127.0.0.1:" + rec.port()
                    + "/api/automation/shutdown or close its window before starting a new instance.";
        }
        return "Another VoxelC automation instance already holds " + lockPath
                + ". Shut down the existing automation client before starting a new one.";
    }

    private static void closeQuietly(FileChannel ch) {
        if (ch != null) {
            try {
                ch.close();
            } catch (IOException _) {
                // Ignore close failure
            }
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (lock.isValid()) {
                lock.release();
            }
        } catch (IOException _) {
            // Ignore release error
        }
        closeQuietly(channel);
    }
}
