package dev.voxelc.debug.fabric;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongPredicate;
import java.util.stream.Stream;

/**
 * Manages {@code <gameDir>/voxelc-automation/instance.json} lifecycle and stale-Java source mtime
 * detection so external CLI tools discover the active Web Inspector port without crosstalk.
 */
public final class InstanceDiscoveryManager implements AutoCloseable {

    /** Relative directory under {@code <gameDir>} storing automation state files. */
    public static final String AUTOMATION_DIR_NAME = "voxelc-automation";

    /** Instance discovery file name. */
    public static final String INSTANCE_FILE_NAME = "instance.json";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /**
     * Deserialized contents of {@code instance.json}.
     *
     * @param pid JVM process ID
     * @param port bound Web Inspector TCP port
     * @param startedAtEpochMs runtime startup timestamp in epoch milliseconds
     * @param javaBuildStamp build-time max Java source mtime in epoch milliseconds
     * @param automationMode whether {@code -Dvoxelc.automation=true} is active
     * @param worldName currently loaded world name (or empty string)
     */
    public record InstanceRecord(
            long pid,
            int port,
            long startedAtEpochMs,
            long javaBuildStamp,
            boolean automationMode,
            String worldName) {
        /** Normalizes {@code worldName}. */
        public InstanceRecord {
            worldName = Objects.requireNonNullElse(worldName, "");
        }
    }

    private final Path gameDir;
    private final long pid;
    private final long startedAtEpochMs;
    private final long javaBuildStamp;
    private final boolean automationMode;

    private int boundPort = -1;
    private String worldName = "";
    private Thread shutdownHook;

    /**
     * Creates an instance discovery manager for {@code gameDir}.
     *
     * @param gameDir Minecraft game directory (nullable in pure unit tests)
     * @param pid current JVM PID
     * @param startedAtEpochMs startup epoch millis
     * @param javaBuildStamp Java build stamp epoch millis
     * @param automationMode automation flag
     */
    public InstanceDiscoveryManager(
            Path gameDir,
            long pid,
            long startedAtEpochMs,
            long javaBuildStamp,
            boolean automationMode) {
        this.gameDir = gameDir;
        this.pid = pid;
        this.startedAtEpochMs = startedAtEpochMs;
        this.javaBuildStamp = javaBuildStamp;
        this.automationMode = automationMode;
    }

    /**
     * Resolves {@code <gameDir>/voxelc-automation/instance.json}.
     *
     * @param gameDir Minecraft game directory
     * @return path to {@code instance.json}
     */
    public static Path instanceFilePath(Path gameDir) {
        return Objects.requireNonNull(gameDir, "gameDir")
                .resolve(AUTOMATION_DIR_NAME)
                .resolve(INSTANCE_FILE_NAME);
    }

    /**
     * Updates the bound Web Inspector TCP port and writes (or deletes when {@code <= 0}) {@code
     * instance.json}.
     *
     * @param port bound TCP port, or {@code -1} when unbound
     */
    public synchronized void publishBoundPort(int port) {
        this.boundPort = port > 0 ? port : -1;
        if (this.boundPort > 0) {
            ensureShutdownHookRegistered();
            writeInstanceFile();
        } else {
            deleteInstanceFile();
        }
    }

    /**
     * Updates the active world name and refreshes {@code instance.json} if a port is currently
     * bound.
     *
     * @param newWorldName active world folder/level name (nullable)
     */
    public synchronized void updateWorldName(String newWorldName) {
        String normalized = Objects.requireNonNullElse(newWorldName, "");
        if (normalized.equals(this.worldName)) {
            return;
        }
        this.worldName = normalized;
        if (this.boundPort > 0) {
            writeInstanceFile();
        }
    }

    /**
     * @return currently recorded bound port, or {@code -1}.
     */
    public synchronized int boundPort() {
        return boundPort;
    }

    /**
     * @return JVM startup epoch timestamp in milliseconds.
     */
    public long startedAtEpochMs() {
        return startedAtEpochMs;
    }

    /**
     * Marks that graceful shutdown was requested while deliberately keeping {@code instance.json}
     * on disk until actual JVM exit ({@link #close()} or shutdown hook) so external CLI callers can
     * verify PID + {@code startInstant} termination without race conditions.
     */
    public synchronized void markShuttingDown() {
        // Intentionally preserve instance.json until JVM shutdown hook / close() executes.
    }

    /**
     * @return currently recorded world name.
     */
    public synchronized String worldName() {
        return worldName;
    }

