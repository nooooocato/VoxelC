package dev.voxelc.debug.fabric;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;

/**
 * OS-kernel-enforced single-instance exclusive lock ({@code <gameDir>/voxelc-automation/automation.lock}
 * plus host-wide {@code ~/.voxelc/gpu-client.lock}) preventing multiple {@code -Dvoxelc.automation=true}
 * clients—even across separate git worktrees—from running concurrently and exhausting system RAM/VRAM.
 *
 * <p>Because {@link FileLock} is held by the OS kernel, hard-killing a process (e.g. {@code Ctrl+C}
 * or crash) releases both locks immediately without stale-lock deadlocks.
 */
public final class AutomationInstanceLock implements AutoCloseable {

    /** Exclusive lock file name under {@code <gameDir>/voxelc-automation/}. */
    public static final String LOCK_FILE_NAME = "automation.lock";
    /** JVM system property overriding the host-wide GPU lock file path ({@code "none"} disables in tests). */
    public static final String PROP_GLOBAL_LOCK_FILE = "voxelc.automation.globalLockFile";
    /** Default host-wide GPU lock file name under {@code ~/.voxelc/}. */
    public static final String GLOBAL_LOCK_FILE_NAME = "gpu-client.lock";
    /** Diagnostic metadata sidecar storing active owner PID and {@code gameDir}. */
    public static final String GLOBAL_OWNER_FILE_NAME = "gpu-client.owner";

    private final FileChannel channel;
    private final FileLock lock;
    private final FileChannel globalChannel;
    private final FileLock globalLock;
    private final Path globalOwnerPath;
    private boolean closed;

