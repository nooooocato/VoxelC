package dev.voxelc.adapter.world;

import dev.voxelc.adapter.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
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
     * Maximum Render-Thread capture time per frame ({@code 1.50 ms/f}) for full/deep unload archive rescue.
     * Consumes {@code 0 us} during normal play or pre-baked fly-bys.
     */
    public static final long UNLOAD_CAPTURE_BUDGET_NANOS = 1_500_000L;

    /**
     * Extended Render-Thread safety cap ({@code 4.00 ms/f}) reserved strictly for rescuing the top
     * {@link #GUARANTEED_SURFACE_SECTIONS} non-air surface strata when a high-speed ({@code 90 m/s})
     * cold-flight unload burst exhausts the {@code 1.50 ms} deep budget on earlier chunks.
     */
    static final long SURFACE_RESCUE_BUDGET_NANOS = 4_000_000L;

    /** Top non-air vertical sections ({@code 48 m} surface/canopy/cliff envelope) guaranteed per unloading cold column. */
    static final int GUARANTEED_SURFACE_SECTIONS = 3;

    /**
     * When {@code LANE_CODEC} exceeds 75% capacity under extreme C2ME flight speeds, cap each
     * unloading column to its top {@code 6} non-air sections (surface/canopy/cliffs) so deep caves
     * never displace visible surface terrain into holes.
     */
    static final int MAX_SURFACE_SECTIONS_UNDER_BACKPRESSURE = 6;
    static final int CODEC_BACKPRESSURE_THRESHOLD = (TerrainCoordinator.MAX_QUEUED_CODEC_TASKS * 3) / 4;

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

    @FunctionalInterface
    interface RescueSectionAttempt {
        boolean tryCaptureAndSubmit(long vclodSectionKey, int sy);
    }

    private long budgetFrameIndex = Long.MIN_VALUE;
    private long budgetConsumedNanos;
    private long adaptiveDeepBudgetNanos = UNLOAD_CAPTURE_BUDGET_NANOS;
    private int adaptiveMaxSectionsPerColumn = Integer.MAX_VALUE;
    private boolean adaptiveCapsConfigured;

    /** Resets the per-frame Render-Thread unload capture budget once per frame. */
    public void beginFrame(long frameIndex) {
        if (this.budgetFrameIndex != frameIndex) {
            this.budgetFrameIndex = frameIndex;
            this.budgetConsumedNanos = 0L;
        }
    }

    /** Returns Render-Thread unload rescue capture time consumed so far on the active frame. */
    public long budgetConsumedNanos() {
        return budgetConsumedNanos;
    }

    /** Configures closed-loop deep-strata budget and per-column section cap for the upcoming frame. */
    public void configureAdaptiveCaps(long deepBudgetNanos, int maxSectionsPerColumn) {
        this.adaptiveDeepBudgetNanos = Math.clamp(deepBudgetNanos, 0L, UNLOAD_CAPTURE_BUDGET_NANOS);
        this.adaptiveMaxSectionsPerColumn = Math.max(GUARANTEED_SURFACE_SECTIONS, maxSectionsPerColumn);
        this.adaptiveCapsConfigured = true;
    }

    boolean hasBudgetRemaining() {
        return budgetConsumedNanos < adaptiveDeepBudgetNanos;
    }

    boolean hasSurfaceBudgetRemaining() {
        return budgetConsumedNanos < SURFACE_RESCUE_BUDGET_NANOS;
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
        if (diskCache.hasLod1RegionData(rx, rz) && diskCache.isRegionLoadedInRam(rx, rz)
                && diskCache.hasLoadedColumnLod1Data(chunkX, chunkZ)) {
            return false;
        }
        return true;
    }

    /**
     * Returns {@code true} iff unloading live chunk {@code (chunkX, chunkZ)} may still have
     * unarchived vertical sections requiring section-level rescue. Already-persisted regions
     * skip capture at O(1) cost for any populated column (even when a live sibling edit dirties the
     * region, preventing warm fly-by write amplification), whereas unpersisted cold regions always
     * run section-level rescue so partially archived columns never abandon lower strata into holes.
     */
    public static boolean needsSectionLevelRescue(VclodRegionDiskCache diskCache, int chunkX, int chunkZ) {
        return needsSectionLevelRescue(
                diskCache, chunkX, chunkZ, WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y, true);
    }

    /**
     * Surface-aware overload checking whether the chunk's actual top non-air section ({@code topNonAirSy})
     * is already cached in RAM, preventing underground-only {@code sy <= 0} sections (or buried {@code 0xFF}
     * stubs) from tricking unload rescue into abandoning surface terrain into {@code ZERO_LIGHT_SURFACE} holes.
     */
    public static boolean needsSectionLevelRescue(
            VclodRegionDiskCache diskCache, int chunkX, int chunkZ, int topNonAirSy, boolean hasSkyLight) {
        if (diskCache == null) {
            return false;
        }
        int rx = chunkX >> VclodRegionDiskCache.REGION_SHIFT;
        int rz = chunkZ >> VclodRegionDiskCache.REGION_SHIFT;
        if (diskCache.hasPersistedRegion(rx, rz)) {
            if (!diskCache.isRegionLoadedInRam(rx, rz)) {
                return false;
            }
            if (topNonAirSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                return !diskCache.hasLoadedColumnSectionLod1(chunkX, topNonAirSy, chunkZ);
            }
            return hasSkyLight
                    ? !diskCache.hasLoadedColumnSunlitLod1Data(chunkX, chunkZ)
                    : !diskCache.hasLoadedColumnLod1Data(chunkX, chunkZ);
        }
        return true;
    }

    /**
     * Rescues missing {@code LOD 1} sections for an unloading live chunk into {@code diskCache}
     * via bounded {@code LANE_CODEC} tasks, respecting the {@code 1.50 ms/f} Render-Thread cap.
     */
    public int rescueUnloadingChunk(
            ClientLevel level,
            LevelChunk chunk,
            TerrainCoordinator coordinator,
            ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache) {
        return rescueUnloadingChunk(
                level, chunk, Integer.MIN_VALUE, coordinator, assetContext, diskCache);
    }

    /**
     * Camera-aware overload prioritizing {@code top-2} surface sections and {@code camSecY +/- 3}
     * cavern horizon sections under {@code LANE_CODEC >= 75%} backpressure ({@code <= 1.50 ms/f}).
     */
    public int rescueUnloadingChunk(
            ClientLevel level,
            LevelChunk chunk,
            int camSecY,
            TerrainCoordinator coordinator,
            ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache) {
        if (level == null || chunk == null || coordinator == null || assetContext == null || diskCache == null) {
            return 0;
        }
        int cx = chunk.getPos().x();
        int cz = chunk.getPos().z();
        LevelChunkSection[] sections = chunk.getSections();
        int levelMinSecY = level.getMinSectionY();
        int topNonAirSy = CowSectionStreamDriver.resolveTopNonAirSy(sections, levelMinSecY);
        boolean hasSkyLight = level.dimensionType().hasSkyLight();
        if (!needsSectionLevelRescue(diskCache, cx, cz, topNonAirSy, hasSkyLight)) {
            int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
            int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
            if (diskCache.hasPersistedRegion(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
                diskCache.requestAsyncLod1RegionLoad(rx, rz);
            }
            return 0;
        }
        int queuedCodec = coordinator.queuedCodecTaskCount();
        if (!hasSurfaceBudgetRemaining() || queuedCodec >= TerrainCoordinator.MAX_QUEUED_CODEC_TASKS) {
            return 0;
        }
        FrameLightLayerCache.beginFrame();
        try {
            if (!isColumnSafeForUnloadRescue(level, chunk, cx, cz)) {
                return 0;
            }
            var descriptors = assetContext.blockStateDescriptors();
            if (descriptors == null) {
                return 0;
            }
            int maxSectionsForColumn = adaptiveCapsConfigured
                    ? adaptiveMaxSectionsPerColumn
                    : (queuedCodec >= CODEC_BACKPRESSURE_THRESHOLD
                            ? MAX_SURFACE_SECTIONS_UNDER_BACKPRESSURE
                            : Integer.MAX_VALUE);
            long epoch = coordinator.worldEpoch();
            boolean hasCamY = camSecY != Integer.MIN_VALUE;
            return rescueUnloadingChunk(
                    cx, cz, levelMinSecY, sections.length, maxSectionsForColumn, camSecY, hasCamY,
                    topNonAirSy, hasSkyLight,
                    idx -> sections[idx] == null || sections[idx].hasOnlyAir(),
                    (vclodKey, sy) -> {
                        CowSectionSnapshot snapshot = CowSectionSnapshot.captureForLod(
                                level, chunk, cx, sy, cz, (byte) 1, epoch, 0L);
                        if (snapshot != null && !snapshot.centerOnlyAir()) {
                            CowSectionStreamDriver.scheduleLiveLod1Archive(
                                    coordinator, epoch, vclodKey, false, false, snapshot, descriptors, diskCache, null);
                            snapshot.release();
                            return true;
                        }
                        if (snapshot != null) {
                            snapshot.release();
                        }
                        return false;
                    },
                    diskCache);
        } finally {
            FrameLightLayerCache.endFrame();
        }
    }

    /**
     * Unload rescue is the last chance to capture {@code LOD 1} before Vanilla discards the chunk.
     * Allows rescuing columns whose light engine hasn't enabled yet (because {@link CowSectionSnapshot}
     * cleanly resolves missing sky layers to daylight {@code 15}), while still rejecting corrupt
     * all-zero overworld sky layers above the surface.
     */
    private static boolean isColumnSafeForUnloadRescue(
            ClientLevel level, LevelChunk chunk, int chunkX, int chunkZ) {
        if (level == null || !level.dimensionType().hasSkyLight()) {
            return true;
        }
        var lightEngine = level.getLightEngine();
        if (lightEngine == null) {
            return true;
        }
        int minSectionY = level.getMinSectionY();
        int topNonAirSy = CowSectionStreamDriver.resolveTopNonAirSy(chunk.getSections(), minSectionY);
        int probeSy = topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                ? minSectionY : (topNonAirSy + 1);
        if (probeSy > level.getMaxSectionY()) {
            return true;
        }
        var skyListener = lightEngine.getLayerListener(LightLayer.SKY);
        DataLayer skyAbove = skyListener != null
                ? FrameLightLayerCache.getSkyLayer(skyListener, chunkX, probeSy, chunkZ) : null;
        return skyAbove == null || !skyAbove.isDefinitelyFilledWith(0);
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
        return rescueUnloadingChunk(
                cx, cz, levelMinSecY, sectionCount, Integer.MAX_VALUE,
                isSectionAir, snapshotCapturer, archiveSubmitter, diskCache);
    }

    int rescueUnloadingChunk(
            int cx,
            int cz,
            int levelMinSecY,
            int sectionCount,
            int maxSectionsForColumn,
            SectionAirPredicate isSectionAir,
            SectionSnapshotCapturer snapshotCapturer,
            Lod1ArchiveSubmitter archiveSubmitter,
            VclodRegionDiskCache diskCache) {
        return rescueUnloadingChunk(
                cx, cz, levelMinSecY, sectionCount, maxSectionsForColumn, Integer.MIN_VALUE, false,
                isSectionAir, snapshotCapturer, archiveSubmitter, diskCache);
    }

    int rescueUnloadingChunk(
            int cx,
            int cz,
            int levelMinSecY,
            int sectionCount,
            int maxSectionsForColumn,
            int camSecY,
            boolean hasCamSecY,
            SectionAirPredicate isSectionAir,
            SectionSnapshotCapturer snapshotCapturer,
            Lod1ArchiveSubmitter archiveSubmitter,
            VclodRegionDiskCache diskCache) {
        return rescueUnloadingChunk(
                cx, cz, levelMinSecY, sectionCount, maxSectionsForColumn, camSecY, hasCamSecY, isSectionAir,
                (vclodKey, sy) -> {
                    CowSectionSnapshot snapshot = snapshotCapturer.capture(sy);
                    if (snapshot != null && !snapshot.centerOnlyAir()) {
                        archiveSubmitter.submit(vclodKey, snapshot);
                        return true;
                    }
                    if (snapshot != null) {
                        snapshot.release();
                    }
                    return false;
                },
                diskCache);
    }

    int rescueUnloadingChunk(
            int cx,
            int cz,
            int levelMinSecY,
            int sectionCount,
            int maxSectionsForColumn,
            int camSecY,
            boolean hasCamSecY,
            SectionAirPredicate isSectionAir,
            RescueSectionAttempt attemptFn,
            VclodRegionDiskCache diskCache) {
        return rescueUnloadingChunk(
                cx, cz, levelMinSecY, sectionCount, maxSectionsForColumn, camSecY, hasCamSecY,
                WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y, true, isSectionAir, attemptFn, diskCache);
    }

    int rescueUnloadingChunk(
            int cx,
            int cz,
            int levelMinSecY,
            int sectionCount,
            int maxSectionsForColumn,
            int camSecY,
            boolean hasCamSecY,
            int topNonAirSy,
            boolean hasSkyLight,
            SectionAirPredicate isSectionAir,
            RescueSectionAttempt attemptFn,
            VclodRegionDiskCache diskCache) {
        if (!needsSectionLevelRescue(diskCache, cx, cz, topNonAirSy, hasSkyLight)
                || !hasSurfaceBudgetRemaining() || maxSectionsForColumn <= 0) {
            return 0;
        }
        if (!hasCamSecY) {
            int submitted = 0;
            int nonAirSeen = 0;
            for (int i = sectionCount - 1; i >= 0 && submitted < maxSectionsForColumn; i--) {
                if (isSectionAir.isAir(i)) {
                    continue;
                }
                boolean inSurfaceEnvelope = nonAirSeen < GUARANTEED_SURFACE_SECTIONS;
                nonAirSeen++;
                if (inSurfaceEnvelope ? !hasSurfaceBudgetRemaining() : !hasBudgetRemaining()) {
                    break;
                }
                if (tryRescueSingleSection(cx, cz, levelMinSecY + i, i, isSectionAir, attemptFn, diskCache)) {
                    submitted++;
                }
            }
            return submitted;
        }

        int submitted = 0;
        long visitedLo = 0L;
        int topSurfaceCap = Math.min(GUARANTEED_SURFACE_SECTIONS, maxSectionsForColumn);
        int nonAirSurfaceSeen = 0;
        // Pass 1: rescue top-3 non-air surface sections (48 m horizon envelope) under extended surface budget
        // so deep strata on earlier chunks never starve later unloading chunks in a 90 m/s burst.
        for (int i = sectionCount - 1; i >= 0 && nonAirSurfaceSeen < topSurfaceCap && submitted < maxSectionsForColumn; i--) {
            if (!hasSurfaceBudgetRemaining()) {
                return submitted;
            }
            if (isSectionAir.isAir(i)) {
                continue;
            }
            nonAirSurfaceSeen++;
            if (i < 64) {
                visitedLo |= (1L << i);
            }
            if (tryRescueSingleSection(cx, cz, levelMinSecY + i, i, isSectionAir, attemptFn, diskCache)) {
                submitted++;
            }
        }
        // Pass 2: prioritize eye-level camSecY +/- 3 cavern/horizon sections center-outward (deep budget only).
        int[] camOffsets = {0, 1, -1, 2, -2, 3, -3};
        for (int off : camOffsets) {
            if (submitted >= maxSectionsForColumn || !hasBudgetRemaining()) {
                return submitted;
            }
            int i = (camSecY + off) - levelMinSecY;
            if (i < 0 || i >= sectionCount || (i < 64 && ((visitedLo >>> i) & 1L) != 0L)) {
                continue;
            }
            if (i < 64) {
                visitedLo |= (1L << i);
            }
            if (tryRescueSingleSection(cx, cz, levelMinSecY + i, i, isSectionAir, attemptFn, diskCache)) {
                submitted++;
            }
        }
        // Pass 3: rescue remaining non-air strata top-down while deep budget/cap allow.
        for (int i = sectionCount - 1; i >= 0 && submitted < maxSectionsForColumn; i--) {
            if (!hasBudgetRemaining()) {
                break;
            }
            if (i < 64 && ((visitedLo >>> i) & 1L) != 0L) {
                continue;
            }
            if (tryRescueSingleSection(cx, cz, levelMinSecY + i, i, isSectionAir, attemptFn, diskCache)) {
                submitted++;
            }
        }
        return submitted;
    }

    private boolean tryRescueSingleSection(
            int cx,
            int cz,
            int sy,
            int idx,
            SectionAirPredicate isSectionAir,
            RescueSectionAttempt attemptFn,
            VclodRegionDiskCache diskCache) {
        if (isSectionAir.isAir(idx)) {
            return false;
        }
        long vclodKey = PackedNodeKey.packLod0(cx, sy, cz);
        if (diskCache.findSectionInRam(vclodKey, (byte) 1) != null) {
            return false;
        }
        long capStart = System.nanoTime();
        boolean rescued = attemptFn.tryCaptureAndSubmit(vclodKey, sy);
        recordCaptureNanos(System.nanoTime() - capStart);
        return rescued;
    }
}
