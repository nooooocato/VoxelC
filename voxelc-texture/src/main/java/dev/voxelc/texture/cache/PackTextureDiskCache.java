package dev.voxelc.texture.cache;

import dev.voxelc.texture.codec.Ktx2HeaderInfo;
import dev.voxelc.texture.codec.Ktx2TextureCodec;
import dev.voxelc.texture.mask.BakedMacroMask;
import dev.voxelc.texture.rule.ResolvedTextureRule;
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
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * GPU-agnostic, pack-scoped persistent disk cache storing standard, directly inspectable Khronos
 * {@code .ktx2} files mirroring original resource-pack paths ({@code
 * <namespace>/<path>_<hash8>.ktx2} and optional {@code ..._<hash8>_alpha.ktx2}).
 *
 * <p>Key properties:
 *
 * <ul>
 *   <li>Zero proprietary wrapper containers: every cached color and alpha file is a raw, valid
 *       {@code .ktx2} file inspectable with standard KTX/BasisU/RenderDoc tools so resource-pack
 *       authors can compare compression profiles and quality levels directly against source PNGs.
 *   <li>Content-addressed via {@code SHA-256(rawImageBytes + mcmetaBytes + effectiveRuleConfig +
 *       encoderVersion)} with zero GPU-specific state so caches transfer across desktop ({@code
 *       BC7/BC4}) and mobile ({@code ASTC/EAC}) devices without re-encoding.
 *   <li>Integrity verified on every read via per-file CRC32 + KTX2 header inspection recorded in a
 *       single lightweight {@code index.txt}; corrupted {@code .ktx2} files are discarded
 *       automatically for transparent self-healing re-encode.
 *   <li>Bounded via content-hash invalidation, launch-generation orphan GC ({@link
 *       #pruneOrphans(int)}), and explicit {@link #clearCache()}.
 * </ul>
 */
public final class PackTextureDiskCache {

    private static final Logger LOGGER = LoggerFactory.getLogger(PackTextureDiskCache.class);
    private static final String KTX2_SUFFIX = ".ktx2";
    private static final String ALPHA_KTX2_SUFFIX = "_alpha.ktx2";
    private static final String LEGACY_VCTEX_SUFFIX = ".vctex";
    private static final String GENERATION_FILE = "generation.txt";
    private static final String INDEX_FILE = "index.txt";
    private static final String LEGACY_MANIFEST_FILE = "usage-manifest.txt";
    private static final int SHORT_HASH_LEN = 8;

    /** Decoded cached payload returned on cache hit. */
    public record CachedEntry(
            int width,
            int height,
            int animFrames,
            byte[] colorKtx2,
            byte[] alphaKtx2,
            BakedMacroMask macroMask) {}

    /**
     * Cached entry resolved directly from a compressed-PNG {@code sourceKey} without decoding
     * pixels.
     *
     * @param cacheKey content-addressed KTX2 cache key
     * @param isCutout whether the sprite uses cutout alpha profile
     * @param entry loaded and CRC32-verified cached KTX2 payload
     */
    public record SourceCachedEntry(String cacheKey, boolean isCutout, CachedEntry entry) {}

    /**
     * Lightweight O(1) in-memory {@code index.txt} hit without eagerly reading {@code .ktx2} files
     * from disk.
     *
     * @param cacheKey content-addressed KTX2 cache key
     * @param width single animation frame width in texels
     * @param height single animation frame height in texels
     * @param animFrames animation frame count
     * @param isCutout whether the sprite uses cutout alpha profile
     * @param macroMask pre-baked 16x16 cutout macro mask
     */
    public record SourceIndexHit(
            String cacheKey,
            int width,
            int height,
            int animFrames,
            boolean isCutout,
            BakedMacroMask macroMask) {}

    private record IndexRecord(
            String cacheKey,
            String colorRelPath,
            int width,
            int height,
            int animFrames,
            long colorCrc32,
            String alphaRelPath,
            long alphaCrc32,
            BakedMacroMask macroMask,
            int lastSeenLaunch,
            Set<String> sourceKeys,
            boolean isCutout) {
        IndexRecord {
            sourceKeys =
                    sourceKeys == null || sourceKeys.isEmpty() ? Set.of() : Set.copyOf(sourceKeys);
        }

        IndexRecord withLastSeen(int launchGen) {
            return new IndexRecord(
                    cacheKey,
                    colorRelPath,
                    width,
                    height,
                    animFrames,
                    colorCrc32,
                    alphaRelPath,
                    alphaCrc32,
                    macroMask,
                    launchGen,
                    sourceKeys,
                    isCutout);
        }

        IndexRecord withAddedSourceKey(String newSourceKey, boolean cutoutFlag) {
            if (newSourceKey == null || newSourceKey.isEmpty()) {
                return this;
            }
            if (sourceKeys.contains(newSourceKey) && isCutout == cutoutFlag) {
                return this;
            }
            Set<String> merged = new LinkedHashSet<>(sourceKeys);
            merged.add(newSourceKey);
            return new IndexRecord(
                    cacheKey,
                    colorRelPath,
                    width,
                    height,
                    animFrames,
                    colorCrc32,
                    alphaRelPath,
                    alphaCrc32,
                    macroMask,
                    lastSeenLaunch,
                    merged,
                    cutoutFlag);
        }

        boolean hasAlpha() {
            return alphaRelPath != null && !alphaRelPath.isEmpty();
        }

        boolean hasSourceKeys() {
            return !sourceKeys.isEmpty();
        }
    }

    private final Path packScopeDir;
    private final Map<String, IndexRecord> indexByKey = new ConcurrentHashMap<>();
    private final Map<String, String> cacheKeyBySourceKey = new ConcurrentHashMap<>();
    private volatile int currentLaunchGeneration;

    /**
     * Opens or initializes a pack-scoped disk cache directory under {@code cacheRoot /
     * sanitized(packScope)}.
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
        this.packScopeDir = cacheRoot.resolve(sanitizeSegment(packScope)).normalize();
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

    /** Computes the 100% GPU-agnostic 64-character hex SHA-256 cache key for a sprite. */
    public static String computeCacheKey(
            int width,
            int height,
            int animFrames,
            boolean isCutout,
            byte[] rawImageBytes,
            byte[] mcmetaBytes,
            ResolvedTextureRule effectiveRule,
            String encoderVersion) {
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
            updateLengthPrefixed(
                    md, effectiveRule.canonicalFingerprint().getBytes(StandardCharsets.UTF_8));
            updateLengthPrefixed(md, encoderVersion.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable", e);
        }
    }

    /**
     * Computes a 64-char SHA-256 lookup key directly from compressed PNG stream bytes, optional
     * {@code .mcmeta} bytes, and both opaque/cutout resolved rule fingerprints so warm reloads can
     * query {@code index.txt} without invoking {@code ImageIO.read} or decoding RGBA pixels.
     */
    public static String computeCompressedSourceKey(
            String spriteKey,
            int frameWidth,
            int frameHeight,
            int animFrames,
            byte[] compressedPngBytes,
            byte[] mcmetaBytes,
            ResolvedTextureRule opaqueRule,
            ResolvedTextureRule cutoutRule,
            String encoderVersion) {
        Objects.requireNonNull(spriteKey, "spriteKey");
        Objects.requireNonNull(compressedPngBytes, "compressedPngBytes");
        Objects.requireNonNull(opaqueRule, "opaqueRule");
        Objects.requireNonNull(cutoutRule, "cutoutRule");
        Objects.requireNonNull(encoderVersion, "encoderVersion");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            ByteBuffer meta = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
            meta.putInt(frameWidth);
            meta.putInt(frameHeight);
            meta.putInt(animFrames);
            meta.putInt(compressedPngBytes.length);
            md.update(meta.array());
            updateLengthPrefixed(md, spriteKey.getBytes(StandardCharsets.UTF_8));
            md.update(compressedPngBytes);

            byte[] mcmeta = (mcmetaBytes == null) ? new byte[0] : mcmetaBytes;
            updateLengthPrefixed(md, mcmeta);
            updateLengthPrefixed(
                    md, opaqueRule.canonicalFingerprint().getBytes(StandardCharsets.UTF_8));
            updateLengthPrefixed(
                    md, cutoutRule.canonicalFingerprint().getBytes(StandardCharsets.UTF_8));
            updateLengthPrefixed(md, encoderVersion.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable", e);
        }
    }

    /**
     * Returns the on-disk color {@code .ktx2} path for a known or hash-addressed {@code cacheKey}.
     */
    public Path entryPath(String cacheKey) {
        validateCacheKey(cacheKey);
        IndexRecord rec = indexByKey.get(cacheKey);
        if (rec != null) {
            return resolveSafeRelative(rec.colorRelPath());
        }
        return resolveSafeRelative(buildColorRelPath(null, cacheKey));
    }

    /**
     * Returns the on-disk color {@code .ktx2} path mirroring {@code spriteKey} with short hash
     * suffix.
     */
    public Path entryPath(String spriteKey, String cacheKey) {
        validateCacheKey(cacheKey);
        return resolveSafeRelative(buildColorRelPath(spriteKey, cacheKey));
    }

    /**
     * Returns the on-disk standalone alpha {@code _alpha.ktx2} path mirroring {@code spriteKey}.
     */
    public Path alphaEntryPath(String spriteKey, String cacheKey) {
        validateCacheKey(cacheKey);
        return resolveSafeRelative(buildAlphaRelPath(spriteKey, cacheKey));
    }

    /**
     * Advances the persistent launch counter for this pack scope so {@link #pruneOrphans(int)} can
     * accurately identify entries unreferenced across {@code N} launches.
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
            LOGGER.warn(
                    "Failed to persist cache launch generation in {}: {}",
                    packScopeDir,
                    e.getMessage());
        }
        return currentLaunchGeneration;
    }

    /** Marks {@code cacheKey} as referenced during the current launch. */
    public void markUsed(String cacheKey) {
        validateCacheKey(cacheKey);
        indexByKey.computeIfPresent(
                cacheKey, (_, rec) -> rec.withLastSeen(currentLaunchGeneration));
    }

    /**
     * Persists the current in-memory index and launch-usage metadata to disk without pruning
     * entries.
     */
    public synchronized void flushManifest() {
        persistIndex();
    }

    /** Reads and validates a cached {@code .ktx2} entry by {@code cacheKey}. */
    public Optional<CachedEntry> read(String cacheKey) {
        return read(null, cacheKey);
    }

    /**
     * Fast O(1) in-memory {@code index.txt} lookup by compressed-PNG {@code sourceKey} with zero
     * per-file disk I/O during resource reload; callers load and CRC32-verify the {@code .ktx2}
     * payload lazily via {@link #read(String, String)} when promoting the sprite to VRAM.
     */
    public Optional<SourceIndexHit> lookupSourceIndex(String sourceKey) {
        IndexRecord rec = resolveSourceRecord(sourceKey);
        if (rec == null) {
            return Optional.empty();
        }
        markUsed(rec.cacheKey());
        return Optional.of(
                new SourceIndexHit(
                        rec.cacheKey(),
                        rec.width(),
                        rec.height(),
                        rec.animFrames(),
                        rec.isCutout(),
                        rec.macroMask()));
    }

    /**
     * Queries {@code index.txt} directly by compressed-PNG {@code sourceKey}, validating CRC32 and
     * KTX2 headers on hit without requiring decoded RGBA pixels.
     */
    public Optional<SourceCachedEntry> readBySourceKey(String spriteKey, String sourceKey) {
        IndexRecord rec = resolveSourceRecord(sourceKey);
        if (rec == null) {
            return Optional.empty();
        }
        Optional<CachedEntry> entry = read(spriteKey, rec.cacheKey());
        if (entry.isEmpty()) {
            cacheKeyBySourceKey.remove(sourceKey, rec.cacheKey());
            return Optional.empty();
        }
        return Optional.of(new SourceCachedEntry(rec.cacheKey(), rec.isCutout(), entry.get()));
    }

    private IndexRecord resolveSourceRecord(String sourceKey) {
        validateCacheKey(sourceKey);
        String cacheKey = cacheKeyBySourceKey.get(sourceKey);
        if (cacheKey == null) {
            return null;
        }
        IndexRecord rec = indexByKey.get(cacheKey);
        if (rec == null) {
            cacheKeyBySourceKey.remove(sourceKey, cacheKey);
        }
        return rec;
    }

    /**
     * Associates a compressed-PNG {@code sourceKey} with an existing cached {@code cacheKey}
     * (unioning aliases).
     */
    public void bindSourceKey(String cacheKey, String sourceKey, boolean isCutout) {
        if (sourceKey == null || sourceKey.isEmpty()) {
            return;
        }
        validateCacheKey(cacheKey);
        validateCacheKey(sourceKey);
        IndexRecord updated =
                indexByKey.computeIfPresent(
                        cacheKey, (_, rec) -> rec.withAddedSourceKey(sourceKey, isCutout));
        if (updated != null) {
            cacheKeyBySourceKey.put(sourceKey, cacheKey);
        }
    }

    /**
     * Reads and validates a cached standard {@code .ktx2} entry by {@code (spriteKey, cacheKey)},
     * verifying per-file CRC32 checksums and KTX2 headers. Corrupted files are deleted
     * automatically and reported as a cache miss for transparent self-healing re-encode.
     */
    public Optional<CachedEntry> read(String spriteKey, String cacheKey) {
        validateCacheKey(cacheKey);
        IndexRecord rec = indexByKey.get(cacheKey);
        if (rec == null) {
            return Optional.empty();
        }
        Path colorPath = resolveSafeRelative(rec.colorRelPath());
        Path alphaPath = rec.hasAlpha() ? resolveSafeRelative(rec.alphaRelPath()) : null;
        try {
            byte[] colorKtx2 = Files.readAllBytes(colorPath);
            if (crc32(colorKtx2) != rec.colorCrc32()) {
                throw new IllegalArgumentException("CRC32 mismatch on cached color KTX2");
            }
            verifyKtx2Dimensions(colorKtx2, rec.width(), rec.height(), rec.animFrames(), "color");

            byte[] alphaKtx2 = null;
            if (alphaPath != null) {
                alphaKtx2 = Files.readAllBytes(alphaPath);
                if (crc32(alphaKtx2) != rec.alphaCrc32()) {
                    throw new IllegalArgumentException("CRC32 mismatch on cached alpha KTX2");
                }
                verifyKtx2Dimensions(
                        alphaKtx2, rec.width(), rec.height(), rec.animFrames(), "alpha");
            }

            markUsed(cacheKey);
            return Optional.of(
                    new CachedEntry(
                            rec.width(),
                            rec.height(),
                            rec.animFrames(),
                            colorKtx2,
                            alphaKtx2,
                            rec.macroMask()));
        } catch (IllegalArgumentException | IOException e) {
            LOGGER.warn(
                    "Discarding corrupted KTX2 cache entry {}: {}",
                    colorPath.getFileName(),
                    e.getMessage());
            discardCorruptEntry(cacheKey, colorPath, alphaPath);
            return Optional.empty();
        }
    }

    /** Persists a compiled entry as pure {@code .ktx2} files under hash-addressed fallback path. */
    public void write(String cacheKey, CachedEntry entry) {
        write(null, cacheKey, entry);
    }

    /**
     * Persists a compiled entry atomically as pure standard {@code .ktx2} file(s) mirroring {@code
     * spriteKey} (with short hash suffix) and records its CRC32 + metadata in memory.
     */
    public void write(String spriteKey, String cacheKey, CachedEntry entry) {
        write(spriteKey, cacheKey, "", entry.alphaKtx2() != null, entry);
    }

    /**
     * Persists a compiled entry atomically along with an optional compressed-PNG {@code sourceKey}
     * and cutout flag so subsequent reloads can hit {@code index.txt} without decoding source PNGs.
     */
    public void write(
            String spriteKey,
            String cacheKey,
            String sourceKey,
            boolean isCutout,
            CachedEntry entry) {
        validateCacheKey(cacheKey);
        String normalizedSourceKey = (sourceKey == null || sourceKey.isEmpty()) ? "" : sourceKey;
        if (!normalizedSourceKey.isEmpty()) {
            validateCacheKey(normalizedSourceKey);
        }
        Objects.requireNonNull(entry, "entry");
        byte[] colorKtx2 = Objects.requireNonNull(entry.colorKtx2(), "colorKtx2");
        byte[] alphaKtx2 = entry.alphaKtx2();

        String colorRel = buildColorRelPath(spriteKey, cacheKey);
        Path colorPath = resolveSafeRelative(colorRel);
        String alphaRel =
                (alphaKtx2 != null && alphaKtx2.length > 0)
                        ? buildAlphaRelPath(spriteKey, cacheKey)
                        : "";
        Path alphaPath = alphaRel.isEmpty() ? null : resolveSafeRelative(alphaRel);

        try {
            Files.createDirectories(colorPath.getParent());
            atomicWriteBytes(colorPath, colorKtx2);
            long alphaCrc = 0L;
            if (alphaPath != null) {
                atomicWriteBytes(alphaPath, alphaKtx2);
                alphaCrc = crc32(alphaKtx2);
            }
            long colorCrc = crc32(colorKtx2);
            long finalAlphaCrc = alphaCrc;
            IndexRecord updated =
                    indexByKey.compute(
                            cacheKey,
                            (_, existing) -> {
                                Set<String> mergedSources = new LinkedHashSet<>();
                                if (existing != null && existing.hasSourceKeys()) {
                                    mergedSources.addAll(existing.sourceKeys());
                                }
                                if (!normalizedSourceKey.isEmpty()) {
                                    mergedSources.add(normalizedSourceKey);
                                }
                                return new IndexRecord(
                                        cacheKey,
                                        colorRel,
                                        entry.width(),
                                        entry.height(),
                                        entry.animFrames(),
                                        colorCrc,
                                        alphaRel,
                                        finalAlphaCrc,
                                        entry.macroMask(),
                                        currentLaunchGeneration,
                                        mergedSources,
                                        isCutout);
                            });
            for (String sk : updated.sourceKeys()) {
                cacheKeyBySourceKey.put(sk, cacheKey);
            }
        } catch (IOException e) {
            LOGGER.warn(
                    "Failed to write KTX2 cache entry {}: {}",
                    colorPath.getFileName(),
                    e.getMessage());
        }
    }

    /**
     * Prunes cached {@code .ktx2} files unreferenced for at least {@code maxUnreferencedLaunches}
     * launches, cleans up stray/legacy {@code .vctex} files, and persists {@code index.txt}.
     *
     * @param maxUnreferencedLaunches minimum launch age before an unreferenced entry is deleted
     *     ({@code >= 1})
     * @return number of pruned sprite entries
     */
    public synchronized int pruneOrphans(int maxUnreferencedLaunches) {
        if (maxUnreferencedLaunches < 1) {
            throw new IllegalArgumentException(
                    "maxUnreferencedLaunches must be >= 1, got " + maxUnreferencedLaunches);
        }
        int pruned = 0;
        Set<Path> activeFiles = new HashSet<>(indexByKey.size() * 2);
        for (IndexRecord rec : List.copyOf(indexByKey.values())) {
            Path colorPath = resolveSafeRelative(rec.colorRelPath());
            Path alphaPath = rec.hasAlpha() ? resolveSafeRelative(rec.alphaRelPath()) : null;
            if (currentLaunchGeneration - rec.lastSeenLaunch() >= maxUnreferencedLaunches) {
                boolean deleted = deleteQuietly(colorPath);
                if (alphaPath != null) {
                    deleteQuietly(alphaPath);
                }
                indexByKey.remove(rec.cacheKey(), rec);
                for (String sk : rec.sourceKeys()) {
                    cacheKeyBySourceKey.remove(sk, rec.cacheKey());
                }
                if (deleted) {
                    pruned++;
                }
            } else {
                activeFiles.add(colorPath);
                if (alphaPath != null) {
                    activeFiles.add(alphaPath);
                }
            }
        }

        cleanupUnreferencedAndLegacyFiles(activeFiles);
        persistIndex();
        return pruned;
    }

    /** Explicitly wipes all cached {@code .ktx2} files and metadata under this pack scope. */
    public synchronized void clearCache() {
        indexByKey.clear();
        cacheKeyBySourceKey.clear();
        if (!Files.isDirectory(packScopeDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(packScopeDir)) {
            List<Path> entries = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path entry : entries) {
                if (!entry.equals(packScopeDir)) {
                    deleteQuietly(entry);
                }
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to clear pack texture cache {}: {}", packScopeDir, e.getMessage());
        }
    }

    private void cleanupUnreferencedAndLegacyFiles(Set<Path> activeFiles) {
        if (!Files.isDirectory(packScopeDir)) {
            return;
        }
        deleteQuietly(packScopeDir.resolve(LEGACY_MANIFEST_FILE));
        try (Stream<Path> walk = Files.walk(packScopeDir)) {
            List<Path> all = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : all) {
                if (p.equals(packScopeDir)) {
                    continue;
                }
                if (Files.isRegularFile(p)) {
                    String name = p.getFileName().toString();
                    boolean isLegacy = name.endsWith(LEGACY_VCTEX_SUFFIX);
                    boolean isStrayKtx2 =
                            name.endsWith(KTX2_SUFFIX) && !activeFiles.contains(p.normalize());
                    if (isLegacy || isStrayKtx2) {
                        deleteQuietly(p);
                    }
                } else if (Files.isDirectory(p)) {
                    deleteEmptyDirQuietly(p);
                }
            }
        } catch (IOException e) {
            LOGGER.warn(
                    "Failed scanning pack cache directory {}: {}", packScopeDir, e.getMessage());
        }
    }

    private void discardCorruptEntry(String cacheKey, Path colorPath, Path alphaPath) {
        deleteQuietly(colorPath);
        if (alphaPath != null) {
            deleteQuietly(alphaPath);
        }
        IndexRecord removed = indexByKey.remove(cacheKey);
        if (removed != null) {
            for (String sk : removed.sourceKeys()) {
                cacheKeyBySourceKey.remove(sk, cacheKey);
            }
        }
    }

    private static void verifyKtx2Dimensions(
            byte[] ktx2, int width, int height, int animFrames, String kind) {
        Ktx2HeaderInfo info = Ktx2TextureCodec.inspectHeader(ktx2);
        if (info.baseWidth() != width
                || info.baseHeight() != height
                || info.layerCount() != animFrames) {
            throw new IllegalArgumentException(
                    "KTX2 "
                            + kind
                            + " header mismatch: expected "
                            + width
                            + "x"
                            + height
                            + "x"
                            + animFrames
                            + ", got "
                            + info.baseWidth()
                            + "x"
                            + info.baseHeight()
                            + "x"
                            + info.layerCount());
        }
    }

    private void loadStateIfPresent() {
        Path genFile = packScopeDir.resolve(GENERATION_FILE);
        if (Files.isRegularFile(genFile)) {
            try {
                currentLaunchGeneration =
                        Math.max(0, Integer.parseInt(Files.readString(genFile).trim()));
            } catch (IOException | NumberFormatException _) {
                currentLaunchGeneration = 0;
            }
        }
        Path indexFile = packScopeDir.resolve(INDEX_FILE);
        if (Files.isRegularFile(indexFile)) {
            try {
                for (String line : Files.readAllLines(indexFile, StandardCharsets.UTF_8)) {
                    if (line.isBlank() || line.startsWith("#")) {
                        continue;
                    }
                    try {
                        IndexRecord rec = parseIndexLine(line);
                        if (rec != null) {
                            IndexRecord prev = indexByKey.putIfAbsent(rec.cacheKey(), rec);
                            if (prev == null) {
                                for (String sk : rec.sourceKeys()) {
                                    cacheKeyBySourceKey.putIfAbsent(sk, rec.cacheKey());
                                }
                            }
                        }
                    } catch (RuntimeException e) {
                        LOGGER.warn(
                                "Skipping malformed KTX2 cache index line in {}: {}",
                                indexFile,
                                e.getMessage());
                    }
                }
            } catch (IOException e) {
                LOGGER.warn(
                        "Ignoring unreadable KTX2 cache index {}: {}", indexFile, e.getMessage());
            }
        }
    }

    private void persistIndex() {
        try {
            Files.createDirectories(packScopeDir);
            StringBuilder sb = new StringBuilder(Math.max(128, indexByKey.size() * 140));
            sb.append("# VoxelC KTX2 Disk Cache Index v3\n");
            for (IndexRecord rec : indexByKey.values()) {
                appendIndexLine(sb, rec);
            }
            atomicWriteBytes(
                    packScopeDir.resolve(INDEX_FILE),
                    sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            LOGGER.warn(
                    "Failed to persist KTX2 cache index in {}: {}", packScopeDir, e.getMessage());
        }
    }

    private static void appendIndexLine(StringBuilder sb, IndexRecord rec) {
        sb.append(rec.cacheKey())
                .append('\t')
                .append(rec.colorRelPath())
                .append('\t')
                .append(rec.width())
                .append('\t')
                .append(rec.height())
                .append('\t')
                .append(rec.animFrames())
                .append('\t')
                .append(Long.toHexString(rec.colorCrc32()))
                .append('\t')
                .append(rec.hasAlpha() ? rec.alphaRelPath() : "-")
                .append('\t')
                .append(rec.hasAlpha() ? Long.toHexString(rec.alphaCrc32()) : "0")
                .append('\t')
                .append(encodeMacroMask(rec.macroMask()))
                .append('\t')
                .append(rec.lastSeenLaunch())
                .append('\t')
                .append(encodeSourceKeys(rec.sourceKeys()))
                .append('\t')
                .append(rec.isCutout() ? '1' : '0')
                .append('\n');
    }

    private static String encodeSourceKeys(Set<String> sourceKeys) {
        if (sourceKeys == null || sourceKeys.isEmpty()) {
            return "-";
        }
        return String.join(",", sourceKeys);
    }

    private static IndexRecord parseIndexLine(String line) {
        String[] parts = line.split("\t", -1);
        if (parts.length != 10 && parts.length != 12) {
            return null;
        }
        String key = parts[0];
        validateCacheKey(key);
        String colorRel = parts[1];
        int width = Integer.parseInt(parts[2]);
        int height = Integer.parseInt(parts[3]);
        int animFrames = Integer.parseInt(parts[4]);
        long colorCrc = Long.parseUnsignedLong(parts[5], 16);
        String alphaRel = "-".equals(parts[6]) ? "" : parts[6];
        long alphaCrc = Long.parseUnsignedLong(parts[7], 16);
        BakedMacroMask mask = decodeMacroMask(parts[8]);
        int lastSeen = Integer.parseInt(parts[9]);
        Set<String> sourceKeys = new LinkedHashSet<>();
        boolean isCutout = !alphaRel.isEmpty();
        if (parts.length == 12) {
            if (!"-".equals(parts[10]) && !parts[10].isEmpty()) {
                for (String token : parts[10].split(",")) {
                    if (!token.isEmpty()) {
                        validateCacheKey(token);
                        sourceKeys.add(token);
                    }
                }
            }
            isCutout = "1".equals(parts[11]);
        }
        return new IndexRecord(
                key,
                colorRel,
                width,
                height,
                animFrames,
                colorCrc,
                alphaRel,
                alphaCrc,
                mask,
                lastSeen,
                sourceKeys,
                isCutout);
    }

    private static String encodeMacroMask(BakedMacroMask mask) {
        if (mask == null) {
            return "-";
        }
        int[] words = mask.words();
        StringBuilder sb = new StringBuilder(24 + words.length * 9);
        sb.append(mask.gridW())
                .append(',')
                .append(mask.gridH())
                .append(',')
                .append(mask.cellSize())
                .append(',')
                .append(mask.maxMipThreshold());
        for (int word : words) {
            sb.append(',').append(Integer.toHexString(word));
        }
        return sb.toString();
    }

    private static BakedMacroMask decodeMacroMask(String encoded) {
        if (encoded == null || encoded.isEmpty() || "-".equals(encoded)) {
            return null;
        }
        String[] tokens = encoded.split(",");
        if (tokens.length < 4) {
            throw new IllegalArgumentException("Malformed macroMask entry in cache index");
        }
        int gridW = Integer.parseInt(tokens[0]);
        int gridH = Integer.parseInt(tokens[1]);
        int cellSize = Integer.parseInt(tokens[2]);
        int maxMip = Integer.parseInt(tokens[3]);
        int[] words = new int[tokens.length - 4];
        for (int i = 0; i < words.length; i++) {
            words[i] = Integer.parseUnsignedInt(tokens[4 + i], 16);
        }
        return new BakedMacroMask(gridW, gridH, cellSize, maxMip, words);
    }

    private static String buildColorRelPath(String spriteKey, String cacheKey) {
        return buildBaseRelPath(spriteKey, cacheKey) + KTX2_SUFFIX;
    }

    private static String buildAlphaRelPath(String spriteKey, String cacheKey) {
        return buildBaseRelPath(spriteKey, cacheKey) + ALPHA_KTX2_SUFFIX;
    }

    private static String buildBaseRelPath(String spriteKey, String cacheKey) {
        if (spriteKey == null || spriteKey.isBlank()) {
            return "_byhash/" + cacheKey.substring(0, 2) + "/" + cacheKey;
        }
        String trimmed = spriteKey.trim().replace('\\', '/');
        String namespace = "minecraft";
        String pathPart = trimmed;
        int colon = trimmed.indexOf(':');
        if (colon >= 0) {
            namespace = trimmed.substring(0, colon);
            pathPart = trimmed.substring(colon + 1);
        }
        if (pathPart.endsWith(".png")) {
            pathPart = pathPart.substring(0, pathPart.length() - 4);
        }
        StringBuilder rel =
                new StringBuilder(namespace.length() + pathPart.length() + SHORT_HASH_LEN + 4);
        rel.append(sanitizeSegment(namespace));
        String[] segments = pathPart.split("/");
        int appended = 0;
        for (String seg : segments) {
            if (seg.isEmpty()) {
                continue;
            }
            rel.append('/').append(sanitizeSegment(seg));
            appended++;
        }
        if (appended == 0) {
            rel.append("/sprite");
        }
        rel.append('_').append(cacheKey, 0, SHORT_HASH_LEN);
        return rel.toString();
    }

    private Path resolveSafeRelative(String relPath) {
        Path resolved = packScopeDir.resolve(relPath).normalize();
        if (!resolved.startsWith(packScopeDir)) {
            throw new IllegalArgumentException(
                    "Cache path escapes pack scope directory: " + relPath);
        }
        return resolved;
    }

    private static long crc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return crc.getValue();
    }

    private static void atomicWriteBytes(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp." + UUID.randomUUID());
        Files.write(tmp, bytes);
        try {
            Files.move(
                    tmp,
                    target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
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

    private static void deleteEmptyDirQuietly(Path dir) {
        try (Stream<Path> children = Files.list(dir)) {
            if (children.findAny().isEmpty()) {
                Files.deleteIfExists(dir);
            }
        } catch (IOException _) {
            // Ignore non-empty or concurrently modified directory.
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
            throw new IllegalArgumentException(
                    "Expected 64-char SHA-256 hex cacheKey, got length " + cacheKey.length());
        }
        for (int i = 0; i < 64; i++) {
            char c = cacheKey.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                throw new IllegalArgumentException("Invalid non-hex char in cacheKey: " + cacheKey);
            }
        }
    }

    private static String sanitizeSegment(String segment) {
        StringBuilder sb = new StringBuilder(segment.length());
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if ((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-'
                    || c == '.') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String sanitized = sb.toString();
        if (sanitized.isEmpty() || ".".equals(sanitized) || "..".equals(sanitized)) {
            return "_";
        }
        return sanitized;
    }
}