    private AutomationInstanceLock(
            FileChannel channel,
            FileLock lock,
            FileChannel globalChannel,
            FileLock globalLock,
            Path globalOwnerPath) {
        this.channel = channel;
        this.lock = lock;
        this.globalChannel = globalChannel;
        this.globalLock = globalLock;
        this.globalOwnerPath = globalOwnerPath;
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
     * Resolves the host-wide cross-worktree GPU lock path from {@code props} (or {@code null} when
     * explicitly disabled via {@code -Dvoxelc.automation.globalLockFile=none}).
     */
    public static Path resolveGlobalLockPath(Properties props) {
        Objects.requireNonNull(props, "props");
        String override = props.getProperty(PROP_GLOBAL_LOCK_FILE, "").trim();
        if ("none".equalsIgnoreCase(override) || "off".equalsIgnoreCase(override)) {
            return null;
        }
        if (!override.isEmpty()) {
            return Path.of(override).toAbsolutePath().normalize();
        }
        String home = props.getProperty("user.home", "").trim();
        if (home.isEmpty()) {
            return null;
        }
        return Path.of(home, ".voxelc", GLOBAL_LOCK_FILE_NAME).toAbsolutePath().normalize();
    }

    /** Resolves the owner metadata sidecar path corresponding to {@code globalLockPath}. */
    public static Path ownerMetadataPath(Path globalLockPath) {
        Objects.requireNonNull(globalLockPath, "globalLockPath");
        Path parent = globalLockPath.getParent();
        return parent != null ? parent.resolve(GLOBAL_OWNER_FILE_NAME) : Path.of(GLOBAL_OWNER_FILE_NAME);
    }

    /**
     * Attempts to acquire both the per-{@code gameDir} and host-wide cross-worktree GPU locks.
     * Fails fast with an actionable diagnostic message if another live automation client holds either.
     */
    public static AutomationInstanceLock acquireOrThrow(Path gameDir) {
        return acquireOrThrow(gameDir, resolveGlobalLockPath(System.getProperties()));
    }

    /**
     * Attempts to acquire the per-{@code gameDir} lock plus an optional host-wide {@code globalLockPath}
     * (pass {@code null} to opt out of host-wide locking).
     */
    public static AutomationInstanceLock acquireOrThrow(Path gameDir, Path globalLockPath) {
        Path normalizedGameDir = Objects.requireNonNull(gameDir, "gameDir").toAbsolutePath().normalize();
        Path localLockPath = lockFilePath(normalizedGameDir);
        FileChannel localCh = null;
        FileLock localLock = null;
        FileChannel globalCh = null;
        FileLock globalLock = null;
        try {
            if (globalLockPath != null) {
                Path normalizedGlobal = globalLockPath.toAbsolutePath().normalize();
                if (normalizedGlobal.getParent() != null) {
                    Files.createDirectories(normalizedGlobal.getParent());
                }
                globalCh = FileChannel.open(normalizedGlobal, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                globalLock = tryLockQuietly(globalCh);
                if (globalLock == null) {
                    closeQuietly(globalCh);
                    globalCh = null;
                    throw new IllegalStateException(formatCrossWorktreeMessage(normalizedGlobal));
                }
            }

            Files.createDirectories(localLockPath.getParent());
            localCh = FileChannel.open(localLockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            localLock = tryLockQuietly(localCh);
            if (localLock == null) {
                releaseAndClose(localLock, localCh);
                releaseAndClose(globalLock, globalCh);
                throw new IllegalStateException(formatDuplicateMessage(normalizedGameDir, localLockPath));
            }

            // Purge any stale instance.json left behind by a previously hard-killed process.
            InstanceDiscoveryManager.readLiveInstance(
                    normalizedGameDir,
                    pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));

            Path ownerPath = null;
            if (globalLockPath != null) {
                ownerPath = ownerMetadataPath(globalLockPath.toAbsolutePath().normalize());
                writeOwnerMetadataQuietly(ownerPath, normalizedGameDir);
            }
            return new AutomationInstanceLock(localCh, localLock, globalCh, globalLock, ownerPath);
        } catch (IOException e) {
            releaseAndClose(localLock, localCh);
            releaseAndClose(globalLock, globalCh);
            throw new IllegalStateException("Failed to acquire automation single-instance lock: " + localLockPath, e);
        }
    }

    private static FileLock tryLockQuietly(FileChannel ch) throws IOException {
        try {
            return ch.tryLock();
        } catch (OverlappingFileLockException _) {
            return null;
        }
    }

    private static void writeOwnerMetadataQuietly(Path ownerPath, Path gameDir) {
        try {
            String meta = "pid=" + ProcessHandle.current().pid()
                    + "\ngameDir=" + gameDir
                    + "\nstartedAtEpochMs=" + System.currentTimeMillis() + "\n";
            Files.writeString(ownerPath, meta, StandardCharsets.UTF_8);
        } catch (IOException _) {
            // Diagnostic sidecar is best-effort; kernel FileLock is the sole authority
        }
    }

    private static String formatCrossWorktreeMessage(Path globalLockPath) {
        Path ownerPath = ownerMetadataPath(globalLockPath);
        String ownerSummary = "";
        if (Files.isRegularFile(ownerPath)) {
            try {
                String raw = Files.readString(ownerPath, StandardCharsets.UTF_8).trim();
                if (!raw.isEmpty()) {
                    ownerSummary = " (" + raw.replace("\r", "").replace('\n', ' ') + ")";
                }
            } catch (IOException _) {
                // Ignore unreadable diagnostic sidecar
            }
        }
        return "Another VoxelC GPU automation client already holds host lock " + globalLockPath + ownerSummary
                + ". Only one live GPU client may run at a time across worktrees; keep running headless L0-L2 tests "
                + "or shut down the active client before launching another.";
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

    private static void releaseAndClose(FileLock fl, FileChannel ch) {
        if (fl != null) {
            try {
                if (fl.isValid()) {
                    fl.release();
                }
            } catch (IOException _) {
                // Ignore release error
            }
        }
        closeQuietly(ch);
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        releaseAndClose(lock, channel);
        if (globalOwnerPath != null) {
            try {
                Files.deleteIfExists(globalOwnerPath);
            } catch (IOException _) {
                // Ignore best-effort cleanup failure
            }
        }
        releaseAndClose(globalLock, globalChannel);
    }
}
