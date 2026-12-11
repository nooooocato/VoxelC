package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.VclodCodec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Package-private in-memory region and world-scope state models backing {@link VclodRegionDiskCache}.
 */
final class VclodRegionScopeState {

    record SectionLodKey(long sectionKey, byte lodLevel) {
    }

    static final class RegionRamState {
        final int regionX;
        final int regionZ;
        final long regionKey;
        final Object stateLock = new Object();
        final Object ioMonitor = new Object();
        final ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry> byKey = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry>> byColumn =
                new ConcurrentHashMap<>();
        final AtomicBoolean loadQueued = new AtomicBoolean(false);
        volatile boolean loadedFromDisk;
        volatile boolean hasPreExistingDiskData;
        volatile boolean dirty;
        long firstDirtyNanos;
        int estimatedDirtyBytes;
        long writeVersion;
        volatile Integer lastFlushedCrc;
        volatile long lastFlushedDiskBytes;

        RegionRamState(int regionX, int regionZ, long regionKey) {
            this.regionX = regionX;
            this.regionZ = regionZ;
            this.regionKey = regionKey;
        }
    }

    final String scopeId;
    final Path cacheDir;
    volatile long resourcePackHash;
    volatile VclodCodec.MaterialKeyLookup keyLookup;
    volatile VclodCodec.MaterialIdResolver idResolver;
    final Set<Long> knownRegionKeys = ConcurrentHashMap.newKeySet();
    final ConcurrentHashMap<Long, RegionRamState> regions = new ConcurrentHashMap<>();
    final Set<Long> dirtyRegionKeys = ConcurrentHashMap.newKeySet();
    volatile boolean dirCreated;

    VclodRegionScopeState(
            String scopeId,
            Path cacheDir,
            long resourcePackHash,
            VclodCodec.MaterialKeyLookup keyLookup,
            VclodCodec.MaterialIdResolver idResolver
    ) {
        this.scopeId = scopeId;
        this.cacheDir = cacheDir;
        this.resourcePackHash = resourcePackHash;
        this.keyLookup = keyLookup;
        this.idResolver = idResolver;
        scanKnownRegionsOnDisk();
    }

    RegionRamState getOrCreateRegion(int rx, int rz, long rKey) {
        return regions.computeIfAbsent(rKey, k -> new RegionRamState(rx, rz, k));
    }

    Path regionPath(int rx, int rz) {
        return cacheDir.resolve("r." + rx + "." + rz + ".vclod");
    }

    private void scanKnownRegionsOnDisk() {
        knownRegionKeys.clear();
        if (!Files.isDirectory(cacheDir)) {
            return;
        }
        dirCreated = true;
        try (Stream<Path> stream = Files.list(cacheDir)) {
            stream.forEach(p -> {
                String name = p.getFileName().toString();
                if (!name.startsWith("r.") || !name.endsWith(".vclod")) {
                    return;
                }
                int secondDot = name.indexOf('.', 2);
                int thirdDot = secondDot > 2 ? name.indexOf('.', secondDot + 1) : -1;
                if (secondDot > 2 && thirdDot == name.length() - 6) {
                    try {
                        int rx = Integer.parseInt(name.substring(2, secondDot));
                        int rz = Integer.parseInt(name.substring(secondDot + 1, thirdDot));
                        knownRegionKeys.add(VclodRegionDiskCache.packRegionKey(rx, rz));
                    } catch (NumberFormatException _) {
                        // Ignore non-region filenames.
                    }
                }
            });
        } catch (IOException _) {
            // Populated dynamically on putEntry / flush.
        }
    }
}
