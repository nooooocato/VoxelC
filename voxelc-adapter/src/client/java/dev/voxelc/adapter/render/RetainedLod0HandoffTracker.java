package dev.voxelc.adapter.render;

import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.control.ColumnEmptyMaskTable;
import dev.voxelc.lod.control.HorizonArenaPort;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.lod.control.NestedMonotoneResidencyController;
import dev.voxelc.lod.control.UploadTicket;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.List;

/**
 * Zero-allocation primitive state machine tracking unloaded {@code L0_LIVE} chunk columns retained in
 * VRAM until their {@code L1} replacement uploads cleanly on the exact same frame (0-frame gap,
 * 0-frame overlap, 0 retained {@code LevelChunk} Java heap references) with a {@code VRAM >= 75%}
 * pressure &amp; out-of-horizon safety valve.
 */
public final class RetainedLod0HandoffTracker {

    private static final int MAX_SWAP_CANDIDATES_PER_FRAME = 16;
    private static final int MAX_PRESSURE_COLUMN_EVICTS_PER_FRAME = 16;

    /** Pure-JDK arena operations required by the retention-gated {@code L0_LIVE -> L1} handoff state machine. */
    public interface ArenaBridge {
        double maxArenaPoolUtilization();

        int evictRetainedLod0UnderPressure(
                long frameIndex, int liveRdDist, int maxVictimSections,
                float[] frustumPlanes, double camX, double camY, double camZ);

        void evictChunkColumn(int cx, int cz);

        boolean evictLod0Section(int sx, int sy, int sz);

        NestedMonotoneResidencyController.StepResult stepHorizonResidency(
                long frameIndex, LodDesiredField.CameraFieldInput fieldInput,
                ColumnEmptyMaskTable l0Mask, boolean streamingFrozen);

        boolean isNodeActiveInArena(long tieredNodeKey);
    }

    /** Optional predicate checking whether a live column is loaded in-world or awaiting async L1 baking. */
    @FunctionalInterface
    public interface ColumnCoordPredicate {
        boolean test(int cx, int cz);
    }

    private final LongOpenHashSet retainedUnloadedLod0Cols = new LongOpenHashSet(256);
    private final long[] swapCandidateKeys = new long[MAX_SWAP_CANDIDATES_PER_FRAME];
    private final int[] swapSavedMinSecY = new int[MAX_SWAP_CANDIDATES_PER_FRAME];
    private final long[] swapSavedKnownLo = new long[MAX_SWAP_CANDIDATES_PER_FRAME];
    private final long[] swapSavedKnownHi = new long[MAX_SWAP_CANDIDATES_PER_FRAME];
    private final long[] swapSavedEmptyLo = new long[MAX_SWAP_CANDIDATES_PER_FRAME];
    private final long[] swapSavedEmptyHi = new long[MAX_SWAP_CANDIDATES_PER_FRAME];
    private final long[] pressureEvictKeys = new long[MAX_PRESSURE_COLUMN_EVICTS_PER_FRAME];
    private final long[] pressureEvictScores = new long[MAX_PRESSURE_COLUMN_EVICTS_PER_FRAME];

    public void retainUnloadedColumn(int cx, int cz) {
        retainedUnloadedLod0Cols.add(packColumnKey(cx, cz));
    }

    public boolean removeRetainedColumn(int cx, int cz) {
        return retainedUnloadedLod0Cols.remove(packColumnKey(cx, cz));
    }

    public boolean isRetained(int cx, int cz) {
        return retainedUnloadedLod0Cols.contains(packColumnKey(cx, cz));
    }

    public int retainedCount() {
        return retainedUnloadedLod0Cols.size();
    }

    public void clear() {
        retainedUnloadedLod0Cols.clear();
    }