    /**
     * Reads {@code instance.json} if present and verifies {@code isPidAlive}; automatically deletes
     * stale files left behind by crashed processes.
     *
     * @param gameDir Minecraft game directory
     * @param isPidAlive predicate testing whether a PID is currently running
     * @return live {@link InstanceRecord}, or {@link Optional#empty()}
     */
    public static Optional<InstanceRecord> readLiveInstance(
            Path gameDir, LongPredicate isPidAlive) {
        Objects.requireNonNull(gameDir, "gameDir");
        Objects.requireNonNull(isPidAlive, "isPidAlive");
        Path file = instanceFilePath(gameDir);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            JsonObject obj =
                    JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8))
                            .getAsJsonObject();
            long pid = obj.has("pid") ? obj.get("pid").getAsLong() : -1L;
            int port = obj.has("port") ? obj.get("port").getAsInt() : -1;
            if (pid <= 0L || port <= 0 || !isPidAlive.test(pid)) {
                Files.deleteIfExists(file);
                return Optional.empty();
            }
            long startedAt =
                    obj.has("startedAtEpochMs") ? obj.get("startedAtEpochMs").getAsLong() : 0L;
            long buildStamp =
                    obj.has("javaBuildStamp") ? obj.get("javaBuildStamp").getAsLong() : 0L;
            boolean autoMode =
                    obj.has("automationMode") && obj.get("automationMode").getAsBoolean();
            String world =
                    obj.has("worldName") && !obj.get("worldName").isJsonNull()
                            ? obj.get("worldName").getAsString()
                            : "";
            return Optional.of(
                    new InstanceRecord(pid, port, startedAt, buildStamp, autoMode, world));
        } catch (IOException | RuntimeException _) {
            return Optional.empty();
        }
    }

    /**
     * Checks whether any {@code .java} source file under {@code sourceRoots} was modified after
     * {@code javaBuildStamp}.
     *
     * @param sourceRoots source directories to scan
     * @param javaBuildStamp recorded build stamp in epoch millis ({@code <= 0} disables check)
     * @return {@code true} if at least one {@code .java} source is newer than {@code
     *     javaBuildStamp}
     */
    public static boolean isJavaRuntimeStale(List<Path> sourceRoots, long javaBuildStamp) {
        if (javaBuildStamp <= 0L || sourceRoots == null || sourceRoots.isEmpty()) {
            return false;
        }
        for (Path root : sourceRoots) {
            if (root == null || !Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                boolean newer =
                        walk.filter(Files::isRegularFile)
                                .filter(p -> p.getFileName().toString().endsWith(".java"))
                                .filter(p -> !isTestSourcePath(root, p))
                                .anyMatch(p -> {
                                    try {
                                        return Files.getLastModifiedTime(p).toMillis()
                                                > javaBuildStamp;
                                    } catch (IOException _) {
                                        return false;
                                    }
                                });
                if (newer) {
                    return true;
                }
            } catch (IOException _) {
                // Ignore unreadable root
            }
        }
        return false;
    }

    private static boolean isTestSourcePath(Path root, Path file) {
        Path rel = root.relativize(file);
        for (Path part : rel) {
            String name = part.toString();
            if ("test".equalsIgnoreCase(name) || "testFixtures".equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public synchronized void close() {
        boundPort = -1;
        removeShutdownHookIfRegistered();
        deleteInstanceFile();
    }

    private void ensureShutdownHookRegistered() {
        if (gameDir == null || shutdownHook != null) {
            return;
        }
        Thread hook =
                Thread.ofPlatform()
                        .daemon(true)
                        .name("voxelc-instance-json-cleanup")
                        .unstarted(this::deleteInstanceFile);
        try {
            Runtime.getRuntime().addShutdownHook(hook);
            this.shutdownHook = hook;
        } catch (IllegalStateException _) {
            // JVM already shutting down
        }
    }

    private void removeShutdownHookIfRegistered() {
        Thread hook = this.shutdownHook;
        this.shutdownHook = null;
        if (hook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException _) {
                // JVM already shutting down
            }
        }
    }

    private void writeInstanceFile() {
        if (gameDir == null) {
            return;
        }
        Path file = instanceFilePath(gameDir);
        try {
            Files.createDirectories(file.getParent());
            JsonObject json = new JsonObject();
            json.addProperty("pid", pid);
            json.addProperty("port", boundPort);
            json.addProperty("startedAtEpochMs", startedAtEpochMs);
            json.addProperty("javaBuildStamp", javaBuildStamp);
            json.addProperty("automationMode", automationMode);
            json.addProperty("worldName", worldName);
            Path tmp = file.resolveSibling(INSTANCE_FILE_NAME + ".tmp");
            Files.writeString(tmp, GSON.toJson(json), StandardCharsets.UTF_8);
            try {
                Files.move(
                        tmp,
                        file,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException _) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException _) {
            // Non-fatal in read-only environments
        }
    }

    private void deleteInstanceFile() {
        if (gameDir == null) {
            return;
        }
        try {
            Files.deleteIfExists(instanceFilePath(gameDir));
        } catch (IOException _) {
            // Ignore cleanup failure
        }
    }
}
