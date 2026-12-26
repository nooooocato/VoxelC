package dev.voxelc.adapter.world;

import dev.voxelc.core.arena.VmaRegionArena;

/**
 * Pure stateless policy helpers governing when still-loaded or teleport-evicted live chunks must
 * undergo column-atomic {@code LOD 1} archiving ({@code putColumnAtomic}) so no column leaves
 * {@code L0_LIVE} without canonical {@code L1} backing in {@code VclodRegionDiskCache}.
 */
public final class LiveColumnArchivePolicy {

    /** Consumer receiving chunk coordinates {@code (chunkX, chunkZ)}. */
    @FunctionalInterface
    public interface ChunkCoordConsumer {
        void accept(int chunkX, int chunkZ);
    }

    private LiveColumnArchivePolicy() {}

    /**
     * Matches Vanilla {@code ClientChunkCache.calculateStorageRange(int)} ({@code max(2, rd) + 3}).
     */
    public static int calculateClientStorageRadius(int chunkDistance) {
        return Math.max(2, chunkDistance) + 3;
    }

    /**
     * Minimum Chebyshev chunk shift in {@code ClientChunkCache.updateViewCenter} that can push
     * loaded trailing columns outside {@code storage.inRange(cx, cz)} before Vanilla {@code drop()}
     * runs (causing {@code drop()} to return early without {@code ClientLevel.unload()} while
     * {@code queueLightRemoval()} still wipes lighting).
     */
    public static final int VIEW_CENTER_TELEPORT_MIN_CHEB = 1;

    /**
     * Returns {@code true} for any non-zero {@code ClientChunkCache.updateViewCenter} shift so
     * trailing columns leaving {@code storage.inRange(cx, cz)} are archived read-only before {@code
     * viewCenterX/Z} mutates.
     */
    public static boolean shouldArchiveOnViewCenterShift(int prevX, int prevZ, int newX, int newZ) {
        return Math.max(Math.abs(newX - prevX), Math.abs(newZ - prevZ))
                >= VIEW_CENTER_TELEPORT_MIN_CHEB;
    }

    /**
     * Visits every column inside the previous {@code storageRadius} square that falls strictly
     * outside the new {@code storageRadius} square once {@code updateViewCenter(newX, newZ)} writes
     * {@code viewCenterX/Z}, in strict {@code O(shift * storageRadius)} time with zero duplicates.
     */
    public static void forEachOutOfRangeColumnOnViewCenterShift(
            int prevX,
            int prevZ,
            int newX,
            int newZ,
            int storageRadius,
            ChunkCoordConsumer consumer) {
        if (consumer == null
                || storageRadius <= 0
                || !shouldArchiveOnViewCenterShift(prevX, prevZ, newX, newZ)) {
            return;
        }
        int minX = prevX - storageRadius;
        int maxX = prevX + storageRadius;
        int minZ = prevZ - storageRadius;
        int maxZ = prevZ + storageRadius;
        int overlapMinX = Math.max(minX, newX - storageRadius);
        int overlapMaxX = Math.min(maxX, newX + storageRadius);
        int overlapMinZ = Math.max(minZ, newZ - storageRadius);
        int overlapMaxZ = Math.min(maxZ, newZ + storageRadius);
        if (overlapMinX > overlapMaxX || overlapMinZ > overlapMaxZ) {
            for (int cz = minZ; cz <= maxZ; cz++) {
                for (int cx = minX; cx <= maxX; cx++) {
                    consumer.accept(cx, cz);
                }
            }
            return;
        }
        for (int cz = minZ; cz <= maxZ; cz++) {
            for (int cx = minX; cx < overlapMinX; cx++) {
                consumer.accept(cx, cz);
            }
            for (int cx = overlapMaxX + 1; cx <= maxX; cx++) {
                consumer.accept(cx, cz);
            }
        }
        for (int cz = minZ; cz < overlapMinZ; cz++) {
            for (int cx = overlapMinX; cx <= overlapMaxX; cx++) {
                consumer.accept(cx, cz);
            }
        }
        for (int cz = overlapMaxZ + 1; cz <= maxZ; cz++) {
            for (int cx = overlapMinX; cx <= overlapMaxX; cx++) {
                consumer.accept(cx, cz);
            }
        }
    }

    /**
     * Returns {@code true} when a live {@code L0_LIVE} section evicted by retention sweep belongs
     * to a column that still needs column-atomic {@code L1} archiving before {@code L0} leaves
     * VRAM.
     */
    public static boolean shouldArchiveRetentionEvictedColumn(
            boolean horizonEnabled,
            int activeMaxLod,
            VmaRegionArena.EvictionReason reason,
            boolean hasLoadedColumnLod1) {
        return horizonEnabled
                && activeMaxLod > 0
                && reason == VmaRegionArena.EvictionReason.RETENTION_SWEEP
                && !hasLoadedColumnLod1;
    }

    /** Pure decision record for an unloading live chunk column. */
    public record UnloadDisposition(
            boolean archiveColumn, boolean deferGpuUnload, boolean hardEvictNow) {}

    /**
     * Returns {@code true} when an unloading live chunk should be archived column-atomically into
     * {@code VclodRegionDiskCache} (preserving {@code L1} even across long teleports {@code >
     * horizon}).
     */
    public static boolean shouldArchiveUnloadingColumn(boolean horizonEnabled, int activeMaxLod) {
        return horizonEnabled && activeMaxLod > 0;
    }

    /**
     * Classifies side effects for an unloading live chunk column, separating canonical {@code L1}
     * RAM archival (which must run before Minecraft destroys the {@code LevelChunk} even during
     * streaming freeze) from GPU/cut-set eviction (which stays deferred while frozen).
     */
    public static UnloadDisposition classifyUnloadingColumn(
            boolean streamingFrozen, boolean horizonEnabled, int activeMaxLod) {
        boolean archive = shouldArchiveUnloadingColumn(horizonEnabled, activeMaxLod);
        if (streamingFrozen) {
            return new UnloadDisposition(archive, true, false);
        }
        return new UnloadDisposition(archive, false, !archive);
    }
}