    /**
     * Reconciles retained unloaded {@code L0_LIVE} columns and executes {@code stepHorizonResidency}:
     * <ol>
     *   <li>Clears reloaded columns, evicts OOH ({@code cheb > horizonMaxDist + 2}) &amp; dead empty columns.</li>
     *   <li>Enforces the {@code VRAM >= 75%} pressure safety valve via {@code evictRetainedLod0UnderPressure}
     *       plus farthest/OOF retained column eviction.</li>
     *   <li>For columns whose {@code L1} data is ready in RAM, snapshots &amp; clears {@code l0CpuEmptyMask},
     *       runs {@code stepHorizonResidency}, and on the exact same frame either evicts {@code L0_LIVE}
     *       (when {@code L1}/horizon coverage succeeded) or restores {@code l0CpuEmptyMask} for retry.</li>
     * </ol>
     */
    public NestedMonotoneResidencyController.StepResult reconcileAndStepHorizon(
            long frameIndex,
            LodDesiredField.CameraFieldInput fieldInput,
            int liveRdDist,
            int horizonMaxDist,
            float[] frustumPlanes,
            boolean diffCompare,
            boolean streamingFrozen,
            VclodRegionDiskCache diskCache,
            ColumnEmptyMaskTable l0Mask,
            ArenaBridge arenaBridge,
            ColumnCoordPredicate isLiveLoadedInWorld,
            ColumnCoordPredicate isArchiveInFlight) {
        int camCx = Math.floorDiv((int) Math.floor(fieldInput.camX()), 16);
        int camCz = Math.floorDiv((int) Math.floor(fieldInput.camZ()), 16);
        int minSecY = fieldInput.minSecY();
        int maxSecY = fieldInput.maxSecY();
        int swapCount = 0;

        if (!retainedUnloadedLod0Cols.isEmpty() && !streamingFrozen) {
            pruneReloadedAndOutOfHorizon(
                    camCx, camCz, horizonMaxDist, diskCache, l0Mask, arenaBridge,
                    isLiveLoadedInWorld, isArchiveInFlight);
            evictRetainedUnderVramPressure(
                    frameIndex, liveRdDist, camCx, camCz, fieldInput, frustumPlanes, l0Mask, arenaBridge);
            if (!diffCompare && diskCache.hasAnyKnownHorizonData()) {
                swapCount = prepareReadySwapCandidates(minSecY, maxSecY, diskCache, l0Mask);
            }
        }

        NestedMonotoneResidencyController.StepResult step = null;
        if (!diffCompare && diskCache.hasAnyKnownHorizonData()) {
            step = arenaBridge.stepHorizonResidency(frameIndex, fieldInput, l0Mask, streamingFrozen);
        }

        if (swapCount > 0) {
            finalizeAtomicSwaps(swapCount, minSecY, maxSecY, step, diskCache, l0Mask, arenaBridge);
        }
        return step;
    }

