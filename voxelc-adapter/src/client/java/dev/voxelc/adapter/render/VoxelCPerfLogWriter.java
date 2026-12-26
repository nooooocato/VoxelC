package dev.voxelc.adapter.render;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.zip.GZIPOutputStream;

/**
 * Dedicated performance telemetry log writer targeting {@code logs/voxelc-perf.log}, keeping
 * periodic GPU/frame counter samples out of Minecraft's main {@code latest.log} while rotating
 * previous sessions into {@code .log.gz} archives alongside vanilla logs.
 */
public final class VoxelCPerfLogWriter implements AutoCloseable {

    private static final DateTimeFormatter ARCHIVE_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter LINE_TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    private final Path logFile;
    private BufferedWriter writer;
    private boolean closed;

    /**
     * Opens (and rotates any prior non-empty) {@code perfLogPath}.
     *
     * @param perfLogPath path to {@code logs/voxelc-perf.log}
     */
    public VoxelCPerfLogWriter(Path perfLogPath) {
        this.logFile = Objects.requireNonNull(perfLogPath, "perfLogPath");
    }

    /**
     * Opens the default {@code <gameDir>/logs/voxelc-perf.log}.
     *
     * @param gameDir Minecraft game directory (e.g. {@code Minecraft.getInstance().gameDirectory})
     * @return new perf log writer
     */
    public static VoxelCPerfLogWriter forGameDirectory(Path gameDir) {
        Objects.requireNonNull(gameDir, "gameDir");
        return new VoxelCPerfLogWriter(gameDir.resolve("logs").resolve("voxelc-perf.log"));
    }

    /**
     * Appends one timestamped line to {@code voxelc-perf.log}, rotating any previous session file
     * on first write. I/O failures are swallowed so telemetry never disrupts rendering.
     *
     * @param line formatted telemetry message
     */
    public synchronized void appendLine(String line) {
        if (closed || line == null) {
            return;
        }
        try {
            ensureOpen();
            writer.write('[');
            writer.write(LINE_TIME_FMT.format(Instant.now()));
            writer.write("] ");
            writer.write(line);
            writer.newLine();
            writer.flush();
        } catch (IOException _) {
            // Telemetry file I/O must never interrupt rendering.
        }
    }

    private void ensureOpen() throws IOException {
        if (writer != null) {
            return;
        }
        Path parent = logFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        rotateExistingIfNonEmpty();
        writer =
                Files.newBufferedWriter(
                        logFile,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE);
    }

    private void rotateExistingIfNonEmpty() throws IOException {
        if (!Files.isRegularFile(logFile) || Files.size(logFile) <= 0L) {
            return;
        }
        Path parent = logFile.getParent();
        String stamp = ARCHIVE_FMT.format(Files.getLastModifiedTime(logFile).toInstant());
        Path gzTarget = uniqueArchivePath(parent != null ? parent : Path.of("."), stamp);
        try (InputStream in = Files.newInputStream(logFile);
                OutputStream out =
                        new GZIPOutputStream(
                                Files.newOutputStream(
                                        gzTarget,
                                        StandardOpenOption.CREATE_NEW,
                                        StandardOpenOption.WRITE))) {
            in.transferTo(out);
        }
        Files.deleteIfExists(logFile);
    }

    private static Path uniqueArchivePath(Path dir, String stamp) {
        Path candidate = dir.resolve("voxelc-perf-" + stamp + ".log.gz");
        int suffix = 1;
        while (Files.exists(candidate)) {
            candidate = dir.resolve("voxelc-perf-" + stamp + "-" + suffix + ".log.gz");
            suffix++;
        }
        return candidate;
    }

    /**
     * @return target perf log path.
     */
    public Path logFile() {
        return logFile;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException _) {
                // Best-effort log writer close on shutdown
            } finally {
                writer = null;
            }
        }
    }
}
