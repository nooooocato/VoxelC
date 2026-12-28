package dev.voxelc.core.streaming;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.Arrays;
import java.util.function.IntConsumer;
import java.util.function.LongPredicate;

/**
 * Compact zero-allocation index tracking retention-evicted {@code STATE_EMPTY (residentLod != 0)}
 * residency table slots for {@code O(retentionEvicted)} re-entry promotion when a live chunk column
 * returns inside {@code R0 - HYSTERESIS_BLOCKS}, plus table-wide mismatched-LOD scan helpers
 * extracted from {@link WorldSectionResidencyTable}.
 */
final class RetentionEvictedSlotTracker {

    private int[] slotList;
    private int[] slotToIdx;
    private int count;

    RetentionEvictedSlotTracker(int capacity) {
        allocate(capacity);
    }

    void allocate(int capacity) {
        this.slotList = new int[Math.max(16, capacity)];
        this.slotToIdx = new int[Math.max(16, capacity)];
        Arrays.fill(this.slotToIdx, -1);
        this.count = 0;
    }

    void clear() {
        for (int i = 0; i < count; i++) {
            int slot = slotList[i];
            if (slot >= 0 && slot < slotToIdx.length) {
                slotToIdx[slot] = -1;
            }
        }
        count = 0;
    }

    boolean hasEntries() {
        return count > 0;
    }

    void add(int slot) {
        if (slot < 0 || slot >= slotToIdx.length || slotToIdx[slot] >= 0) {
            return;
        }
        int idx = count++;
        slotList[idx] = slot;
        slotToIdx[slot] = idx;
    }

    private void removeAt(int idx) {
        int slot = slotList[idx];
        int last = --count;
        if (idx != last) {
            int moved = slotList[last];
            slotList[idx] = moved;
            slotToIdx[moved] = idx;
        }
        slotToIdx[slot] = -1;
    }

    /**
     * Scans only tracked retention-evicted slots in {@code O(retentionEvicted)}, lazily pruning any
     * slot that already left {@code STATE_EMPTY (residentLod != 0)} and invoking {@code
     * onPromoteSlot} for every slot whose target LOD dropped below its stored {@code residentLod}.
     */
    int promoteEligible(
            byte[] slotOccupancy,
            byte[] states,
            byte[] residentLods,
            long[] keys,
            byte slotOccupiedVal,
            byte stateEmptyVal,
            WorldSectionResidencyTable.ResidentLodPredicate predicate,
            IntConsumer onPromoteSlot) {
        if (count == 0 || predicate == null) {
            return 0;
        }
        int promoted = 0;
        for (int i = count - 1; i >= 0; i--) {
            int slot = slotList[i];
            if (slotOccupancy[slot] != slotOccupiedVal
                    || states[slot] != stateEmptyVal
                    || (residentLods[slot] & 0xFF) == 0) {
                removeAt(i);
                continue;
            }
            if (predicate.needsLodTransition(keys[slot], residentLods[slot], true)) {
                removeAt(i);
                onPromoteSlot.accept(slot);
                promoted++;
            }
        }
        return promoted;
    }

    static int reDirtyAllMismatched(
            byte[] states,
            byte[] residentLods,
            long[] keys,
            byte stateResidentVal,
            byte stateEmptyVal,
            WorldSectionResidencyTable.ResidentLodPredicate predicate,
            IntConsumer onPromoteSlot) {
        int requeued = 0;
        for (int i = 0; i < keys.length; i++) {
            byte st = states[i];
            if (st != stateResidentVal && (st != stateEmptyVal || (residentLods[i] & 0xFF) == 0)) {
                continue;
            }
            if (predicate.needsLodTransition(keys[i], residentLods[i], st == stateEmptyVal)) {
                onPromoteSlot.accept(i);
                requeued++;
            }
        }
        return requeued;
    }

    static int reDirtyBoundedMismatched(
            byte[] states,
            byte[] residentLods,
            long[] keys,
            byte stateResidentVal,
            byte stateEmptyVal,
            WorldSectionResidencyTable.ResidentLodPredicate predicate,
            int maxTableSlots,
            int maxCheckedResidents,
            int startCursor,
            int[] outNextCursorAndScanned,
            IntConsumer onPromoteSlot) {
        int len = keys.length;
        int limitSlots = Math.min(maxTableSlots, len);
        int cursor = (startCursor < 0 || startCursor >= len) ? 0 : startCursor;
        int requeued = 0;
        int checked = 0;
        int scanned = 0;
        while (scanned < limitSlots && checked < maxCheckedResidents) {
            byte st = states[cursor];
            if (st == stateResidentVal
                    || (st == stateEmptyVal && (residentLods[cursor] & 0xFF) != 0)) {
                checked++;
                if (predicate.needsLodTransition(
                        keys[cursor], residentLods[cursor], st == stateEmptyVal)) {
                    onPromoteSlot.accept(cursor);
                    requeued++;
                }
            }
            scanned++;
            if (++cursor >= len) {
                cursor = 0;
            }
        }
        outNextCursorAndScanned[0] = cursor;
        outNextCursorAndScanned[1] = scanned;
        return requeued;
    }

    static int readmitPressureEvicted(
            byte[] slotOccupancy,
            byte[] states,
            byte[] dirtyFlags,
            long[] keys,
            long[] generations,
            byte slotOccupiedVal,
            byte statePressureEvictedVal,
            byte stateDirtyVal,
            int dirtyGeoFlag,
            LongPredicate predicate,
            int maxCount,
            long baseGeneration,
            IntConsumer addDirtySlot) {
        int readmitted = 0;
        long gen = baseGeneration;
        for (int i = 0; i < keys.length && readmitted < maxCount; i++) {
            if (slotOccupancy[i] == slotOccupiedVal
                    && states[i] == statePressureEvictedVal
                    && (predicate == null || predicate.test(keys[i]))) {
                states[i] = stateDirtyVal;
                dirtyFlags[i] = (byte) ((dirtyFlags[i] & 0xFF) | dirtyGeoFlag);
                generations[i] = ++gen;
                addDirtySlot.accept(i);
                readmitted++;
            }
        }
        return readmitted;
    }

    static int demoteFarHighPriorityDirty(
            int[] highPrioDirtySlotList,
            int highPrioDirtyCount,
            long[] keys,
            byte[] dirtyFlags,
            int camSecX,
            int camSecZ,
            int maxChebXz,
            int clearMask,
            int fallbackDirtyGeo,
            IntConsumer onDemotedSlot) {
        int demoted = 0;
        for (int i = highPrioDirtyCount - 1; i >= 0; i--) {
            int idx = highPrioDirtySlotList[i];
            long key = keys[idx];
            int chebXz =
                    Math.max(
                            Math.abs(PackedNodeKey.originSectionX(key) - camSecX),
                            Math.abs(PackedNodeKey.originSectionZ(key) - camSecZ));
            if (chebXz > maxChebXz) {
                int remaining = (dirtyFlags[idx] & 0xFF) & ~clearMask;
                dirtyFlags[idx] = (byte) (remaining == 0 ? fallbackDirtyGeo : remaining);
                onDemotedSlot.accept(idx);
                demoted++;
            }
        }
        return demoted;
    }
}