    private void pruneReloadedAndOutOfHorizon(
            int camCx,
            int camCz,
            int horizonMaxDist,
            VclodRegionDiskCache diskCache,
            ColumnEmptyMaskTable l0Mask,
            ArenaBridge arenaBridge,
            ColumnCoordPredicate isLiveLoadedInWorld,
            ColumnCoordPredicate isArchiveInFlight) {
        int maxKeepCheb = Math.max(2, horizonMaxDist) + 2;
        LongIterator it = retainedUnloadedLod0Cols.iterator();
        while (it.hasNext()) {
            long colKey = it.nextLong();
            int cx = unpackColX(colKey);
            int cz = unpackColZ(colKey);
            if (isLiveLoadedInWorld != null && isLiveLoadedInWorld.test(cx, cz)) {
                it.remove();
                continue;
            }
            int cheb = Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz));
            if (cheb > maxKeepCheb) {
                it.remove();
                l0Mask.removeColumn(cx, cz);
                arenaBridge.evictChunkColumn(cx, cz);
                continue;
            }
            if (!l0Mask.isColumnLiveLoaded(cx, cz)) {
                it.remove();
                continue;
            }
            if (!diskCache.hasLoadedColumnLod1Data(cx, cz)) {
                int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
                int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
                boolean persistedLoading = diskCache.hasPersistedRegion(rx, rz)
                        && !diskCache.isRegionLoadedInRam(rx, rz);
                if (persistedLoading) {
                    diskCache.requestAsyncLod1RegionLoad(rx, rz);
                } else if (isArchiveInFlight == null || !isArchiveInFlight.test(cx, cz)) {
                    it.remove();
                    l0Mask.removeColumn(cx, cz);
                    arenaBridge.evictChunkColumn(cx, cz);
                }
            }
        }
    }

    private void evictRetainedUnderVramPressure(
            long frameIndex,
            int liveRdDist,
            int camCx,
            int camCz,
            LodDesiredField.CameraFieldInput fieldInput,
            float[] frustumPlanes,
            ColumnEmptyMaskTable l0Mask,
            ArenaBridge arenaBridge) {
        if (arenaBridge.maxArenaPoolUtilization() < VmaRegionArena.PRESSURE_LOW_WATER) {
            return;
        }
        arenaBridge.evictRetainedLod0UnderPressure(
                frameIndex, liveRdDist, 256, frustumPlanes,
                fieldInput.camX(), fieldInput.camY(), fieldInput.camZ());

        LongIterator cleanup = retainedUnloadedLod0Cols.iterator();
        while (cleanup.hasNext()) {
            long colKey = cleanup.nextLong();
            if (!l0Mask.isColumnLiveLoaded(unpackColX(colKey), unpackColZ(colKey))) {
                cleanup.remove();
            }
        }
        if (retainedUnloadedLod0Cols.isEmpty()
                || arenaBridge.maxArenaPoolUtilization() < VmaRegionArena.PRESSURE_LOW_WATER) {
            return;
        }

        int picked = 0;
        int midSy = (fieldInput.minSecY() + fieldInput.maxSecY()) >> 1;
        LongIterator it = retainedUnloadedLod0Cols.iterator();
        while (it.hasNext()) {
            long colKey = it.nextLong();
            int cx = unpackColX(colKey);
            int cz = unpackColZ(colKey);
            int cheb = Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz));
            boolean inFrustum = frustumPlanes != null && SectionFrustumCuller.intersectsSection(
                    frustumPlanes, cx, midSy, cz, fieldInput.camX(), fieldInput.camY(), fieldInput.camZ());
            long score = (inFrustum ? 0L : (1L << 32)) | (cheb & 0xFFFF_FFFFL);
            picked = insertTopVictim(colKey, score, picked);
        }
        for (int i = 0; i < picked; i++) {
            if (arenaBridge.maxArenaPoolUtilization() < VmaRegionArena.PRESSURE_LOW_WATER) {
                break;
            }
            long colKey = pressureEvictKeys[i];
            int cx = unpackColX(colKey);
            int cz = unpackColZ(colKey);
            retainedUnloadedLod0Cols.remove(colKey);
            l0Mask.removeColumn(cx, cz);
            arenaBridge.evictChunkColumn(cx, cz);
        }
    }

    private int insertTopVictim(long colKey, long score, int count) {
        int pos = count;
        if (count == MAX_PRESSURE_COLUMN_EVICTS_PER_FRAME) {
            if (score <= pressureEvictScores[count - 1]) {
                return count;
            }
            pos = count - 1;
        } else {
            count++;
        }
        while (pos > 0 && score > pressureEvictScores[pos - 1]) {
            pressureEvictKeys[pos] = pressureEvictKeys[pos - 1];
            pressureEvictScores[pos] = pressureEvictScores[pos - 1];
            pos--;
        }
        pressureEvictKeys[pos] = colKey;
        pressureEvictScores[pos] = score;
        return count;
    }

    private int prepareReadySwapCandidates(
            int minSecY, int maxSecY, VclodRegionDiskCache diskCache, ColumnEmptyMaskTable l0Mask) {
        int count = 0;
        int span = Math.min(128, Math.max(1, maxSecY - minSecY + 1));
        LongIterator it = retainedUnloadedLod0Cols.iterator();
        while (it.hasNext() && count < MAX_SWAP_CANDIDATES_PER_FRAME) {
            long colKey = it.nextLong();
            int cx = unpackColX(colKey);
            int cz = unpackColZ(colKey);
            if (!diskCache.hasLoadedColumnLod1Data(cx, cz)) {
                continue;
            }
            long knownLo = 0L;
            long knownHi = 0L;
            long emptyLo = 0L;
            long emptyHi = 0L;
            for (int off = 0; off < span; off++) {
                int sy = minSecY + off;
                if (l0Mask.isL0Known(cx, sy, cz)) {
                    boolean empty = l0Mask.isL0Empty(cx, sy, cz);
                    if (off < 64) {
                        long bit = 1L << off;
                        knownLo |= bit;
                        if (empty) {
                            emptyLo |= bit;
                        }
                    } else {
                        long bit = 1L << (off - 64);
                        knownHi |= bit;
                        if (empty) {
                            emptyHi |= bit;
                        }
                    }
                }
            }
            swapCandidateKeys[count] = colKey;
            swapSavedMinSecY[count] = minSecY;
            swapSavedKnownLo[count] = knownLo;
            swapSavedKnownHi[count] = knownHi;
            swapSavedEmptyLo[count] = emptyLo;
            swapSavedEmptyHi[count] = emptyHi;
            count++;
            l0Mask.removeColumn(cx, cz);
        }
        return count;
    }

    private void finalizeAtomicSwaps(
            int swapCount,
            int minSecY,
            int maxSecY,
            NestedMonotoneResidencyController.StepResult step,
            VclodRegionDiskCache diskCache,
            ColumnEmptyMaskTable l0Mask,
            ArenaBridge arenaBridge) {
        int span = Math.min(128, Math.max(1, maxSecY - minSecY + 1));
        for (int i = 0; i < swapCount; i++) {
            long colKey = swapCandidateKeys[i];
            int cx = unpackColX(colKey);
            int cz = unpackColZ(colKey);
            int savedMinY = swapSavedMinSecY[i];
            long savedKnownLo = swapSavedKnownLo[i];
            long savedKnownHi = swapSavedKnownHi[i];
            long savedEmptyLo = swapSavedEmptyLo[i];
            long savedEmptyHi = swapSavedEmptyHi[i];

            boolean colHadFailedUpload = hasColumnFailedOrMissedUpload(step, cx, cz);
            boolean allCovered = true;
            long restoreKnownLo = 0L;
            long restoreKnownHi = 0L;
            long restoreEmptyLo = 0L;
            long restoreEmptyHi = 0L;
            int partialCoveredCount = 0;

            for (int off = 0; off < span; off++) {
                int sy = savedMinY + off;
                boolean wasKnown = isBitSet(savedKnownLo, savedKnownHi, off);
                boolean wasEmpty = isBitSet(savedEmptyLo, savedEmptyHi, off);
                boolean needsCoverage = (wasKnown && !wasEmpty)
                        || diskCache.mayHaveRenderableLod1SectionInRam(cx, sy, cz);
                if (!needsCoverage) {
                    continue;
                }
                boolean covered = !colHadFailedUpload
                        && isSectionCoveredByActiveHorizonOrEmpty(cx, sy, cz, step, diskCache, arenaBridge);
                if (covered) {
                    if (wasKnown && !wasEmpty) {
                        partialCoveredCount++;
                    }
                } else {
                    allCovered = false;
                    if (wasKnown) {
                        if (off < 64) {
                            long bit = 1L << off;
                            restoreKnownLo |= bit;
                            if (wasEmpty) {
                                restoreEmptyLo |= bit;
                            }
                        } else {
                            long bit = 1L << (off - 64);
                            restoreKnownHi |= bit;
                            if (wasEmpty) {
                                restoreEmptyHi |= bit;
                            }
                        }
                    }
                }
            }

            if (allCovered || (restoreKnownLo == 0L && restoreKnownHi == 0L)) {
                retainedUnloadedLod0Cols.remove(colKey);
                arenaBridge.evictChunkColumn(cx, cz);
            } else {
                if (partialCoveredCount > 0) {
                    for (int off = 0; off < span; off++) {
                        boolean wasKnown = isBitSet(savedKnownLo, savedKnownHi, off);
                        boolean wasEmpty = isBitSet(savedEmptyLo, savedEmptyHi, off);
                        boolean restoredKnown = isBitSet(restoreKnownLo, restoreKnownHi, off);
                        if (wasKnown && !wasEmpty && !restoredKnown) {
                            arenaBridge.evictLod0Section(cx, savedMinY + off, cz);
                        }
                    }
                }
                l0Mask.setColumnMasks128(
                        cx, cz, savedMinY, restoreKnownLo, restoreKnownHi, restoreEmptyLo, restoreEmptyHi);
            }
        }
    }

    private static boolean isBitSet(long lo, long hi, int off) {
        return off < 64 ? ((lo & (1L << off)) != 0L) : ((hi & (1L << (off - 64))) != 0L);
    }

    private static boolean hasColumnFailedOrMissedUpload(
            NestedMonotoneResidencyController.StepResult step, int cx, int cz) {
        if (step == null) {
            return false;
        }
        List<UploadTicket> uploads = step.emittedDelta().uploads();
        HorizonArenaPort.ApplyResult apply = step.applyResult();
        int count = uploads.size();
        if (count == 0 || !apply.hasUploadOutcomes(count)) {
            return step.capacityRollbackExecuted();
        }
        for (int i = 0; i < count; i++) {
            byte outcome = apply.outcomeAt(i);
            if (outcome != HorizonArenaPort.ApplyResult.OUTCOME_FAILED_CAPACITY
                    && outcome != HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU) {
                continue;
            }
            long canon = PackedNodeKey.stripTier(uploads.get(i).tieredNodeKey());
            int ox = PackedNodeKey.originSectionX(canon);
            int oz = PackedNodeKey.originSectionZ(canon);
            int ext = PackedNodeKey.extentSections(canon);
            if (cx >= ox && cx < ox + ext && cz >= oz && cz < oz + ext) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSectionCoveredByActiveHorizonOrEmpty(
            int cx,
            int sy,
            int cz,
            NestedMonotoneResidencyController.StepResult step,
            VclodRegionDiskCache diskCache,
            ArenaBridge arenaBridge) {
        if (hasActiveHorizonCovering(arenaBridge, cx, sy, cz)) {
            return true;
        }
        if (wasSectionConfirmedEmptyInStep(step, cx, sy, cz)) {
            return true;
        }
        if (!diskCache.mayHaveRenderableLod1SectionInRam(cx, sy, cz)) {
            return true;
        }
        VclodCodec.RegionEntry entry = diskCache.findSectionInRam(PackedNodeKey.packLod0(cx, sy, cz), (byte) 1);
        return entry == null
                || (entry.packedVoxelQuads().length == 0 && entry.macroCards16().length == 0);
    }

    private static boolean hasActiveHorizonCovering(ArenaBridge arenaBridge, int cx, int sy, int cz) {
        long l0Canon = PackedNodeKey.packLod0(cx, sy, cz);
        if (arenaBridge.isNodeActiveInArena(PackedNodeKey.withTier(l0Canon, ResidencyTier.L1_2M))
                || arenaBridge.isNodeActiveInArena(PackedNodeKey.withTier(l0Canon, ResidencyTier.L1_1M))) {
            return true;
        }
        for (int shift = 2; shift <= PackedNodeKey.MAX_NODE_SHIFT; shift++) {
            long superKey = PackedNodeKey.withTier(
                    PackedNodeKey.fromSection(shift, cx, sy, cz), ResidencyTier.SUPER);
            if (arenaBridge.isNodeActiveInArena(superKey)) {
                return true;
            }
        }
        return false;
    }

    private static boolean wasSectionConfirmedEmptyInStep(
            NestedMonotoneResidencyController.StepResult step, int cx, int sy, int cz) {
        if (step == null) {
            return false;
        }
        List<UploadTicket> uploads = step.emittedDelta().uploads();
        HorizonArenaPort.ApplyResult apply = step.applyResult();
        int count = uploads.size();
        if (count == 0 || !apply.hasUploadOutcomes(count)) {
            return false;
        }
        long targetCanon = PackedNodeKey.packLod0(cx, sy, cz);
        for (int i = 0; i < count; i++) {
            byte outcome = apply.outcomeAt(i);
            if ((outcome == HorizonArenaPort.ApplyResult.OUTCOME_EMPTY_GEOMETRY
                    || outcome == HorizonArenaPort.ApplyResult.OUTCOME_EMPTY_SHED)
                    && PackedNodeKey.stripTier(uploads.get(i).tieredNodeKey()) == targetCanon) {
                return true;
            }
        }
        return false;
    }

    static long packColumnKey(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFF_FFFFL);
    }

    static int unpackColX(long packed) {
        return (int) (packed >>> 32);
    }

    static int unpackColZ(long packed) {
        return (int) packed;
    }
}
