package dev.voxelc.adapter.config;

import dev.voxelc.core.VoxelCCore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Persistent client options loaded from {@code VoxelCoptions.txt} next to vanilla {@code options.txt}.
 *
 * <p>Uses vanilla-style {@code key:value} lines (and tolerates {@code key=value}). If the file does
 * not exist yet, it is automatically created with conservative defaults that avoid starving the host
 * OS scheduler or audio subsystem.
 *
 * @param mesherThreads                 total VoxelC mesher thread budget (default {@code 3}: 2 background + 1 priority)
 * @param maxQueuedSections             maximum pending section extraction closures retained in the priority queue
 * @param textureEncodeThreads          worker thread budget for KTX2 texture pre-caching/encoding (default {@code 3})
 * @param enableStreamingTextureCompile whether runtime streaming KTX2 compilation for uncached sprites is enabled (default {@code true})
 */
public record VoxelCOptions(
        int mesherThreads,
        int maxQueuedSections,
        int textureEncodeThreads,
        boolean enableStreamingTextureCompile) {

    /** Backwards-compatible constructor using defaults for texture encode threads and streaming compile. */
    public VoxelCOptions(int mesherThreads, int maxQueuedSections) {
        this(mesherThreads, maxQueuedSections, DEFAULT_TEXTURE_ENCODE_THREADS, DEFAULT_ENABLE_STREAMING_TEXTURE_COMPILE);
    }

    /** Backwards-compatible constructor using default {@link #DEFAULT_ENABLE_STREAMING_TEXTURE_COMPILE}. */
    public VoxelCOptions(int mesherThreads, int maxQueuedSections, int textureEncodeThreads) {
        this(mesherThreads, maxQueuedSections, textureEncodeThreads, DEFAULT_ENABLE_STREAMING_TEXTURE_COMPILE);
    }

    /** File name co-located with vanilla {@code options.txt} inside {@code gameDirectory}. */
    public static final String FILE_NAME = "VoxelCoptions.txt";

    /** Optional JVM system property overriding {@code mesherThreads}. */
    public static final String PROP_MESHER_THREADS = "voxelc.mesher.threads";

    /** Optional JVM system property overriding {@code textureEncodeThreads}. */
    public static final String PROP_TEXTURE_ENCODE_THREADS = "voxelc.texture.encode.threads";

    /** Optional JVM system property overriding {@code enableStreamingTextureCompile}. */
    public static final String PROP_ENABLE_STREAMING_TEXTURE_COMPILE = "voxelc.texture.streaming";

    /** Conservative default total mesher thread budget (2 background + 1 priority = 3 threads). */
    public static final int DEFAULT_MESHER_THREADS = 3;

    /** Conservative default KTX2 texture pre-encoding thread budget (3 threads) to avoid CPU saturation. */
    public static final int DEFAULT_TEXTURE_ENCODE_THREADS = 3;

    /** Default setting for runtime streaming KTX2 texture compilation on uncached sprites. */
    public static final boolean DEFAULT_ENABLE_STREAMING_TEXTURE_COMPILE = true;

    /** Default cap on queued section extraction tasks to bound {@code RenderSectionRegion} heap retention. */
    public static final int DEFAULT_MAX_QUEUED_SECTIONS = 1024;

    /** Minimum allowed {@code maxQueuedSections}. */
    public static final int MIN_QUEUED_SECTIONS = 128;

    /** Maximum allowed {@code maxQueuedSections}. */
    public static final int MAX_QUEUED_SECTIONS = 8192;

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    /**
     * Loads {@code VoxelCoptions.txt} from {@code gameDirectory}, creating it with defaults if missing,
     * and applies any {@code -Dvoxelc.mesher.threads} / {@code -Dvoxelc.texture.encode.threads} overrides.
     *
     * @param gameDirectory Minecraft game directory (same folder as vanilla {@code options.txt}), may be {@code null}
     * @return loaded and clamped {@link VoxelCOptions}
     */
    public static VoxelCOptions loadOrCreate(Path gameDirectory) {
        return loadOrCreate(
                gameDirectory,
                Runtime.getRuntime().availableProcessors(),
                System.getProperty(PROP_MESHER_THREADS),
                System.getProperty(PROP_TEXTURE_ENCODE_THREADS),
                System.getProperty(PROP_ENABLE_STREAMING_TEXTURE_COMPILE));
    }

    static VoxelCOptions loadOrCreate(Path gameDirectory, int availableProcessors, String propMesherThreads) {
        return loadOrCreate(gameDirectory, availableProcessors, propMesherThreads, null, null);
    }

    static VoxelCOptions loadOrCreate(
            Path gameDirectory,
            int availableProcessors,
            String propMesherThreads,
            String propTextureEncodeThreads) {
        return loadOrCreate(gameDirectory, availableProcessors, propMesherThreads, propTextureEncodeThreads, null);
    }

    static VoxelCOptions loadOrCreate(
            Path gameDirectory,
            int availableProcessors,
            String propMesherThreads,
            String propTextureEncodeThreads,
            String propEnableStreamingTextureCompile) {
        int maxThreads = Math.max(1, availableProcessors);
        int mesherThreads = Math.min(DEFAULT_MESHER_THREADS, maxThreads);
        int maxQueuedSections = DEFAULT_MAX_QUEUED_SECTIONS;
        int textureEncodeThreads = Math.min(DEFAULT_TEXTURE_ENCODE_THREADS, maxThreads);
        boolean enableStreaming = DEFAULT_ENABLE_STREAMING_TEXTURE_COMPILE;
        boolean sawTextureEncodeThreads = false;
        boolean sawEnableStreaming = false;

        if (gameDirectory != null) {
            Path file = gameDirectory.resolve(FILE_NAME);
            if (Files.isRegularFile(file)) {
                try {
                    List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                    for (String rawLine : lines) {
                        String line = rawLine.trim();
                        if (line.isEmpty() || line.startsWith("#")) {
                            continue;
                        }
                        int sep = findSeparator(line);
                        if (sep <= 0 || sep >= line.length() - 1) {
                            continue;
                        }
                        String key = line.substring(0, sep).trim();
                        String value = line.substring(sep + 1).trim();
                        if ("mesherThreads".equals(key)) {
                            Integer parsed = tryParseInt(value);
                            if (parsed != null) {
                                mesherThreads = parsed;
                            }
                        } else if ("maxQueuedSections".equals(key)) {
                            Integer parsed = tryParseInt(value);
                            if (parsed != null) {
                                maxQueuedSections = parsed;
                            }
                        } else if ("textureEncodeThreads".equals(key)) {
                            sawTextureEncodeThreads = true;
                            Integer parsed = tryParseInt(value);
                            if (parsed != null) {
                                textureEncodeThreads = parsed;
                            }
                        } else if ("enableStreamingTextureCompile".equals(key)) {
                            sawEnableStreaming = true;
                            Boolean parsed = tryParseBoolean(value);
                            if (parsed != null) {
                                enableStreaming = parsed;
                            }
                        }
                    }
                    if (!sawTextureEncodeThreads || !sawEnableStreaming) {
                        appendMissingOptions(
                                file,
                                !sawTextureEncodeThreads, textureEncodeThreads,
                                !sawEnableStreaming, enableStreaming);
                    }
                } catch (IOException ex) {
                    LOGGER.warn("Failed to read {}: {}; using defaults.", file, ex.getMessage());
                }
            } else {
                writeDefaultFile(file, mesherThreads, maxQueuedSections, textureEncodeThreads, enableStreaming);
            }
        }

        if (propMesherThreads != null && !propMesherThreads.isBlank()) {
            Integer parsed = tryParseInt(propMesherThreads.trim());
            if (parsed != null) {
                mesherThreads = parsed;
            }
        }
        if (propTextureEncodeThreads != null && !propTextureEncodeThreads.isBlank()) {
            Integer parsed = tryParseInt(propTextureEncodeThreads.trim());
            if (parsed != null) {
                textureEncodeThreads = parsed;
            }
        }
        if (propEnableStreamingTextureCompile != null && !propEnableStreamingTextureCompile.isBlank()) {
            Boolean parsed = tryParseBoolean(propEnableStreamingTextureCompile.trim());
            if (parsed != null) {
                enableStreaming = parsed;
            }
        }

        mesherThreads = Math.clamp(mesherThreads, 1, maxThreads);
        maxQueuedSections = Math.clamp(maxQueuedSections, MIN_QUEUED_SECTIONS, MAX_QUEUED_SECTIONS);
        textureEncodeThreads = Math.clamp(textureEncodeThreads, 1, maxThreads);
        return new VoxelCOptions(mesherThreads, maxQueuedSections, textureEncodeThreads, enableStreaming);
    }

    /**
     * Number of background mesher worker threads ({@code max(1, mesherThreads - 1)}).
     * With the default {@code mesherThreads = 3}, this yields {@code 2} background threads
     * plus {@code 1} dedicated priority thread ({@code 3} total).
     */
    public int backgroundMesherThreads() {
        return Math.max(1, mesherThreads - 1);
    }

    /** Number of dedicated priority-lane worker threads for live block edits and near-camera rebuilds. */
    public int priorityMesherThreads() {
        return 1;
    }

    private static void writeDefaultFile(
            Path file,
            int mesherThreads,
            int maxQueuedSections,
            int textureEncodeThreads,
            boolean enableStreamingTextureCompile) {
        String content = """
                # VoxelC Client Options (co-located with vanilla options.txt)
                # mesherThreads: total VoxelC mesher threads (default 3 = 2 background + 1 priority; overridable via -Dvoxelc.mesher.threads)
                mesherThreads:%d
                # maxQueuedSections: max queued section extraction jobs retained in memory (128..8192, default 1024)
                maxQueuedSections:%d
                # textureEncodeThreads: worker threads for KTX2 texture pre-caching/encoding (default 3; overridable via -Dvoxelc.texture.encode.threads)
                textureEncodeThreads:%d
                # enableStreamingTextureCompile: allow runtime streaming KTX2 compile for uncached sprites (default true; overridable via -Dvoxelc.texture.streaming)
                enableStreamingTextureCompile:%s
                """.formatted(
                mesherThreads, maxQueuedSections, textureEncodeThreads, enableStreamingTextureCompile);
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOGGER.warn("Failed to create default {}: {}", file, ex.getMessage());
        }
    }

    private static void appendMissingOptions(
            Path file,
            boolean appendTextureThreads,
            int textureEncodeThreads,
            boolean appendEnableStreaming,
            boolean enableStreamingTextureCompile) {
        StringBuilder addition = new StringBuilder();
        if (appendTextureThreads) {
            addition.append("""
                    # textureEncodeThreads: worker threads for KTX2 texture pre-caching/encoding (default 3; overridable via -Dvoxelc.texture.encode.threads)
                    textureEncodeThreads:%d
                    """.formatted(textureEncodeThreads));
        }
        if (appendEnableStreaming) {
            addition.append("""
                    # enableStreamingTextureCompile: allow runtime streaming KTX2 compile for uncached sprites (default true; overridable via -Dvoxelc.texture.streaming)
                    enableStreamingTextureCompile:%s
                    """.formatted(enableStreamingTextureCompile));
        }
        try {
            String existing = Files.readString(file, StandardCharsets.UTF_8);
            String prefix = existing.isEmpty() || existing.endsWith("\n") ? "" : "\n";
            Files.writeString(file, existing + prefix + addition, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOGGER.warn("Failed to append missing options to {}: {}", file, ex.getMessage());
        }
    }

    private static int findSeparator(String line) {
        int colon = line.indexOf(':');
        int eq = line.indexOf('=');
        if (colon < 0) {
            return eq;
        }
        if (eq < 0) {
            return colon;
        }
        return Math.min(colon, eq);
    }

    private static Integer tryParseInt(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException _) {
            return null;
        }
    }

    private static Boolean tryParseBoolean(String value) {
        if ("true".equalsIgnoreCase(value)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(value)) {
            return Boolean.FALSE;
        }
        return null;
    }
}
