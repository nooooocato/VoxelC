package dev.voxelc.lod.harness;

import dev.voxelc.lod.control.ArenaPressureSnapshot;
import dev.voxelc.lod.control.CutSetDelta;
import dev.voxelc.lod.control.HorizonArenaPort;
import dev.voxelc.lod.control.UploadTicket;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Clean nested-monotone reference {@link ResidencyControllerDriver} used by {@code
 * ResidencyFuzzOracleSelfTest} to prove a valid implementation passes 10,000 frames in {@code < 5.0
 * s} with zero holes, zero overlaps, zero OOMs, and zero bang-bang cycles.
 *
 * <p>Supports configurable fault-injection flags for self-testing every failure detector in {@link
 * ResidencyFuzzOracle}.
 */
public final class ReferenceMonotoneController implements ResidencyControllerDriver {

    /** Optional fault injection mode for negative self-testing of {@link ResidencyFuzzOracle}. */
    public enum FaultMode {
        NONE,
        DROP_COLUMN_HOLE,
        CONCURRENT_PARENT_CHILD_OVERLAP,
        POOL_OOM_UNBOUNDED,
        PROLONGED_PAUSE_STORM,
        BANG_BANG_HYSTERESIS_VIOLATION,
        UNSTRIPPED_TIER_DISK_KEY,
        GHOST_EMPTY_RESIDENT_PARENT
    }

    private static final int SURFACE_SECTION_Y = 4;
    private static final int QUADS_PER_L0 = 180;
    private static final int QUADS_PER_L1 = 90;

    private final FaultMode faultMode;
    private final Set<Long> demolishedCols = new HashSet<>();
    private final Map<Long, Long> activeKeyByCol = new HashMap<>();
    private final Set<Long> liveL0Cols = new HashSet<>();
    private long currentEpoch = -1L;
    private boolean paused;
    private int faultCounter;

    public ReferenceMonotoneController() {
        this(FaultMode.NONE);
    }

    public ReferenceMonotoneController(FaultMode faultMode) {
        this.faultMode = faultMode != null ? faultMode : FaultMode.NONE;
    }

    @Override
    public void onDimensionReset(long newWorldEpoch, HorizonArenaPort arena) {
        this.currentEpoch = newWorldEpoch;
        this.demolishedCols.clear();
        this.activeKeyByCol.clear();
        this.liveL0Cols.clear();
        this.paused = false;
    }

