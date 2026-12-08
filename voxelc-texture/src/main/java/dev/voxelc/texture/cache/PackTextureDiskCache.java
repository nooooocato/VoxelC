package dev.voxelc.texture.cache;

import dev.voxelc.texture.codec.Ktx2HeaderInfo;
import dev.voxelc.texture.codec.Ktx2TextureCodec;
import dev.voxelc.texture.mask.BakedMacroMask;
import dev.voxelc.texture.rule.ResolvedTextureRule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * GPU-agnostic, pack-scoped persistent disk cache for compiled KTX2 + macro-block sprite artifacts.
 *
 * <p>Key properties:
 * <ul>
 *   <li>Content-addressed via {@code SHA-256(rawImageBytes + mcmetaBytes + effectiveRuleConfig + encoderVersion)}
 *       with zero GPU-specific state so caches transfer across desktop ({@code BC7/BC4}) and mobile
 *       ({@code ASTC/EAC}) devices without re-encoding.</li>
 *   <li>Envelope integrity verified on every read via magic bytes, CRC32 checksum, and KTX2 header
 *       inspection; corrupted files are automatically deleted for transparent self-healing re-encode.</li>
 *   <li>No arbitrary fixed MiB byte cap; bounded via content-hash invalidation, launch-generation
 *       orphan GC ({@link #pruneOrphans(int)}), and explicit {@link #clearCache()}.</li>
 * </ul>
 */
public final class PackTextureDiskCache {

    private static final Logger LOGGER = LoggerFactory.getLogger(PackTextureDiskCache.class);
    private static final int ENVELOPE_MAGIC = 0x5643_5458; // "VCTX"
    private static final int ENVELOPE_VERSION = 1;
    private static final int ENVELOPE_HEADER_BYTES = 12;
    private static final String ENTRY_SUFFIX = ".vctex";
    private static final String GENERATION_FILE = "generation.txt";
    private static final String MANIFEST_FILE = "usage-manifest.txt";

    /** Decoded cached payload returned on cache hit. */
    public record CachedEntry(
            int width,
            int height,
            int animFrames,
            byte[] colorKtx2,
            byte[] alphaKtx2,
            BakedMacroMask macroMask
    ) {
    }

    private final Path packScopeDir;
    private final Map<String, Integer> lastSeenLaunch = new ConcurrentHashMap<>();
    private volatile int currentLaunchGeneration;

    /**
     * Opens or initializes a pack-scoped disk cache directory under {@code cacheRoot / sanitized(packScope)}.
     *
     * @param cacheRoot root cache directory on disk
     * @param packScope pack/mod-set scope identifier
     */
    public PackTextureDiskCache(Path cacheRoot, String packScope) {
        Objects.requireNonNull(cacheRoot, "cacheRoot");
        Objects.requireNonNull(packScope, "packScope");
        if (packScope.isBlank()) {
            throw new IllegalArgumentException("packScope must not be blank");
        }
        this.packScopeDir = cacheRoot.resolve(sanitizeScope(packScope)).normalize();
        loadStateIfPresent();
    }

    /** Returns the pack-scoped cache directory path. */
    public Path packScopeDir() {
        return packScopeDir;
    }

    /** Returns the current launch generation counter. */
    public int currentLaunchGeneration() {
        return currentLaunchGeneration;
    }

    /**
     * Computes the 100% GPU-agnostic 64-character hex SHA-256 cache key for a sprite.
     */
    public static String computeCacheKey(
            int width,
            int height,
            int animFrames,
            boolean isCutout,
            byte[] rawImageBytes,
            byte[] mcmetaBytes,
            ResolvedTextureRule effectiveRule,
            String encoderVersion
    ) {
        Objects.requireNonNull(rawImageBytes, "rawImageBytes");
        Objects.requireNonNull(effectiveRule, "effectiveRule");
        Objects.requireNonNull(encoderVersion, "encoderVersion");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            ByteBuffer meta = ByteBuffer.allocate(17).order(ByteOrder.BIG_ENDIAN);
            meta.putInt(width);
            meta.putInt(height);
            meta.putInt(animFrames);
            meta.put((byte) (isCutout ? 1 : 0));
            meta.putInt(rawImageBytes.length);
            md.update(meta.array());
            md.update(rawImageBytes);

            byte[] mcmeta = (mcmetaBytes == null) ? new byte[0] : mcmetaBytes;
            updateLengthPrefixed(md, mcmeta);
            updateLengthPrefixed(md, effectiveRule.canonicalFingerprint().getBytes(StandardCharsets.UTF_8));
            updateLengthPrefixed(md, encoderVersion.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable", e);
        }
    }

    /** Returns the sharded disk file path for a validated 64-char hex {@code cacheKey}. */
    public Path entryPath(String cacheKey) {
        validateCacheKey(cacheKey);
        String bucket = cacheKey.substring(0, 2);
        return packScopeDir.resolve(bucket).resolve(cacheKey + ENTRY_SUFFIX);
    }

    /**
     * Advances the persistent launch counter for this pack scope so {@link #pruneOrphans(int)}
     * can accurately identify entries unreferenced across {@code N} launches.
     *
     * @return the new launch generation number
     */
    public synchronized int beginLaunch() {
        loadStateIfPresent();
        currentLaunchGeneration++;
        try {
            Files.createDirectories(packScopeDir);
            atomicWriteBytes(
                    packScopeDir.resolve(GENERATION_FILE),
                    Integer.toString(currentLaunchGeneration).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            LOGGER.warn("Failed to persist cache launch generation in {}: {}", packScopeDir, e.getMessage());
        }
        return currentLaunchGeneration;
    }

    /** Marks {@code cacheKey} as referenced during the current launch. */
    public void markUsed(String cacheKey) {
        validateCacheKey(cacheKey);
        lastSeenLaunch.put(cacheKey, currentLaunchGeneration);
    }

    /** Persists the current in-memory usage manifest to disk without pruning entries. */
    public synchronized void flushManifest() {
        persistManifest();
    }

    /**
     * Reads and validates a cached entry by {@code cacheKey}, verifying envelope magic, CRC32,
     * and KTX2 headers. Corrupted files are deleted automatically and reported as a cache miss.
     *
     * @param cacheKey 64-character hex SHA-256 cache key
     * @return validated cached entry, or {@link Optional#empty()} on miss or corruption
     */
    public Optional<CachedEntry> read(String cacheKey) {
        Path path = entryPath(cacheKey);
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }
        try {
            byte[] fileBytes = Files.readAllBytes(path);
            CachedEntry decoded = decodeAndVerifyEnvelope(fileBytes);
            markUsed(cacheKey);
            return Optional.of(decoded);
        } catch (IllegalArgumentException | IOException e) {
            LOGGER.warn("Discarding corrupted texture cache entry {}: {}", path.getFileName(), e.getMessage());
            deleteQuietly(path);
            lastSeenLaunch.remove(cacheKey);
            return Optional.empty();
        }
    }

    /**
     * Persists a compiled entry atomically under {@code cacheKey} with CRC32 protection.
     */
    public void write(String cacheKey, CachedEntry entry) {
        Objects.requireNonNull(entry, "entry");
        Path path = entryPath(cacheKey);
        byte[] encoded = encodeEnvelope(entry);
        try {
            Files.createDirectories(path.getParent());
            atomicWriteBytes(path, encoded);
            markUsed(cacheKey);
        } catch (IOException e) {
            LOGGER.warn("Failed to write texture cache entry {}: {}", path.getFileName(), e.getMessage());
        }
    }

    /**
     * Prunes cached {@code .vctex} files that have not been referenced for at least
     * {@code maxUnreferencedLaunches} launches and persists the updated usage manifest.
     *
     * @param maxUnreferencedLaunches minimum launch age before an unreferenced entry is deleted ({@code >= 1})
     * @return number of pruned cache files
     */
    public synchronized int pruneOrphans(int maxUnreferencedLaunches) {
        if (maxUnreferencedLaunches < 1) {
            throw new IllegalArgumentException(
                    "maxUnreferencedLaunches must be >= 1, got " + maxUnreferencedLaunches);
        }
        int pruned = 0;
        if (Files.isDirectory(packScopeDir)) {
            List<Path> candidates;
            try (Stream<Path> walk = Files.walk(packScopeDir)) {
                candidates = walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(ENTRY_SUFFIX))
                        .toList();
            } catch (IOException e) {
                LOGGER.warn("Failed to scan pack cache directory {}: {}", packScopeDir, e.getMessage());
                return 0;
            }
            for (Path file : candidates) {
                String name = file.getFileName().toString();
                String key = name.substring(0, name.length() - ENTRY_SUFFIX.length());
                int seen = lastSeenLaunch.getOrDefault(key, 0);
                if (currentLaunchGeneration - seen >= maxUnreferencedLaunches) {
                    if (deleteQuietly(file)) {
                        pruned++;
                    }
                    lastSeenLaunch.remove(key);
                }
            }
        }
        persistManifest();
        return pruned;
    }

    /**
     * Explicitly wipes all cached texture entries and metadata under this pack scope.
     */
    public synchronized void clearCache() {
        lastSeenLaunch.clear();
        if (!Files.isDirectory(packScopeDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(packScopeDir)) {
            List<Path> entries = walk.filter(Files::isRegularFile).toList();
            for (Path file : entries) {
                deleteQuietly(file);
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to clear pack texture cache {}: {}", packScopeDir, e.getMessage());
        }
    }

    private byte[] encodeEnvelope(CachedEntry entry) {
        byte[] color = Objects.requireNonNull(entry.colorKtx2(), "colorKtx2");
        byte[] alpha = entry.alphaKtx2();
        BakedMacroMask mask = entry.macroMask();

        int payloadBytes = 12 + 4 + color.length + 4 + (alpha == null ? 0 : alpha.length) + 1;
        if (mask != null) {
            payloadBytes += 20 + mask.wordCount() * 4;
        }

        ByteBuffer buf = ByteBuffer.allocate(ENVELOPE_HEADER_BYTES + payloadBytes).order(ByteOrder.BIG_ENDIAN);
        buf.putInt(ENVELOPE_MAGIC);
        buf.putInt(ENVELOPE_VERSION);
        buf.putInt(0); // CRC32 placeholder

        buf.putInt(entry.width());
        buf.putInt(entry.height());
        buf.putInt(entry.animFrames());
        buf.putInt(color.length);
        buf.put(color);
        if (alpha == null) {
            buf.putInt(0);
        } else {
            buf.putInt(alpha.length);
            buf.put(alpha);
        }
        if (mask == null) {
            buf.put((byte) 0);
        } else {
            buf.put((byte) 1);
            buf.putInt(mask.gridW());
            buf.putInt(mask.gridH());
            buf.putInt(mask.cellSize());
            buf.putInt(mask.maxMipThreshold());
            int[] words = mask.words();
            buf.putInt(words.length);
            for (int word : words) {
                buf.putInt(word);
            }
        }

        byte[] out = buf.array();
        CRC32 crc = new CRC32();
        crc.update(out, ENVELOPE_HEADER_BYTES, out.length - ENVELOPE_HEADER_BYTES);
        ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN).putInt(8, (int) crc.getValue());
        return out;
    }

    private CachedEntry decodeAndVerifyEnvelope(byte[] bytes) {
        if (bytes.length < ENVELOPE_HEADER_BYTES + 21) {
            throw new IllegalArgumentException("Truncated cache envelope (" + bytes.length + " bytes)");
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        int magic = buf.getInt();
        int version = buf.getInt();
        int expectedCrc = buf.getInt();
        if (magic != ENVELOPE_MAGIC || version != ENVELOPE_VERSION) {
            throw new IllegalArgumentException("Invalid envelope header: magic=0x"
                    + Integer.toHexString(magic) + ", version=" + version);
        }

        CRC32 crc = new CRC32();
        crc.update(bytes, ENVELOPE_HEADER_BYTES, bytes.length - ENVELOPE_HEADER_BYTES);
        if ((int) crc.getValue() != expectedCrc) {
            throw new IllegalArgumentException("CRC32 mismatch on cached texture envelope");
        }

        int width = buf.getInt();
        int height = buf.getInt();
        int animFrames = buf.getInt();
        int colorLen = buf.getInt();
        if (colorLen <= 0 || colorLen > buf.remaining()) {
            throw new IllegalArgumentException("Invalid colorKtx2 length: " + colorLen);
        }
        byte[] colorKtx2 = new byte[colorLen];
        buf.get(colorKtx2);
        verifyKtx2Dimensions(colorKtx2, width, height, animFrames, "color");

        int alphaLen = buf.getInt();
        if (alphaLen < 0 || alphaLen > buf.remaining()) {
            throw new IllegalArgumentException("Invalid alphaKtx2 length: " + alphaLen);
        }
        byte[] alphaKtx2 = null;
        if (alphaLen > 0) {
            alphaKtx2 = new byte[alphaLen];
            buf.get(alphaKtx2);
            verifyKtx2Dimensions(alphaKtx2, width, height, animFrames, "alpha");
        }

        byte hasMask = buf.get();
        BakedMacroMask macroMask = null;
        if (hasMask == 1) {
            int gridW = buf.getInt();
            int gridH = buf.getInt();
            int cellSize = buf.getInt();
            int maxMip = buf.getInt();
            int wordCount = buf.getInt();
            if (wordCount < 0 || wordCount * 4L > buf.remaining()) {
                throw new IllegalArgumentException("Invalid macro mask word count: " + wordCount);
            }
            int[] words = new int[wordCount];
            for (int i = 0; i < wordCount; i++) {
                words[i] = buf.getInt();
            }
            macroMask = new BakedMacroMask(gridW, gridH, cellSize, maxMip, words);
        } else if (hasMask != 0) {
            throw new IllegalArgumentException("Invalid hasMacroMask flag: " + hasMask);
        }

        if (buf.hasRemaining()) {
            throw new IllegalArgumentException("Unexpected trailing bytes in cache envelope: " + buf.remaining());
        }
        return new CachedEntry(width, height, animFrames, colorKtx2, alphaKtx2, macroMask);
    }

    private static void verifyKtx2Dimensions(byte[] ktx2, int width, int height, int animFrames, String kind) {
        Ktx2HeaderInfo info = Ktx2TextureCodec.inspectHeader(ktx2);
        if (info.baseWidth() != width || info.baseHeight() != height || info.layerCount() != animFrames) {
            throw new IllegalArgumentException(
                    "KTX2 " + kind + " header mismatch: expected " + width + "x" + height + "x" + animFrames
                            + ", got " + info.baseWidth() + "x" + info.baseHeight() + "x" + info.layerCount());
        }
    }

    private void loadStateIfPresent() {
        Path genFile = packScopeDir.resolve(GENERATION_FILE);
        if (Files.isRegularFile(genFile)) {
            try {
                currentLaunchGeneration = Math.max(0, Integer.parseInt(Files.readString(genFile).trim()));
            } catch (IOException | NumberFormatException _) {
                currentLaunchGeneration = 0;
            }
        }
        Path manifestFile = packScopeDir.resolve(MANIFEST_FILE);
        if (Files.isRegularFile(manifestFile)) {
            try {
                for (String line : Files.readAllLines(manifestFile, StandardCharsets.UTF_8)) {
                    int eq = line.indexOf('=');
                    if (eq > 0 && eq < line.length() - 1) {
                        String key = line.substring(0, eq).trim();
                        int gen = Integer.parseInt(line.substring(eq + 1).trim());
                        lastSeenLaunch.putIfAbsent(key, gen);
                    }
                }
            } catch (IOException | NumberFormatException e) {
                LOGGER.warn("Ignoring malformed cache manifest {}: {}", manifestFile, e.getMessage());
            }
        }
    }

    private void persistManifest() {
        try {
            Files.createDirectories(packScopeDir);
            StringBuilder sb = new StringBuilder(lastSeenLaunch.size() * 72);
            for (Map.Entry<String, Integer> entry : lastSeenLaunch.entrySet()) {
                sb.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
            }
            atomicWriteBytes(packScopeDir.resolve(MANIFEST_FILE), sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            LOGGER.warn("Failed to persist cache manifest in {}: {}", packScopeDir, e.getMessage());
        }
    }

    private static void atomicWriteBytes(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp." + UUID.randomUUID());
        Files.write(tmp, bytes);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException _) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            deleteQuietly(tmp);
        }
    }

    private static boolean deleteQuietly(Path path) {
        try {
            return Files.deleteIfExists(path);
        } catch (IOException _) {
            return false;
        }
    }

    private static void updateLengthPrefixed(MessageDigest md, byte[] data) {
        ByteBuffer lenBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.length);
        md.update(lenBuf.array());
        md.update(data);
    }

    private static void validateCacheKey(String cacheKey) {
        Objects.requireNonNull(cacheKey, "cacheKey");
        if (cacheKey.length() != 64) {
            throw new IllegalArgumentException("Expected 64-char SHA-256 hex cacheKey, got length " + cacheKey.length());
        }
        for (int i = 0; i < 64; i++) {
            char c = cacheKey.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                throw new IllegalArgumentException("Invalid non-hex char in cacheKey: " + cacheKey);
            }
        }
    }

    private static String sanitizeScope(String scope) {
        StringBuilder sb = new StringBuilder(scope.length());
        for (int i = 0; i < scope.length(); i++) {
            char c = scope.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String sanitized = sb.toString();
        return sanitized.isEmpty() ? "default" : sanitized;
    }
}
