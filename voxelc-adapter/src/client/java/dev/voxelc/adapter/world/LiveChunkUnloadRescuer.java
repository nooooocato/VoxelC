package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.VclodCodec;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Lightweight, Render-Thread budget-guarded {@code LOD 1} archive rescuer invoked when Vanilla
 * unloads a live chunk inside the active horizon whose column was shed by {@code LANE_CODEC}
 * backpressure or never archived yet.
 *
 * <p>Unlike the retired legacy {@code VclodHorizonStreamer}, this rescuer NEVER submits independent
 * horizon GPU jobs or bypasses {@link RadialHorizonQuadtreeStreamer}. It strictly archives
 * canonical {@code LOD 1} into {@link VclodRegionDiskCache} via {@code LANE_CODEC}, which emits
 * a dirty-tile notification that wakes the single-owner radial quadtree on the next frame.
 */
public final class LiveChunkUnloadRescuer {

    /**
     * Maximum Render-Thread capture time per frame ({@code 1.50 ms/f}) for unload archive rescue.
     * Consumes {@code 0 us} during normal play or pre-baked fly-bys, while giving Spectator-speed
     * flight enough headroom to rescue 15-25 unarchived chunks/frame without leaving holes.
     */
    public static final long UNLOAD_CAPTURE_BUDGET_NANOS = 1_500_000L;

    @FunctionalInterface
    interface SectionAirPredicate {
        boolean isAir(int sectionIndex);
    }

    @FunctionalInterface
    interface SectionSnapshotCapturer {
        CowSectionSnapshot capture(int sy);
    }

    @FunctionalInterface
    interface Lod1ArchiveSubmitter {
        void submit(long vclodSectionKey, CowSectionSnapshot snapshot);
    }

    private long budgetFrameIndex = Long.MIN_VALUE;
    private long budgetConsumedNanos;

    /** Resets the per-frame Render-Thread unload capture budget once per frame. */
    public void beginFrame(long frameIndex) {
        if (this.budgetFrameIndex != frameIndex) {
            this.budgetFrameIndex = frameIndex;
            this.budgetConsumedNanos = 0L;
        }
    }

    boolean hasBudgetRemaining() {
        return budgetConsumedNanos < UNLOAD_CAPTURE_BUDGET_NANOS;
    }

    void recordCaptureNanos(long elapsedNanos) {
        if (elapsedNanos > 0L) {
            budgetConsumedNanos += elapsedNanos;
        }
    }

    /**
     * Returns {@code true} iff unloading live chunk {@code (chunkX, chunkZ)} is NOT already safely
     * backed by persisted cold storage or warm RAM {@code LOD 1} data and therefore needs a
     * rescue {@code LOD 1} archive capture before Vanilla discards the {@link LevelChunk}.
     */
    public static boolean needsArchiveRescue(VclodRegionDiskCache diskCache, int chunkX, int chunkZ) {
        if (diskCache == null) {
            return false;
        }
        int rx = chunkX >> VclodRegionDiskCache.REGION_SHIFT;
        int rz = chunkZ >> VclodRegionDiskCache.REGION_SHIFT;
        if (diskCache.hasPersistedRegion(rx, rz)) {
            if (!diskCache.isRegionLoadedInRam(rx, rz)) {
                return false;
            }
            return !diskCache.hasLoadedColumnLod1Data(chunkX, chunkZ);
        }
        if (diskCache.hasRegionData(rx, rz) && diskCache.isRegionLoadedInRam(rx, rz)
                && diskCache.hasLoadedColumnLod1Data(chunkX, chunkZ)) {
            return false;
        }
        return true;
    }

    /**
     * Rescues missing {@code LOD 1} sections for an unloading live chunk into {@code diskCache}
     * via bounded {@code LANE_CODEC} tasks, respecting the {@code 0.30 ms/f} Render-Thread cap.
     *
     * @return number of section archive tasks submitted
     */
    public int rescueUnloadingChunk(
            ClientLevel level,
            LevelChunk chunk,
            TerrainCoordinator coordinator,
            ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache) {
        if (level == null || chunk == null || coordinator == null || assetContext == null || diskCache == null) {
            return 0;
        }
        int cx = chunk.getPos().x();
        int cz = chunk.getPos().z();
        if (!needsArchiveRescue(diskCache, cx, cz)) {
            int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
            int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
            if (diskCache.hasPersistedRegion(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
                diskCache.requestAsyncLod1RegionLoad(rx, rz);
            }
            return 0;
        }
        if (!hasBudgetRemaining() || coordinator.queuedCodecTaskCount() >= TerrainCoordinator.MAX_QUEUED_CODEC_TASKS) {
            return 0;
        }
        if (!CowSectionStreamDriver.isColumnLightReady(level, cx, cz)) {
            return 0;
        }
        var descriptors = assetContext.blockStateDescriptors();
        if (descriptors == null) {
            return 0;
        }
        LevelChunkSection[] sections = chunk.getSections();
        int levelMinSecY = level.getMinSectionY();
        long epoch = coordinator.worldEpoch();
        return rescueUnloadingChunk(
                cx, cz, levelMinSecY, sections.length,
                idx -> sections[idx] == null || sections[idx].hasOnlyAir(),
                sy -> CowSectionSnapshot.captureForLod(level, chunk, cx, sy, cz, (byte) 1, epoch, 0L),
                (vclodKey, snap) -> {
                    CowSectionStreamDriver.scheduleLiveLod1Archive(
                            coordinator, epoch, vclodKey, false, snap, descriptors, diskCache);
                    snap.release();
                },
                diskCache);
    }

    int rescueUnloadingChunk(
            int cx,
            int cz,
            int levelMinSecY,
            int sectionCount,
            SectionAirPredicate isSectionAir,
            SectionSnapshotCapturer snapshotCapturer,
            Lod1ArchiveSubmitter archiveSubmitter,
            VclodRegionDiskCache diskCache) {
        if (!needsArchiveRescue(diskCache, cx, cz) || !hasBudgetRemaining()) {
            return 0;
        }
        int submitted = 0;
        for (int i = sectionCount - 1; i >= 0; i--) {
            if (isSectionAir.isAir(i)) {
                continue;
            }
            int sy = levelMinSecY + i;
            long vclodKey = VclodCodec.packV4SectionKey(cx, sy, cz);
            if (diskCache.findSectionInRam(vclodKey, (byte) 1) != null) {
                continue;
            }
            if (!hasBudgetRemaining()) {
                break;
            }
            long capStart = System.nanoTime();
            CowSectionSnapshot snapshot = snapshotCapturer.capture(sy);
            recordCaptureNanos(System.nanoTime() - capStart);
            if (snapshot != null && !snapshot.centerOnlyAir()) {
                archiveSubmitter.submit(vclodKey, snapshot);
                submitted++;
            } else if (snapshot != null) {
                snapshot.release();
            }
        }
        return submitted;
    }
}