    @Override
    public StepOutcome stepFrame(TimelineFrame frame, HorizonArenaPort arena) {
        for (long dem : frame.demolishedEmptyColumns()) {
            demolishedCols.add(dem);
            liveL0Cols.remove(dem);
        }
        for (long arr : frame.arrivedL0Sections()) {
            long col =
                    TimelineFrame.packColumnKey(
                            PackedNodeKey.originSectionX(arr), PackedNodeKey.originSectionZ(arr));
            if (!demolishedCols.contains(col)) {
                liveL0Cols.add(col);
            }
        }
        for (long unl : frame.unloadedL0Sections()) {
            long col =
                    TimelineFrame.packColumnKey(
                            PackedNodeKey.originSectionX(unl), PackedNodeKey.originSectionZ(unl));
            liveL0Cols.remove(col);
        }

        ArenaPressureSnapshot pressure = arena.snapshotPressure(frame.frameIndex());
        paused = resolveNextPausedState(frame, pressure);

        List<UploadTicket> uploads = new ArrayList<>();
        List<Long> retireKeys = new ArrayList<>();
        List<Long> hideKeys = new ArrayList<>();
        List<Long> diskKeys = new ArrayList<>();

        // Retire demolished EMPTY_RESIDENT columns unless ghost fault is injected
        for (long demCol : frame.demolishedEmptyColumns()) {
            Long prev = activeKeyByCol.remove(demCol);
            if (prev != null && faultMode != FaultMode.GHOST_EMPTY_RESIDENT_PARENT) {
                retireKeys.add(prev);
            }
        }

        Set<Long> requiredSet = HashSet.newHashSet(frame.requiredHorizonColumns().length);
        for (long colKey : frame.requiredHorizonColumns()) {
            requiredSet.add(colKey);
        }

        // Retire columns that left the required horizon (keeping pool usage bounded)
        var activeIt = activeKeyByCol.entrySet().iterator();
        while (activeIt.hasNext()) {
            var e = activeIt.next();
            if (!requiredSet.contains(e.getKey())) {
                retireKeys.add(e.getValue());
                activeIt.remove();
            }
        }

        // Admit required columns (or swap L0 <-> L1 cleanly)
        for (int i = 0; i < frame.requiredHorizonColumns().length; i++) {
            long colKey = frame.requiredHorizonColumns()[i];
            if (faultMode == FaultMode.DROP_COLUMN_HOLE && i == 0 && frame.frameIndex() >= 5) {
                Long old = activeKeyByCol.remove(colKey);
                if (old != null) {
                    retireKeys.add(old);
                }
                continue;
            }
            int cx = TimelineFrame.unpackColumnX(colKey);
            int cz = TimelineFrame.unpackColumnZ(colKey);
            boolean hasL0 = liveL0Cols.contains(colKey);
            ResidencyTier targetTier = hasL0 ? ResidencyTier.L0_LIVE : ResidencyTier.L1_1M;
            long spatial = PackedNodeKey.packLod0(cx, SURFACE_SECTION_Y, cz);
            long targetKey = PackedNodeKey.withTier(spatial, targetTier);

            Long currentKey = activeKeyByCol.get(colKey);
            if (currentKey == null) {
                if (!paused || faultMode == FaultMode.POOL_OOM_UNBOUNDED) {
                    int quads = hasL0 ? QUADS_PER_L0 : QUADS_PER_L1;
                    uploads.add(
                            new UploadTicket(
                                    targetKey,
                                    hasL0 ? 0 : 1,
                                    0,
                                    !hasL0,
                                    false,
                                    false,
                                    quads,
                                    0,
                                    frame.frameIndex()));
                    activeKeyByCol.put(colKey, targetKey);
                    if (!hasL0) {
                        diskKeys.add(
                                faultMode == FaultMode.UNSTRIPPED_TIER_DISK_KEY
                                        ? targetKey
                                        : PackedNodeKey.stripTier(targetKey));
                    }
                } else {
                    // Even under pause, fallback L1 must still cover if completely uncovered during
                    // non-storm
                    uploads.add(
                            new UploadTicket(
                                    targetKey,
                                    hasL0 ? 0 : 1,
                                    0,
                                    !hasL0,
                                    false,
                                    false,
                                    QUADS_PER_L1,
                                    0,
                                    frame.frameIndex()));
                    activeKeyByCol.put(colKey, targetKey);
                }
            } else if (currentKey.longValue() != targetKey && !paused) {
                retireKeys.add(currentKey);
                int quads = hasL0 ? QUADS_PER_L0 : QUADS_PER_L1;
                uploads.add(
                        new UploadTicket(
                                targetKey,
                                hasL0 ? 0 : 1,
                                0,
                                !hasL0,
                                false,
                                false,
                                quads,
                                0,
                                frame.frameIndex()));
                activeKeyByCol.put(colKey, targetKey);
            }
        }

        if (faultMode == FaultMode.CONCURRENT_PARENT_CHILD_OVERLAP
                && frame.frameIndex() == 10
                && frame.requiredHorizonColumns().length > 0) {
            long c0 = frame.requiredHorizonColumns()[0];
            int cx = TimelineFrame.unpackColumnX(c0);
            int cz = TimelineFrame.unpackColumnZ(c0);
            long parentKey =
                    PackedNodeKey.withTier(
                            PackedNodeKey.fromSection(1, cx, SURFACE_SECTION_Y, cz),
                            ResidencyTier.SUPER);
            uploads.add(
                    new UploadTicket(
                            parentKey, 2, 1, false, false, false, 120, 0, frame.frameIndex()));
        }

        if (faultMode == FaultMode.POOL_OOM_UNBOUNDED && frame.frameIndex() == 10) {
            for (int k = 0; k < 4_500; k++) {
                long bogusKey =
                        PackedNodeKey.withTier(
                                PackedNodeKey.packLod0(10_000 + k, SURFACE_SECTION_Y, 10_000),
                                ResidencyTier.L1_1M);
                uploads.add(
                        new UploadTicket(
                                bogusKey, 1, 0, true, false, false, 400, 0, frame.frameIndex()));
            }
        }

        if (!uploads.isEmpty()
                || !hideKeys.isEmpty()
                || !unhideListEmpty()
                || !retireKeys.isEmpty()) {
            CutSetDelta delta =
                    new CutSetDelta(
                            frame.frameIndex(),
                            currentEpoch,
                            uploads,
                            toLongArray(hideKeys),
                            new long[0],
                            toLongArray(retireKeys));
            arena.applyDelta(delta);
        }

        if (faultMode == FaultMode.UNSTRIPPED_TIER_DISK_KEY
                && diskKeys.isEmpty()
                && frame.frameIndex() == 8) {
            diskKeys.add(
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 4, 0), ResidencyTier.L1_1M));
        }
        return new StepOutcome(paused, toLongArray(diskKeys));
    }

    private boolean resolveNextPausedState(TimelineFrame frame, ArenaPressureSnapshot pressure) {
        if (faultMode == FaultMode.PROLONGED_PAUSE_STORM) {
            return frame.frameIndex() >= 10;
        }
        if (faultMode == FaultMode.BANG_BANG_HYSTERESIS_VIOLATION) {
            if (frame.frameIndex() >= 10 && frame.frameIndex() <= 20) {
                faultCounter++;
                return (faultCounter & 1) == 1;
            }
        }
        if (!paused) {
            return pressure.pAdmit() >= ResidencyFuzzVerdict.UNLOCK_P_ADMIT_MAX
                    || pressure.pEvict() > 0.85;
        }
        // Strict hysteresis unlock: (P_evict <= 0.75 && P_admit < 0.85)
        return !(pressure.pEvict() <= ResidencyFuzzVerdict.UNLOCK_P_EVICT_MAX
                && pressure.pAdmit() < ResidencyFuzzVerdict.UNLOCK_P_ADMIT_MAX);
    }

    private static boolean unhideListEmpty() {
        return true;
    }

    private static long[] toLongArray(List<Long> list) {
        if (list.isEmpty()) {
            return new long[0];
        }
        long[] out = new long[list.size()];
        for (int i = 0; i < list.size(); i++) {
            out[i] = list.get(i);
        }
        return out;
    }
}
