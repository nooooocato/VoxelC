package dev.voxelc.adapter.world;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.LongConsumer;
import java.util.stream.Stream;

/**
 * Bounded lock-free notification queues connecting {@link VclodRegionDiskCache} I/O workers to
 * {@link RadialHorizonQuadtreeStreamer}, plus stateless legacy-v4 cleanup and shutdown sidecar I/O.
 */
final class VclodEventQueue {

    static final int MAX_RECENT_LOADED_QUEUE = 1024;

    private final ConcurrentLinkedQueue<Long> recentlyLoadedRegionKeys = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> recentlyLoadedSuperNodePageKeys = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> recentlyUpdatedPyramidPageKeys = new ConcurrentLinkedQueue<>();
    private final Set<Long> recentlyUpdatedPyramidPageSet = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Long> recentlyArchivedLod1TileKeys = new ConcurrentLinkedQueue<>();
    private final Set<Long> recentlyArchivedLod1TileSet = ConcurrentHashMap.newKeySet();

    void recordRegionLoaded(long regionKey) {
        if (recentlyLoadedRegionKeys.size() < MAX_RECENT_LOADED_QUEUE) {
            recentlyLoadedRegionKeys.add(regionKey);
        }
    }

    int drainRecentlyLoadedRegions(LongConsumer consumer) {
        return drainSimpleQueue(recentlyLoadedRegionKeys, consumer);
    }

    void recordSuperNodePageLoaded(long packedPageKey) {
        if (recentlyLoadedSuperNodePageKeys.size() < MAX_RECENT_LOADED_QUEUE) {
            recentlyLoadedSuperNodePageKeys.add(packedPageKey);
        }
    }

    int drainRecentlyLoadedSuperNodePages(LongConsumer consumer) {
        return drainSimpleQueue(recentlyLoadedSuperNodePageKeys, consumer);
    }

    void recordPyramidPageUpdated(long pageCoordKey) {
        if (recentlyUpdatedPyramidPageKeys.size() < MAX_RECENT_LOADED_QUEUE
                && recentlyUpdatedPyramidPageSet.add(pageCoordKey)) {
            recentlyUpdatedPyramidPageKeys.add(pageCoordKey);
        }
    }

    int drainRecentlyUpdatedPyramidPages(LongConsumer consumer) {
        return drainDedupQueue(recentlyUpdatedPyramidPageKeys, recentlyUpdatedPyramidPageSet, consumer);
    }

    void recordLod1TileArchived(long tile4Key) {
        if (recentlyArchivedLod1TileKeys.size() < MAX_RECENT_LOADED_QUEUE
                && recentlyArchivedLod1TileSet.add(tile4Key)) {
            recentlyArchivedLod1TileKeys.add(tile4Key);
        }
    }

    int drainRecentlyArchivedLod1Tiles(LongConsumer consumer) {
        return drainDedupQueue(recentlyArchivedLod1TileKeys, recentlyArchivedLod1TileSet, consumer);
    }

    private static int drainSimpleQueue(ConcurrentLinkedQueue<Long> queue, LongConsumer consumer) {
        if (consumer == null) {
            return 0;
        }
        int drained = 0;
        Long key;
        while ((key = queue.poll()) != null) {
            consumer.accept(key);
            drained++;
        }
        return drained;
    }

    private static int drainDedupQueue(
            ConcurrentLinkedQueue<Long> queue, Set<Long> dedupSet, LongConsumer consumer) {
        if (consumer == null) {
            return 0;
        }
        int drained = 0;
        Long key;
        while ((key = queue.poll()) != null) {
            dedupSet.remove(key);
            consumer.accept(key);
            drained++;
        }
        return drained;
    }

    /** Best-effort asynchronous purge of retired legacy {@code r.*.vclod} region files. */
    static void purgeLegacyV4Files(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            stream.forEach(p -> {
                String name = p.getFileName().toString();
                if (name.startsWith("r.") && (name.endsWith(".vclod") || name.endsWith(".vclod.tmp"))) {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException _) {
                        // Best-effort cleanup of retired legacy v4 region files.
                    }
                }
            });
        } catch (IOException _) {
            // Ignore directory listing errors during legacy cleanup.
        }
    }

    /** Writes a best-effort JSON shutdown diagnostics sidecar to {@code baseCacheDir}. */
    static void writeCloseMetricsSidecar(
            Path baseCacheDir, long pid, double elapsedMs,
            long totalBytesWritten, long totalBytesGenerated, long totalDiskWrites, int droppedTail) {
        try {
            Files.createDirectories(baseCacheDir);
            String json = String.format(java.util.Locale.ROOT,
                    "{\"pid\":%d,\"exitFlushMs\":%.3f,\"writtenBytes\":%d,\"generatedBytes\":%d,\"diskWrites\":%d,\"droppedTail\":%d}\n",
                    pid, elapsedMs, totalBytesWritten, totalBytesGenerated, totalDiskWrites, droppedTail);
            Path target = baseCacheDir.resolve("last_close_metrics.json");
            Path tmp = baseCacheDir.resolve("last_close_metrics.json.tmp");
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException _) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception _) {
            // Best-effort diagnostics sidecar; never interrupt shutdown.
        }
    }
}
