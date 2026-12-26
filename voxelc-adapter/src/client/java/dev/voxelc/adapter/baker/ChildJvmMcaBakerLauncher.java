package dev.voxelc.adapter.baker;

import dev.voxelc.adapter.storage.Lz4BlockCompressor;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.baker.HeadlessMcaBakerMain;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Orchestrates the isolated headless pure-JDK child-JVM {@code .mca} pre-baker with automatic
 * 1-thread pause-only in-process fallback when subprocess execution is blocked by OS/launcher
 * policy (Track {@code U3} {@code FR-5}).
 */
public final class ChildJvmMcaBakerLauncher implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");
    private static final Pattern JSON_STR =
            Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern JSON_INT = Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(-?\\d+)");

    /** Active execution mode for the current or most recent pre-bake session. */
    public enum WorkerMode {
        IDLE,
        CHILD_JVM,
        FALLBACK_PAUSE_ONLY
    }

    /** Launch request describing target world regions, cache paths, and concurrency bounds. */
    public record LaunchRequest(
            Path gameDir,
            Path regionDir,
            Path dictionaryFile,
            Path inboxDir,
            Path workStateDir,
            int threads,
            int centerChunkX,
            int centerChunkZ,
            int maxRadiusChunks,
            int serverRenderDistanceChunks,
            boolean hasSkyLight,
            long expectedModsetHash,
            boolean forceFallbackPauseOnly) {
        public LaunchRequest {
            Objects.requireNonNull(gameDir, "gameDir");
            Objects.requireNonNull(regionDir, "regionDir");
            Objects.requireNonNull(dictionaryFile, "dictionaryFile");
            Objects.requireNonNull(inboxDir, "inboxDir");
            Objects.requireNonNull(workStateDir, "workStateDir");
            threads = Math.clamp(threads, 1, HeadlessMcaBakerMain.MAX_THREADS);
            maxRadiusChunks =
                    Math.clamp(maxRadiusChunks, 16, VclodV5Codec.MAX_PYRAMID_DISK_RADIUS_CHUNKS);
        }

        /**
         * Active open-region skip radius ({@code serverRd + 4}, or {@code -1} when
         * offline/world-select).
         */
        public int activeSkipRadiusChunks() {
            return serverRenderDistanceChunks > 0 ? (serverRenderDistanceChunks + 4) : -1;
        }
    }

    /** Immutable UI-friendly status snapshot. */
    public record LauncherStatus(
            WorkerMode mode,
            String state,
            boolean running,
            int totalRegions,
            int completedRegions,
            int skippedActiveRegions,
            int skippedResumedRegions,
            int decodedChunks,
            int skippedLegacyChunks,
            int skippedCorruptChunks,
            int writtenInboxFiles,
            String lastError) {
        public static final LauncherStatus IDLE =
                new LauncherStatus(WorkerMode.IDLE, "IDLE", false, 0, 0, 0, 0, 0, 0, 0, 0, "");

        public float progressFraction() {
            return totalRegions > 0
                    ? Math.clamp((float) completedRegions / (float) totalRegions, 0.0f, 1.0f)
                    : 0.0f;
        }
    }

    private final Object lock = new Object();
    private volatile WorkerMode mode = WorkerMode.IDLE;
    private volatile Process activeProcess;
    private volatile Thread fallbackThread;
    private volatile Path activeWorkStateDir;
    private volatile Path activeProgressFile;
    private volatile Path activeCancelFile;
    private final AtomicBoolean fallbackCancelled = new AtomicBoolean(false);
    private final AtomicReference<HeadlessMcaBakerMain.BakeProgressSnapshot> fallbackSnapshot =
            new AtomicReference<>();
    private volatile String lastError = "";
    private volatile int configuredThreads = HeadlessMcaBakerMain.DEFAULT_THREADS;

    public int configuredThreads() {
        return configuredThreads;
    }

    public void setConfiguredThreads(int threads) {
        this.configuredThreads = Math.clamp(threads, 1, HeadlessMcaBakerMain.MAX_THREADS);
    }

    private void reapFinishedProcessIfNeeded() {
        Process p = this.activeProcess;
        if (p != null && !p.isAlive()) {
            this.activeProcess = null;
        }
        Thread ft = this.fallbackThread;
        if (ft != null && !ft.isAlive()) {
            this.fallbackThread = null;
        }
    }

    public boolean isRunning() {
        reapFinishedProcessIfNeeded();
        Process p = this.activeProcess;
        if (p != null && p.isAlive()) {
            return true;
        }
        Thread ft = this.fallbackThread;
        return ft != null && ft.isAlive();
    }

    /**
     * Returns {@code true} if a pre-bake is currently running for a different world's work
     * directory.
     */
    public boolean isAnotherWorldRunning(Path targetWorkStateDir) {
        if (!isRunning()) {
            return false;
        }
        Path activeDir = this.activeWorkStateDir;
        if (targetWorkStateDir == null || activeDir == null) {
            return false;
        }
        return !targetWorkStateDir.toAbsolutePath().normalize().equals(activeDir);
    }

    /**
     * Launches (or resumes) the isolated child-JVM {@code .mca} baker, automatically falling back
     * to a 1-thread {@link Thread#MIN_PRIORITY} pause-only worker if subprocess execution fails.
     */
    public LauncherStatus startOrResume(LaunchRequest req, BooleanSupplier gamePausedSupplier) {
        Objects.requireNonNull(req, "req");
        synchronized (lock) {
            if (isRunning()) {
                return pollStatus();
            }
            this.lastError = "";
            try {
                Files.createDirectories(req.inboxDir());
                Files.createDirectories(req.workStateDir());
            } catch (IOException ex) {
                this.lastError = "Failed to prepare baker directories: " + ex.getMessage();
                return pollStatus();
            }
            Path progressFile = req.workStateDir().resolve("progress.json");
            Path checkpointFile = req.workStateDir().resolve("checkpoint.txt");
            Path cancelFile = req.workStateDir().resolve("cancel.flag");
            try {
                Files.deleteIfExists(cancelFile);
            } catch (IOException _) {
                // Ignore stale cancel cleanup failure.
            }
            this.activeWorkStateDir = req.workStateDir().toAbsolutePath().normalize();
            this.activeProgressFile = progressFile;
            this.activeCancelFile = cancelFile;

            if (!req.forceFallbackPauseOnly()) {
                try {
                    Process proc = spawnChildJvm(req, progressFile, checkpointFile, cancelFile);
                    this.activeProcess = proc;
                    this.mode = WorkerMode.CHILD_JVM;
                    LOGGER.info(
                            "VoxelC launched isolated child-JVM .mca baker (pid={}, threads={}, activeSkip={}).",
                            proc.pid(),
                            req.threads(),
                            req.activeSkipRadiusChunks());
                    return pollStatus();
                } catch (SecurityException | IOException ex) {
                    LOGGER.warn(
                            "VoxelC child-JVM launch restricted ({}); falling back to 1-thread pause-only baker.",
                            ex.getMessage());
                    this.lastError = "Subprocess blocked -> 1-thread pause-only fallback";
                }
            }
            startFallbackPauseOnlyWorker(
                    req, progressFile, checkpointFile, cancelFile, gamePausedSupplier);
            return pollStatus();
        }
    }

    /** Requests clean cancellation of any running child-JVM or pause-fallback baker job. */
    public void cancel() {
        synchronized (lock) {
            fallbackCancelled.set(true);
            Path cf = this.activeCancelFile;
            if (cf != null) {
                try {
                    Files.writeString(cf, "cancel\n", StandardCharsets.UTF_8);
                } catch (IOException _) {
                    // Best-effort cancel flag.
                }
            }
            Process p = this.activeProcess;
            if (p != null && p.isAlive()) {
                try {
                    // Allow bounded graceful exit after writing cancel.flag so child flushes
                    // CANCELLED state cleanly.
                    if (!p.waitFor(400L, TimeUnit.MILLISECONDS)) {
                        p.destroy();
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    p.destroy();
                }
            }
            Thread ft = this.fallbackThread;
            if (ft != null && ft.isAlive()) {
                ft.interrupt();
            }
        }
    }

    /**
     * Polls live or persisted progress strictly scoped to {@code targetWorkStateDir}, preventing
     * one world's progress bar or error state from leaking onto another world's pre-bake screen.
     */
    public LauncherStatus pollStatusForWorkDir(Path targetWorkStateDir) {
        reapFinishedProcessIfNeeded();
        if (targetWorkStateDir == null) {
            return LauncherStatus.IDLE;
        }
        Path normTarget = targetWorkStateDir.toAbsolutePath().normalize();
        if (normTarget.equals(this.activeWorkStateDir)) {
            return pollStatus();
        }
        Path worldProgressFile = normTarget.resolve("progress.json");
        if (!Files.isRegularFile(worldProgressFile)) {
            return LauncherStatus.IDLE;
        }
        HeadlessMcaBakerMain.BakeProgressSnapshot snap = readProgressJson(worldProgressFile);
        if (snap == null) {
            return LauncherStatus.IDLE;
        }
        return new LauncherStatus(
                WorkerMode.IDLE,
                snap.state(),
                false,
                snap.totalRegions(),
                snap.completedRegions(),
                snap.skippedActiveRegions(),
                snap.skippedResumedRegions(),
                snap.decodedChunks(),
                snap.skippedLegacyChunks(),
                snap.skippedCorruptChunks(),
                snap.writtenInboxFiles(),
                "");
    }

    /**
     * Polls live progress from the child JVM's atomic {@code progress.json} or fallback snapshot.
     */
    public LauncherStatus pollStatus() {
        boolean running = isRunning();
        WorkerMode curMode = this.mode;
        HeadlessMcaBakerMain.BakeProgressSnapshot snap = null;
        if (curMode == WorkerMode.FALLBACK_PAUSE_ONLY) {
            snap = fallbackSnapshot.get();
        }
        if (snap == null && activeProgressFile != null && Files.isRegularFile(activeProgressFile)) {
            snap = readProgressJson(activeProgressFile);
        }
        if (snap == null) {
            return new LauncherStatus(
                    curMode,
                    running ? "STARTING" : (lastError.isEmpty() ? "IDLE" : "FAILED"),
                    running,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    lastError);
        }
        String state = running ? "RUNNING" : snap.state();
        return new LauncherStatus(
                curMode,
                state,
                running,
                snap.totalRegions(),
                snap.completedRegions(),
                snap.skippedActiveRegions(),
                snap.skippedResumedRegions(),
                snap.decodedChunks(),
                snap.skippedLegacyChunks(),
                snap.skippedCorruptChunks(),
                snap.writtenInboxFiles(),
                lastError);
    }

    /**
     * Resolves an offline world's center chunk {@code [cx, cz]} from {@code level.dat} ({@code
     * Data.Player.Pos}, {@code Data.spawn.pos}, or {@code Data.SpawnX/SpawnZ}), falling back
     * cleanly to {@code [0, 0]} when unavailable or unreadable.
     */
    public static int[] resolveOfflineWorldCenterChunk(Path worldRoot) {
        if (worldRoot == null) {
            return new int[] {0, 0};
        }
        Path levelDat = worldRoot.resolve("level.dat");
        if (!Files.isRegularFile(levelDat)) {
            return new int[] {0, 0};
        }
        try (var gz = new GZIPInputStream(Files.newInputStream(levelDat));
                var dis = new DataInputStream(gz)) {
            int rootType = dis.readUnsignedByte();
            if (rootType != 10) {
                return new int[] {0, 0};
            }
            skipUtf(dis);
            return readLevelDatRoot(dis);
        } catch (IOException _) {
            return new int[] {0, 0};
        }
    }

    private static int[] readLevelDatRoot(DataInputStream dis) throws IOException {
        while (true) {
            int type = dis.readUnsignedByte();
            if (type == 0) {
                return new int[] {0, 0};
            }
            String name = dis.readUTF();
            if (type == 10 && "Data".equals(name)) {
                return readLevelDatDataCompound(dis);
            }
            skipNbtPayload(dis, type, 0);
        }
    }

    private static int[] readLevelDatDataCompound(DataInputStream dis) throws IOException {
        boolean hasPlayer = false;
        int playerCx = 0, playerCz = 0;
        boolean hasSpawn = false;
        int spawnX = 0, spawnZ = 0;
        while (true) {
            int type = dis.readUnsignedByte();
            if (type == 0) {
                break;
            }
            String name = dis.readUTF();
            if (type == 3 && "SpawnX".equals(name)) {
                spawnX = dis.readInt();
                hasSpawn = true;
            } else if (type == 3 && "SpawnZ".equals(name)) {
                spawnZ = dis.readInt();
                hasSpawn = true;
            } else if (type == 10 && "spawn".equals(name)) {
                int[] pos = readSpawnPosCompound(dis);
                if (pos != null) {
                    spawnX = pos[0];
                    spawnZ = pos[1];
                    hasSpawn = true;
                }
            } else if (type == 10 && "Player".equals(name)) {
                int[] pos = readPlayerPosCompound(dis);
                if (pos != null) {
                    playerCx = pos[0];
                    playerCz = pos[1];
                    hasPlayer = true;
                }
            } else {
                skipNbtPayload(dis, type, 0);
            }
        }
        if (hasPlayer) {
            return new int[] {playerCx, playerCz};
        }
        return hasSpawn
                ? new int[] {Math.floorDiv(spawnX, 16), Math.floorDiv(spawnZ, 16)}
                : new int[] {0, 0};
    }

    private static int[] readSpawnPosCompound(DataInputStream dis) throws IOException {
        int[] result = null;
        while (true) {
            int type = dis.readUnsignedByte();
            if (type == 0) {
                return result;
            }
            String name = dis.readUTF();
            if (type == 11 && "pos".equals(name)) {
                int len = dis.readInt();
                if (len >= 3) {
                    int x = dis.readInt();
                    dis.readInt(); // y
                    int z = dis.readInt();
                    for (int i = 3; i < len; i++) {
                        dis.readInt();
                    }
                    result = new int[] {x, z};
                } else {
                    for (int i = 0; i < len; i++) {
                        dis.readInt();
                    }
                }
            } else {
                skipNbtPayload(dis, type, 0);
            }
        }
    }

    private static int[] readPlayerPosCompound(DataInputStream dis) throws IOException {
        int[] result = null;
        while (true) {
            int type = dis.readUnsignedByte();
            if (type == 0) {
                return result;
            }
            String name = dis.readUTF();
            if (type == 9 && "Pos".equals(name)) {
                int elemType = dis.readUnsignedByte();
                int len = dis.readInt();
                if (elemType == 6 && len >= 3) {
                    double x = dis.readDouble();
                    dis.readDouble(); // y
                    double z = dis.readDouble();
                    for (int i = 3; i < len; i++) {
                        dis.readDouble();
                    }
                    result =
                            new int[] {
                                Math.floorDiv((int) Math.floor(x), 16),
                                Math.floorDiv((int) Math.floor(z), 16)
                            };
                } else {
                    for (int i = 0; i < len; i++) {
                        skipNbtPayload(dis, elemType, 1);
                    }
                }
            } else {
                skipNbtPayload(dis, type, 0);
            }
        }
    }

    private static void skipUtf(DataInputStream dis) throws IOException {
        int len = dis.readUnsignedShort();
        dis.skipNBytes(len);
    }

    private static void skipNbtPayload(DataInputStream dis, int type, int depth)
            throws IOException {
        if (depth > 32) {
            throw new IOException("NBT nesting depth exceeded");
        }
        switch (type) {
            case 1 -> dis.readByte();
            case 2 -> dis.readShort();
            case 3, 5 -> dis.readInt();
            case 4, 6 -> dis.readLong();
            case 7 -> dis.skipNBytes(Math.max(0, dis.readInt()));
            case 8 -> skipUtf(dis);
            case 9 -> {
                int elemType = dis.readUnsignedByte();
                int len = dis.readInt();
                for (int i = 0; i < len; i++) {
                    skipNbtPayload(dis, elemType, depth + 1);
                }
            }
            case 10 -> {
                while (true) {
                    int child = dis.readUnsignedByte();
                    if (child == 0) {
                        return;
                    }
                    skipUtf(dis);
                    skipNbtPayload(dis, child, depth + 1);
                }
            }
            case 11 -> dis.skipNBytes(Math.max(0, dis.readInt()) * 4L);
            case 12 -> dis.skipNBytes(Math.max(0, dis.readInt()) * 8L);
            default -> throw new IOException("Unknown NBT tag type: " + type);
        }
    }

    /**
     * Builds the exact child-JVM command line ({@code -Xmx2G -XX:+UseParallelGC}) for tests &amp;
     * launch.
     */
    public static List<String> buildChildCommand(
            String javaExecutable,
            String standaloneClasspath,
            LaunchRequest req,
            Path progressFile,
            Path checkpointFile,
            Path cancelFile,
            long parentPid) {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExecutable);
        cmd.add("-Xmx2G");
        cmd.add("-XX:+UseParallelGC");
        cmd.add("-XX:+IgnoreUnrecognizedVMOptions");
        cmd.add("--enable-native-access=ALL-UNNAMED");
        cmd.add("--add-modules=jdk.incubator.vector");
        cmd.add("-cp");
        cmd.add(standaloneClasspath);
        cmd.add(HeadlessMcaBakerMain.class.getName());
        cmd.add("--region-dir");
        cmd.add(req.regionDir().toAbsolutePath().toString());
        cmd.add("--dict");
        cmd.add(req.dictionaryFile().toAbsolutePath().toString());
        cmd.add("--inbox-dir");
        cmd.add(req.inboxDir().toAbsolutePath().toString());
        cmd.add("--progress-file");
        cmd.add(progressFile.toAbsolutePath().toString());
        cmd.add("--checkpoint-file");
        cmd.add(checkpointFile.toAbsolutePath().toString());
        cmd.add("--cancel-file");
        cmd.add(cancelFile.toAbsolutePath().toString());
        cmd.add("--parent-pid");
        cmd.add(Long.toString(parentPid));
        cmd.add("--threads");
        cmd.add(Integer.toString(req.threads()));
        cmd.add("--center-cx");
        cmd.add(Integer.toString(req.centerChunkX()));
        cmd.add("--center-cz");
        cmd.add(Integer.toString(req.centerChunkZ()));
        cmd.add("--max-radius-chunks");
        cmd.add(Integer.toString(req.maxRadiusChunks()));
        cmd.add("--active-skip-radius");
        cmd.add(Integer.toString(req.activeSkipRadiusChunks()));
        cmd.add("--has-sky-light");
        cmd.add(Boolean.toString(req.hasSkyLight()));
        cmd.add("--geometry-epoch");
        cmd.add(Integer.toString(VclodV5Codec.CURRENT_GEOMETRY_EPOCH));
        cmd.add("--expected-mod-hash");
        cmd.add(Long.toString(req.expectedModsetHash()));
        return cmd;
    }

    private Process spawnChildJvm(
            LaunchRequest req, Path progressFile, Path checkpointFile, Path cancelFile)
            throws IOException {
        String javaExe =
                ProcessHandle.current()
                        .info()
                        .command()
                        .orElseThrow(
                                () -> new IOException("Unable to resolve current JVM executable"));
        Path bakerDir = req.gameDir().resolve("voxelc").resolve("baker");
        BakerClasspathExtractor.ResolvedClasspath cp =
                BakerClasspathExtractor.resolveStandaloneClasspath(bakerDir);
        if (cp.classpathString().isBlank()) {
            throw new IOException("Resolved standalone baker classpath is empty");
        }
        List<String> cmd =
                buildChildCommand(
                        javaExe,
                        cp.classpathString(),
                        req,
                        progressFile,
                        checkpointFile,
                        cancelFile,
                        ProcessHandle.current().pid());
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(req.gameDir().toFile());
        pb.redirectErrorStream(true);
        Path logFile = req.workStateDir().resolve("baker_child.log");
        pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()));
        return pb.start();
    }

    private void startFallbackPauseOnlyWorker(
            LaunchRequest req,
            Path progressFile,
            Path checkpointFile,
            Path cancelFile,
            BooleanSupplier gamePausedSupplier) {
        this.mode = WorkerMode.FALLBACK_PAUSE_ONLY;
        this.fallbackCancelled.set(false);
        this.fallbackSnapshot.set(null);
        HeadlessMcaBakerMain.BakeJobConfig cfg =
                new HeadlessMcaBakerMain.BakeJobConfig(
                        req.regionDir(),
                        req.dictionaryFile(),
                        req.inboxDir(),
                        progressFile,
                        checkpointFile,
                        cancelFile,
                        0L,
                        1,
                        req.centerChunkX(),
                        req.centerChunkZ(),
                        req.maxRadiusChunks(),
                        req.activeSkipRadiusChunks(),
                        req.hasSkyLight(),
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        req.expectedModsetHash());
        BooleanSupplier pauseOrCancel =
                () ->
                        fallbackCancelled.get()
                                || (gamePausedSupplier != null
                                        && !gamePausedSupplier.getAsBoolean());
        Thread worker =
                new Thread(
                        () -> {
                            try {
                                HeadlessMcaBakerMain.BakeProgressSnapshot end =
                                        HeadlessMcaBakerMain.bakeRegions(
                                                cfg,
                                                Lz4BlockCompressor.hc6(),
                                                pauseOrCancel,
                                                fallbackSnapshot::set);
                                fallbackSnapshot.set(end);
                            } catch (IOException ex) {
                                this.lastError = "Pause-fallback baker failed: " + ex.getMessage();
                            }
                        },
                        "voxelc-mca-baker-pause-fallback");
        worker.setDaemon(true);
        worker.setPriority(Thread.MIN_PRIORITY);
        this.fallbackThread = worker;
        worker.start();
    }

    private static HeadlessMcaBakerMain.BakeProgressSnapshot readProgressJson(Path file) {
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            String state = extractStr(raw, "state", "RUNNING");
            return new HeadlessMcaBakerMain.BakeProgressSnapshot(
                    state,
                    extractInt(raw, "totalRegions", 0),
                    extractInt(raw, "completedRegions", 0),
                    extractInt(raw, "skippedActiveRegions", 0),
                    extractInt(raw, "skippedResumedRegions", 0),
                    extractInt(raw, "decodedChunks", 0),
                    extractInt(raw, "skippedLegacyChunks", 0),
                    extractInt(raw, "skippedCorruptChunks", 0),
                    extractInt(raw, "writtenInboxFiles", 0));
        } catch (IOException _) {
            return null;
        }
    }

    private static String extractStr(String json, String key, String fallback) {
        Matcher m = JSON_STR.matcher(json);
        while (m.find()) {
            if (key.equals(m.group(1))) {
                return m.group(2);
            }
        }
        return fallback;
    }

    private static int extractInt(String json, String key, int fallback) {
        Matcher m = JSON_INT.matcher(json);
        while (m.find()) {
            if (key.equals(m.group(1))) {
                try {
                    return Integer.parseInt(m.group(2));
                } catch (NumberFormatException _) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    @Override
    public void close() {
        cancel();
        Process p = this.activeProcess;
        if (p != null && p.isAlive()) {
            p.destroyForcibly();
        }
    }
}
