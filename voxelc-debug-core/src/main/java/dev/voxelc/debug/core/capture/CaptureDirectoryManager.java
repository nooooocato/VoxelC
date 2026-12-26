package dev.voxelc.debug.core.capture;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Manages scratch capture directories under {@code build/reports/agent-captures/} with bounded ring
 * retention ({@link #DEFAULT_MAX_RETAINED_CAPTURES}), strictly preserving golden baseline
 * directories and any directory marked with {@link #GOLDEN_KEEP_MARKER}.
 */
public final class CaptureDirectoryManager {

    /** Default maximum number of retained scratch capture directories. */
    public static final int DEFAULT_MAX_RETAINED_CAPTURES = 20;

    /** Marker file preventing ring retention from ever pruning a directory. */
    public static final String GOLDEN_KEEP_MARKER = ".golden-keep";

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT)
                    .withZone(ZoneOffset.UTC);

    private final Path rootDir;
    private final int maxRetainedCaptures;
    private final AtomicInteger sequence = new AtomicInteger();

    public CaptureDirectoryManager(Path rootDir) {
        this(rootDir, DEFAULT_MAX_RETAINED_CAPTURES);
    }

    public CaptureDirectoryManager(Path rootDir, int maxRetainedCaptures) {
        this.rootDir = Objects.requireNonNull(rootDir, "rootDir");
        if (maxRetainedCaptures < 1) {
            throw new IllegalArgumentException(
                    "maxRetainedCaptures must be >= 1: " + maxRetainedCaptures);
        }
        this.maxRetainedCaptures = maxRetainedCaptures;
    }

    public Path rootDir() {
        return rootDir;
    }

    public int maxRetainedCaptures() {
        return maxRetainedCaptures;
    }

    /**
     * Creates a new timestamped scratch capture directory for {@code label} and prunes oldest
     * scratch directories exceeding {@link #maxRetainedCaptures()}.
     */
    public synchronized Path allocateCaptureDirectory(String label) throws IOException {
        Files.createDirectories(rootDir);
        String sanitized = sanitizeLabel(label);
        String name =
                TS_FMT.format(Instant.now())
                        + String.format(
                                Locale.ROOT,
                                "-%03d_",
                                Math.floorMod(sequence.incrementAndGet(), 1000))
                        + sanitized;
        Path dir = rootDir.resolve(name);
        Files.createDirectories(dir);
        pruneOldCaptures();
        return dir;
    }

    /** Lists all non-golden scratch capture subdirectories ordered oldest-first. */
    public List<Path> listScratchCaptures() throws IOException {
        if (!Files.isDirectory(rootDir)) {
            return List.of();
        }
        List<Path> scratch = new ArrayList<>();
        try (Stream<Path> entries = Files.list(rootDir)) {
            entries.filter(Files::isDirectory)
                    .filter(dir -> !isProtectedGolden(dir))
                    .forEach(scratch::add);
        }
        scratch.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return List.copyOf(scratch);
    }

    /** Prunes oldest scratch capture directories beyond {@link #maxRetainedCaptures()}. */
    public synchronized int pruneOldCaptures() throws IOException {
        List<Path> scratch = listScratchCaptures();
        int excess = scratch.size() - maxRetainedCaptures;
        if (excess <= 0) {
            return 0;
        }
        int deleted = 0;
        for (int i = 0; i < excess; i++) {
            deleteRecursively(scratch.get(i));
            deleted++;
        }
        return deleted;
    }

    private static boolean isProtectedGolden(Path dir) {
        String name = dir.getFileName().toString().toLowerCase(Locale.ROOT);
        if ("goldens".equals(name) || name.startsWith("golden")) {
            return true;
        }
        return Files.exists(dir.resolve(GOLDEN_KEEP_MARKER));
    }

    private static String sanitizeLabel(String raw) {
        if (raw == null || raw.isBlank()) {
            return "capture";
        }
        StringBuilder sb = new StringBuilder(Math.min(48, raw.length()));
        for (int i = 0; i < raw.length() && sb.length() < 48; i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '_') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.isEmpty() ? "capture" : sb.toString();
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(dir)) {
            paths = walk.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path p : paths) {
            Files.deleteIfExists(p);
        }
    }
}
