package dev.voxelc.debug.fabric;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;

/**
 * OS-kernel-enforced single-instance exclusive lock ({@code
 * <gameDir>/voxelc-automation/automation.lock} plus host-wide {@code ~/.voxelc/gpu-client.lock})
 * preventing multiple {@code -Dvoxelc.automation=true} clients—even across separate git
 * worktrees—from running concurrently and exhausting system RAM/VRAM.
 *
 * <p>Because {@link FileLock} is held by the OS kernel, hard-killing a process (e.g. {@code Ctrl+C}
 * or crash) releases both locks immediately without stale-lock deadlocks.
 */
public final class AutomationInstanceLock implements AutoCloseable {

    /** Exclusive lock file name under {@code <gameDir>/voxelc-automation/}. */
    public static final String LOCK_FILE_NAME = "automation.lock";

    /**
     * JVM system property overriding the host-wide GPU lock file path ({@code "none"} disables in
     * tests).
     */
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
            try {
                return Path.of(override).toAbsolutePath().normalize();
            } catch (InvalidPathException ex) {
                throw new IllegalArgumentException(
                        "Invalid " + PROP_GLOBAL_LOCK_FILE + " path: " + override, ex);
            }
        }
        String home = props.getProperty("user.home", "").trim();
        if (home.isEmpty()) {
            return null;
        }
        return Path.of(home, ".voxelc", GLOBAL_LOCK_FILE_NAME).toAbsolutePath().normalize();
    }

    /** Resolves the owner metadata sidecar path derived from {@code globalLockPath}'s filename. */
    public static Path ownerMetadataPath(Path globalLockPath) {
        Objects.requireNonNull(globalLockPath, "globalLockPath");
        Path fileNamePath = globalLockPath.getFileName();
        String fileName = fileNamePath != null ? fileNamePath.toString() : GLOBAL_LOCK_FILE_NAME;
        String ownerName =
                fileName.toLowerCase(Locale.ROOT).endsWith(".lock")
                        ? fileName.substring(0, fileName.length() - ".lock".length()) + ".owner"
                        : fileName + ".owner";
        Path parent = globalLockPath.getParent();
        return parent != null ? parent.resolve(ownerName) : Path.of(ownerName);
    }

    /**
     * Attempts to acquire both the per-{@code gameDir} and host-wide cross-worktree GPU locks.
     * Fails fast with an actionable diagnostic message if another live automation client holds
     * either.
     */
    public static AutomationInstanceLock acquireOrThrow(Path gameDir) {
        return acquireOrThrow(gameDir, resolveGlobalLockPath(System.getProperties()));
    }

    /**
     * Attempts to acquire the per-{@code gameDir} lock plus an optional host-wide {@code
     * globalLockPath} (pass {@code null} to opt out of host-wide locking).
     */
    public static AutomationInstanceLock acquireOrThrow(Path gameDir, Path globalLockPath) {
        Path normalizedGameDir =
                Objects.requireNonNull(gameDir, "gameDir").toAbsolutePath().normalize();
        Path localLockPath = lockFilePath(normalizedGameDir).toAbsolutePath().normalize();
        Path normalizedGlobal =
                globalLockPath != null ? globalLockPath.toAbsolutePath().normalize() : null;
        if (normalizedGlobal != null && isSameLockPath(normalizedGlobal, localLockPath)) {
            throw new IllegalArgumentException(
                    "Global GPU lock path must not equal local gameDir lock path: "
                            + localLockPath);
        }

        FileChannel localCh = null;
        FileLock localLock = null;
        FileChannel globalCh = null;
        FileLock globalLock = null;
        Path activePath = normalizedGlobal != null ? normalizedGlobal : localLockPath;
        boolean acquired = false;
        try {
            if (normalizedGlobal != null) {
                activePath = normalizedGlobal;
                if (Files.isDirectory(normalizedGlobal)) {
                    throw new IllegalStateException(
                            "Global GPU lock path is a directory, not a file: " + normalizedGlobal);
                }
                if (normalizedGlobal.getParent() != null) {
                    Files.createDirectories(normalizedGlobal.getParent());
                }
                globalCh =
                        FileChannel.open(
                                normalizedGlobal,
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE);
                globalLock = tryLockQuietly(globalCh);
                if (globalLock == null) {
                    throw new IllegalStateException(formatCrossWorktreeMessage(normalizedGlobal));
                }
            }

            activePath = localLockPath;
            if (Files.isDirectory(localLockPath)) {
                throw new IllegalStateException(
                        "Local automation lock path is a directory, not a file: " + localLockPath);
            }
            Files.createDirectories(localLockPath.getParent());
            localCh =
                    FileChannel.open(
                            localLockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            localLock = tryLockQuietly(localCh);
            if (localLock == null) {
                throw new IllegalStateException(
                        formatDuplicateMessage(normalizedGameDir, localLockPath));
            }

            // Purge any stale instance.json left behind by a previously hard-killed process.
            InstanceDiscoveryManager.readLiveInstance(
                    normalizedGameDir,
                    pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));

            Path ownerPath = null;
            if (normalizedGlobal != null) {
                ownerPath = ownerMetadataPath(normalizedGlobal);
                writeOwnerMetadataQuietly(ownerPath, normalizedGameDir);
            }
            acquired = true;
            return new AutomationInstanceLock(localCh, localLock, globalCh, globalLock, ownerPath);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Failed to acquire automation single-instance lock: " + activePath, e);
        } finally {
            if (!acquired) {
                releaseAndClose(localLock, localCh);
                releaseAndClose(globalLock, globalCh);
            }
        }
    }

    private static boolean isSameLockPath(Path a, Path b) {
        if (a.equals(b)) {
            return true;
        }
        try {
            if (Files.exists(a) && Files.exists(b) && Files.isSameFile(a, b)) {
                return true;
            }
        } catch (IOException _) {
            // Fall through to case-insensitive Windows check
        }
        boolean isWindows =
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return isWindows && a.toString().equalsIgnoreCase(b.toString());
    }

    private static FileLock tryLockQuietly(FileChannel ch) throws IOException {
        try {
            return ch.tryLock();
        } catch (OverlappingFileLockException _) {
            return null;
        }
    }

    private static void writeOwnerMetadataQuietly(Path ownerPath, Path gameDir) {
        Path tmpPath =
                ownerPath.resolveSibling(
                        ownerPath.getFileName() + ".tmp." + ProcessHandle.current().pid());
        try {
            String meta =
                    "pid="
                            + ProcessHandle.current().pid()
                            + "\ngameDir="
                            + gameDir
                            + "\nstartedAtEpochMs="
                            + System.currentTimeMillis()
                            + "\n";
            Files.writeString(tmpPath, meta, StandardCharsets.UTF_8);
            try {
                Files.move(
                        tmpPath,
                        ownerPath,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException _) {
                Files.move(tmpPath, ownerPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException _) {
            try {
                Files.deleteIfExists(tmpPath);
            } catch (IOException _) {
                // Ignore temp cleanup error
            }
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
        return "Another VoxelC GPU automation client already holds host lock "
                + globalLockPath
                + ownerSummary
                + ". Only one live GPU client may run at a time across worktrees; keep running headless L0-L2 tests "
                + "or shut down the active client before launching another.";
    }

    private static String formatDuplicateMessage(Path gameDir, Path lockPath) {
        Optional<InstanceDiscoveryManager.InstanceRecord> existing =
                InstanceDiscoveryManager.readLiveInstance(
                        gameDir,
                        pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        if (existing.isPresent()) {
            InstanceDiscoveryManager.InstanceRecord rec = existing.get();
            return "Another VoxelC automation instance is already running (pid="
                    + rec.pid()
                    + ", port="
                    + rec.port()
                    + ", world="
                    + rec.worldName()
                    + "). Shut it down first via POST http://127.0.0.1:"
                    + rec.port()
                    + "/api/automation/shutdown or close its window before starting a new instance.";
        }
        return "Another VoxelC automation instance already holds "
                + lockPath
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
