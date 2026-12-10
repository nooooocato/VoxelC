package dev.voxelc.core.streaming;

import java.util.Arrays;

/**
 * Pure primitive open-addressed hash table tracking authoritative world-section residency,
 * dirty flags, monotonic table-wide generations, GPU slot presence, and Clipmap LOD levels
 * keyed strictly by 64-bit packed section coordinates (matching Minecraft's {@code SectionPos.asLong}).
 *
 * <p>Owned single-threaded by the Render Thread (zero full-table {@code synchronized} monitor):
 * dirty entries are maintained in a contiguous dense {@code int[] dirtySlotList} ({@code O(dirtyCount)}
 * traversal), cross-thread worker drops arrive through {@link MpscSectionDropRing}, and column
 * surface heights use {@link SeqlockedColumnTopTable} for lock-free worker reads.
 */
public final class ChunkResidencyTable {

    public static final byte STATE_UNLOADED = 0;
    public static final byte STATE_DIRTY = 1;
    public static final byte STATE_IN_FLIGHT = 2;
    public static final byte STATE_RESIDENT = 3;
    public static final byte STATE_EMPTY = 4;
    /** Explicit tombstone alias for all-air resident sections (zero GPU slot, zero re-stream churn). */
    public static final byte STATE_RESIDENT_EMPTY = STATE_EMPTY;
    /** Evicted or rejected under arena pool pressure (held back until pressure drops <= 75% to prevent livelock). */
    public static final byte STATE_PRESSURE_EVICTED = 5;

    public static final int DIRTY_GEO = 1;
    public static final int DIRTY_LIGHT = 1 << 1;
    public static final int DIRTY_BIOME = 1 << 2;
    public static final int DIRTY_HIGH_PRIORITY = 1 << 3;
    /** Marks the single directly-edited section eligible for synchronous Render-Thread compile (never neighbors). */
    public static final int DIRTY_SYNC_EDIT = 1 << 4;

    private static final byte SLOT_EMPTY = 0;
    private static final byte SLOT_OCCUPIED = 1;
    private static final byte SLOT_TOMBSTONE = 2;
    private static final int INITIAL_CAPACITY = 4096;
    private static final int INITIAL_COLUMN_CAPACITY = 1024;
    /** Sentinel returned when a chunk column has no recorded top non-air section Y. */
    public static final int UNKNOWN_TOP_SECTION_Y = Integer.MIN_VALUE;

    /** Zero-allocation visitor for dirty section entries. */
    @FunctionalInterface
    public interface DirtyEntryVisitor {
        void accept(long sectionKey, int dirtyFlags, long generation, byte residentLod);
    }

    /** Zero-allocation predicate deciding whether a settled section needs a Clipmap LOD transition. */
    @FunctionalInterface
    public interface ResidentLodPredicate {
        boolean needsLodTransition(long sectionKey, byte residentLod, boolean isEmpty);
    }

    private long[] keys;
    private byte[] slotOccupancy;
    private byte[] states;
    private byte[] dirtyFlags;
    private byte[] residentLods;
    private byte[] inFlightLods;
    private byte[] gpuPresence;
    private long[] generations;
    private int[] dirtySlotList;
    private int[] slotToDirtyIdx;
    private int mask;
    private int size;
    private int usedSlots;
    private int dirtyCount;
    private long dirtyVersion;
    private int dirtyScanCursor;
    private boolean anyHighPriorityDirty;
    private int residentCount;
    private int pressureEvictedCount;
    private volatile long worldEpoch;
    private long nextGeneration;
    private boolean iteratingDirty;

    private final MpscSectionDropRing dropRing = new MpscSectionDropRing();
    private final MpscSectionDropRing.DropConsumer dropConsumer = this::applyInFlightBackToDirty;
    private final SeqlockedColumnTopTable columnTopTable = new SeqlockedColumnTopTable(INITIAL_COLUMN_CAPACITY);

    public ChunkResidencyTable() {
        this(INITIAL_CAPACITY);
    }

    public ChunkResidencyTable(int initialCapacity) {
        int cap = Integer.highestOneBit(Math.max(16, initialCapacity) - 1) << 1;
        allocateTables(cap);
    }

    /** Packs 2D chunk coordinates {@code (chunkX, chunkZ)} into a collision-free 64-bit key. */
    public static long packColumnPos(int chunkX, int chunkZ) {
        return (((long) chunkX) << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    /** Packs {@code (sx, sy, sz)} using Minecraft's exact {@code SectionPos.asLong} bit layout. */
    public static long packSectionPos(int sx, int sy, int sz) {
        return (((long) sx & 0x3FFFFFL) << 42)
                | (((long) sz & 0x3FFFFFL) << 20)
                | ((long) sy & 0xFFFFFL);
    }

    /** Unpacks signed 22-bit section X from {@link #packSectionPos(int, int, int)}. */
    public static int unpackX(long packed) {
        return (int) (packed >> 42);
    }

    /** Unpacks signed 20-bit section Y from {@link #packSectionPos(int, int, int)}. */
    public static int unpackY(long packed) {
        return (int) ((packed << 44) >> 44);
    }

    /** Unpacks signed 22-bit section Z from {@link #packSectionPos(int, int, int)}. */
    public static int unpackZ(long packed) {
        return (int) ((packed << 22) >> 42);
    }

    public long worldEpoch() {
        return worldEpoch;
    }

    /** Monotonic version incremented whenever the dirty set changes (for O(1) dirty-count caching). */
    public long dirtyVersion() {
        drainPendingWorkerEvents();
        return dirtyVersion;
    }

    public int size() {
        drainPendingWorkerEvents();
        return size;
    }

    public int dirtyCount() {
        drainPendingWorkerEvents();
        return dirtyCount;
    }

    public int residentCount() {
        drainPendingWorkerEvents();
        return residentCount;
    }

    public int pressureEvictedCount() {
        drainPendingWorkerEvents();
        return pressureEvictedCount;
    }

    public byte stateOf(long sectionKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(sectionKey);
        return idx >= 0 ? states[idx] : STATE_UNLOADED;
    }

    public int dirtyFlagsOf(long sectionKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(sectionKey);
        return idx >= 0 ? (dirtyFlags[idx] & 0xFF) : 0;
    }

    public long generationOf(long sectionKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(sectionKey);
        return idx >= 0 ? generations[idx] : 0L;
    }

    public byte residentLodOf(long sectionKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(sectionKey);
        return idx >= 0 ? residentLods[idx] : 0;
    }

    /** Returns the target Clipmap LOD currently in flight for {@code sectionKey}. */
    public byte inFlightLodOf(long sectionKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(sectionKey);
        return idx >= 0 ? inFlightLods[idx] : 0;
    }

    /** Returns {@code true} if this section currently owns (or last uploaded) a GPU slot. */
    public boolean hasGpuSlot(long sectionKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(sectionKey);
        return idx >= 0 && gpuPresence[idx] != 0;
    }

    /** Marks a section dirty with {@code flags}, advancing its table-wide monotonic generation. */
    public long markSectionDirty(int sx, int sy, int sz, int flags) {
        return markSectionDirty(packSectionPos(sx, sy, sz), flags);
    }

    /** Marks a packed section coordinate dirty with {@code flags}, advancing its table-wide monotonic generation. */
    public long markSectionDirty(long sectionKey, int flags) {
        drainPendingWorkerEvents();
        int cleanFlags = (flags & 0xFF) == 0 ? DIRTY_GEO : (flags & 0xFF);
        int idx = findOrInsertSlot(sectionKey);
        byte prevState = states[idx];
        if (prevState == STATE_RESIDENT) {
            residentCount--;
        } else if (prevState == STATE_PRESSURE_EVICTED) {
            pressureEvictedCount--;
        }
        states[idx] = STATE_DIRTY;
        addDirtySlot(idx);
        dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | cleanFlags);
        if ((cleanFlags & DIRTY_HIGH_PRIORITY) != 0) {
            anyHighPriorityDirty = true;
        }
        long nextGen = ++nextGeneration;
        generations[idx] = nextGen;
        return nextGen;
    }

    /**
     * Marks an already-tracked ({@code STATE_RESIDENT} or {@code STATE_IN_FLIGHT}) section dirty
     * without inserting unloaded sections (used for neighbor chunk-border & light-halo updates).
     */
    public boolean markDirtyIfTracked(int sx, int sy, int sz, int flags) {
        drainPendingWorkerEvents();
        int idx = findSlot(packSectionPos(sx, sy, sz));
        if (idx < 0) {
            return false;
        }
        byte st = states[idx];
        if (st != STATE_RESIDENT && st != STATE_IN_FLIGHT && st != STATE_PRESSURE_EVICTED && gpuPresence[idx] == 0) {
            return false;
        }
        int cleanFlags = (flags & 0xFF) == 0 ? DIRTY_GEO : (flags & 0xFF);
        if (st == STATE_RESIDENT) {
            residentCount--;
        } else if (st == STATE_PRESSURE_EVICTED) {
            pressureEvictedCount--;
        }
        states[idx] = STATE_DIRTY;
        addDirtySlot(idx);
        dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | cleanFlags);
        if ((cleanFlags & DIRTY_HIGH_PRIORITY) != 0) {
            anyHighPriorityDirty = true;
        }
        generations[idx] = ++nextGeneration;
        return true;
    }

    /** Marks an entire loaded chunk column {@code [minSecY..maxSecY]} dirty for geometry streaming. */
    public void markChunkColumnLoaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        drainPendingWorkerEvents();
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            markSectionDirty(packSectionPos(chunkX, sy, chunkZ), DIRTY_GEO);
        }
    }

    /** Removes all sections belonging to unloaded chunk column {@code (chunkX, chunkZ)}. */
    public int markChunkColumnUnloaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        drainPendingWorkerEvents();
        clearColumnTopSectionY(chunkX, chunkZ);
        int removed = 0;
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            if (removeSectionInternal(packSectionPos(chunkX, sy, chunkZ))) {
                removed++;
            }
        }
        return removed;
    }

    /** Records the highest non-air section Y for column {@code (chunkX, chunkZ)} to gate subsurface caves. */
    public void setColumnTopSectionY(int chunkX, int chunkZ, int topSecY) {
        if (topSecY == UNKNOWN_TOP_SECTION_Y) {
            clearColumnTopSectionY(chunkX, chunkZ);
            return;
        }
        columnTopTable.put(packColumnPos(chunkX, chunkZ), topSecY);
    }

    /** Lock-free thread-safe read of the highest non-air section Y for {@code (chunkX, chunkZ)}. */
    public int columnTopSectionY(int chunkX, int chunkZ) {
        return columnTopTable.get(packColumnPos(chunkX, chunkZ));
    }

    /** Removes any recorded top section Y for {@code (chunkX, chunkZ)}. */
    public void clearColumnTopSectionY(int chunkX, int chunkZ) {
        columnTopTable.remove(packColumnPos(chunkX, chunkZ));
    }

    /**
     * Returns {@code true} if this column's own surface/canopy cap ({@code topSy} or {@code topSy - 1})
     * is still {@code STATE_DIRTY} or {@code STATE_IN_FLIGHT} without an existing GPU slot.
     * Inspects strictly this column (never {@code 3×3} neighbors) so cliff/valley borders never stall.
     */
    public boolean isColumnSurfaceCapPending(int chunkX, int chunkZ, int topSy) {
        return isCapSectionPending(packSectionPos(chunkX, topSy, chunkZ))
                || isCapSectionPending(packSectionPos(chunkX, topSy - 1, chunkZ));
    }

    private boolean isCapSectionPending(long key) {
        int idx = findSlot(key);
        if (idx < 0 || gpuPresence[idx] != 0) {
            return false;
        }
        byte st = states[idx];
        return st == STATE_DIRTY || st == STATE_IN_FLIGHT;
    }

    /** Removes a single section from the residency table. */
    public boolean removeSection(long sectionKey) {
        drainPendingWorkerEvents();
        return removeSectionInternal(sectionKey);
    }

    private boolean removeSectionInternal(long sectionKey) {
        int idx = findSlot(sectionKey);
        if (idx < 0) {
            return false;
        }
        byte prev = states[idx];
        if (prev == STATE_DIRTY) {
            removeDirtySlot(idx);
        } else if (prev == STATE_RESIDENT) {
            residentCount--;
        } else if (prev == STATE_PRESSURE_EVICTED) {
            pressureEvictedCount--;
        }
        slotOccupancy[idx] = SLOT_TOMBSTONE;
        keys[idx] = 0L;
        states[idx] = STATE_UNLOADED;
        dirtyFlags[idx] = 0;
        residentLods[idx] = 0;
        inFlightLods[idx] = 0;
        gpuPresence[idx] = 0;
        generations[idx] = 0L;
        size--;
        return true;
    }

    /**
     * Transitions a {@code DIRTY} entry to {@code IN_FLIGHT} for {@code LOD 0}, clearing its queued
     * dirty mask and returning the captured generation (or {@code -1L} if no longer dirty).
     */
    public long markInFlight(long sectionKey) {
        return markInFlight(sectionKey, (byte) 0);
    }

    /**
     * Transitions a {@code DIRTY} entry to {@code IN_FLIGHT} recording {@code targetLod}, clearing
     * its queued dirty mask and returning the captured generation (or {@code -1L} if no longer dirty).
     */
    public long markInFlight(long sectionKey, byte targetLod) {
        drainPendingWorkerEvents();
        int idx = findSlot(sectionKey);
        if (idx < 0 || states[idx] != STATE_DIRTY) {
            return -1L;
        }
        removeDirtySlot(idx);
        states[idx] = STATE_IN_FLIGHT;
        inFlightLods[idx] = targetLod;
        dirtyFlags[idx] = 0;
        return generations[idx];
    }

    /**
     * Records a completed worker/upload result guarded by {@code (epoch, generation)}. If a newer
     * edit dirtied the section while it was in flight ({@code generation != currentGeneration}),
     * the section stays {@code DIRTY} so no live edit is ever dropped.
     */
    public boolean markCompleted(
            long sectionKey, long epoch, long generation, byte lod, boolean empty) {
        drainPendingWorkerEvents();
        if (epoch != worldEpoch) {
            return false;
        }
        int idx = findSlot(sectionKey);
        if (idx < 0 || generations[idx] != generation) {
            return false;
        }
        applyCompletionAt(idx, lod, empty);
        return true;
    }

    /**
     * Commits an actual GPU upload or empty-section eviction outcome for an {@code IN_FLIGHT} entry.
     * Guards against dual-writer LOD races (e.g. a {@code .vclod} macro proxy uploading while live
     * {@code LOD 0} is in flight): mismatched-LOD uploads record temporary {@code gpuPresence} and
     * {@code residentLods} without completing {@code STATE_IN_FLIGHT} or clearing {@code STATE_DIRTY}.
     */
    public boolean markUploadOutcome(long sectionKey, byte lod, boolean uploaded, boolean empty) {
        drainPendingWorkerEvents();
        int idx = findSlot(sectionKey);
        if (idx < 0) {
            return false;
        }
        boolean inFlight = states[idx] == STATE_IN_FLIGHT;
        boolean lodMatchesInFlight = !inFlight || inFlightLods[idx] == lod;
        if (empty) {
            if (inFlight && !lodMatchesInFlight) {
                return false;
            }
            gpuPresence[idx] = 0;
            if (inFlight) {
                applyCompletionAt(idx, lod, true);
            }
            return true;
        }
        if (uploaded) {
            gpuPresence[idx] = 1;
            residentLods[idx] = lod;
            if (inFlight && lodMatchesInFlight) {
                applyCompletionAt(idx, lod, false);
            }
            return true;
        }
        if (inFlight && lodMatchesInFlight) {
            states[idx] = STATE_PRESSURE_EVICTED;
            dirtyFlags[idx] = 0;
            generations[idx] = ++nextGeneration;
            pressureEvictedCount++;
        }
        return false;
    }

    /**
     * Lock-free MPSC producer entry point: enqueues a worker drop/prune event so an {@code IN_FLIGHT}
     * section returns to {@code DIRTY} on the Render Thread without ever blocking on a monitor.
     */
    public boolean markInFlightBackToDirty(long sectionKey, int restoredFlags) {
        int cleanFlags = (restoredFlags & 0xFF) == 0 ? DIRTY_GEO : (restoredFlags & 0xFF);
        dropRing.offer(sectionKey, worldEpoch, cleanFlags);
        return true;
    }

    /** Drains all lock-free MPSC worker drop events onto the Render Thread's residency table. */
    public int drainPendingWorkerEvents() {
        return iteratingDirty ? 0 : dropRing.drain(dropConsumer);
    }

    private void applyInFlightBackToDirty(long sectionKey, long eventEpoch, int restoredFlags) {
        if (eventEpoch != worldEpoch) {
            return;
        }
        int idx = findSlot(sectionKey);
        if (idx < 0 || states[idx] != STATE_IN_FLIGHT) {
            return;
        }
        states[idx] = STATE_DIRTY;
        dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | restoredFlags);
        addDirtySlot(idx);
    }

    /** Re-marks an in-flight section as {@code DIRTY} when cancelled/backpressured (generation-checked). */
    public boolean markCancelled(long sectionKey, long epoch, long generation, int restoredFlags) {
        drainPendingWorkerEvents();
        if (epoch != worldEpoch) {
            return false;
        }
        int idx = findSlot(sectionKey);
        if (idx < 0 || generations[idx] != generation || states[idx] != STATE_IN_FLIGHT) {
            return false;
        }
        states[idx] = STATE_DIRTY;
        dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | ((restoredFlags & 0xFF) == 0 ? DIRTY_GEO : restoredFlags));
        addDirtySlot(idx);
        return true;
    }

    /**
     * Synchronizes GPU arena eviction (retention or slab pressure) for a section whose chunk is
     * still loaded: clears {@code gpuPresence} and transitions {@code RESIDENT -> STATE_PRESSURE_EVICTED}.
     */
    public boolean markEvictedFromArena(long sectionKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(sectionKey);
        if (idx < 0) {
            return false;
        }
        gpuPresence[idx] = 0;
        if (states[idx] == STATE_RESIDENT) {
            residentCount--;
            states[idx] = STATE_PRESSURE_EVICTED;
            dirtyFlags[idx] = 0;
            generations[idx] = ++nextGeneration;
            pressureEvictedCount++;
            return true;
        }
        return false;
    }

    /**
     * Readmits up to {@code maxCount} {@code STATE_PRESSURE_EVICTED} sections matching {@code predicate}
     * back to {@code STATE_DIRTY} once arena pool utilization falls below the 75% Schmidt-trigger threshold.
     */
    public int readmitPressureEvicted(java.util.function.LongPredicate predicate, int maxCount) {
        drainPendingWorkerEvents();
        if (pressureEvictedCount == 0 || maxCount <= 0) {
            return 0;
        }
        int readmitted = 0;
        for (int i = 0; i < keys.length && readmitted < maxCount; i++) {
            if (slotOccupancy[i] == SLOT_OCCUPIED && states[i] == STATE_PRESSURE_EVICTED) {
                if (predicate == null || predicate.test(keys[i])) {
                    pressureEvictedCount--;
                    states[i] = STATE_DIRTY;
                    dirtyFlags[i] = (byte) ((dirtyFlags[i] & 0xFF) | DIRTY_GEO);
                    generations[i] = ++nextGeneration;
                    addDirtySlot(i);
                    readmitted++;
                }
            }
        }
        return readmitted;
    }

    /** Returns {@code true} if any high-priority player edit section may currently be {@code STATE_DIRTY}. */
    public boolean hasHighPriorityDirty() {
        return anyHighPriorityDirty && dirtyCount > 0;
    }

    public void forEachDirtyBounded(int maxEntries, DirtyEntryVisitor visitor) {
        drainPendingWorkerEvents();
        int count = dirtyCount;
        if (count == 0) { anyHighPriorityDirty = false; return; }
        if (count <= maxEntries) { forEachDirty(visitor); return; }
        iteratingDirty = true;
        try {
            int start = dirtyScanCursor >= count ? 0 : dirtyScanCursor;
            for (int k = 0; k < maxEntries; k++) {
                int idx = dirtySlotList[(start + k) % count];
                visitor.accept(keys[idx], dirtyFlags[idx] & 0xFF, generations[idx], residentLods[idx]);
            }
            dirtyScanCursor = (start + maxEntries) % count;
            if (anyHighPriorityDirty) {
                boolean foundHigh = false;
                for (int i = 0; i < count; i++) {
                    int idx = dirtySlotList[i], fl = dirtyFlags[idx] & 0xFF;
                    if ((fl & DIRTY_HIGH_PRIORITY) != 0) {
                        foundHigh = true;
                        visitor.accept(keys[idx], fl, generations[idx], residentLods[idx]);
                    }
                }
                anyHighPriorityDirty = foundHigh;
            }
        } finally { iteratingDirty = false; }
    }

    /** Visits every {@code STATE_DIRTY} entry sequentially in {@code O(dirtyCount)} with zero allocations. */
    /** Returns {@code true} if at least one {@code STATE_DIRTY} section lies within {@code maxChebDist} XZ chunks. */
    public boolean hasDirtyWithinChebyshevXz(int camSecX, int camSecZ, int maxChebDist) {
        drainPendingWorkerEvents();
        int count = dirtyCount;
        if (count == 0) {
            return false;
        }
        int[] list = dirtySlotList;
        long[] keyArr = keys;
        for (int i = 0; i < count; i++) {
            long key = keyArr[list[i]];
            int sx = unpackX(key);
            int sz = unpackZ(key);
            if (Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)) <= maxChebDist) {
                return true;
            }
        }
        return false;
    }

    public void forEachDirty(DirtyEntryVisitor visitor) {
        drainPendingWorkerEvents();
        int count = dirtyCount;
        if (count == 0) {
            return;
        }
        iteratingDirty = true;
        try {
            int[] list = dirtySlotList;
            long[] keyArr = keys;
            byte[] flagArr = dirtyFlags;
            long[] genArr = generations;
            byte[] lodArr = residentLods;
            for (int i = 0; i < count; i++) {
                int idx = list[i];
                visitor.accept(keyArr[idx], flagArr[idx] & 0xFF, genArr[idx], lodArr[idx]);
            }
        } finally {
            iteratingDirty = false;
        }
    }

    /**
     * Transitions settled {@code STATE_RESIDENT} sections (and coarse {@code LOD > 0} {@code STATE_EMPTY}
     * sections) back to {@code STATE_DIRTY} whenever {@code predicate} reports a Clipmap LOD ring
     * transition, preserving {@code gpuPresence} and {@code residentLods} until the new LOD uploads.
     *
     * @return number of sections re-queued for LOD transition
     */
    public int reDirtyMismatchedLods(ResidentLodPredicate predicate) {
        drainPendingWorkerEvents();
        if (size == 0 || predicate == null) {
            return 0;
        }
        int requeued = 0;
        for (int i = 0; i < keys.length; i++) {
            if (slotOccupancy[i] != SLOT_OCCUPIED) {
                continue;
            }
            byte st = states[i];
            boolean isEmpty = st == STATE_EMPTY;
            if (st != STATE_RESIDENT && !(isEmpty && (residentLods[i] & 0xFF) > 0)) {
                continue;
            }
            if (predicate.needsLodTransition(keys[i], residentLods[i], isEmpty)) {
                if (st == STATE_RESIDENT) {
                    residentCount--;
                }
                states[i] = STATE_DIRTY;
                dirtyFlags[i] = (byte) ((dirtyFlags[i] & 0xFF) | DIRTY_GEO);
                generations[i] = ++nextGeneration;
                addDirtySlot(i);
                requeued++;
            }
        }
        return requeued;
    }

    /** Clears all residency entries and advances {@code worldEpoch} on dimension change or unload. */
    public long resetWorld() {
        long nextEpoch = worldEpoch + 1L;
        worldEpoch = nextEpoch;
        drainPendingWorkerEvents();
        Arrays.fill(slotOccupancy, SLOT_EMPTY);
        Arrays.fill(keys, 0L);
        Arrays.fill(states, STATE_UNLOADED);
        Arrays.fill(dirtyFlags, (byte) 0);
        Arrays.fill(residentLods, (byte) 0);
        Arrays.fill(inFlightLods, (byte) 0);
        Arrays.fill(gpuPresence, (byte) 0);
        Arrays.fill(generations, 0L);
        Arrays.fill(slotToDirtyIdx, -1);
        size = 0;
        usedSlots = 0;
        dirtyCount = 0;
        residentCount = 0;
        pressureEvictedCount = 0;
        columnTopTable.clear();
        dirtyVersion++;
        return nextEpoch;
    }

    private void addDirtySlot(int idx) {
        if (slotToDirtyIdx[idx] >= 0) {
            return;
        }
        int pos = dirtyCount++;
        dirtySlotList[pos] = idx;
        slotToDirtyIdx[idx] = pos;
        dirtyVersion++;
    }

    private void removeDirtySlot(int idx) {
        int pos = slotToDirtyIdx[idx];
        if (pos < 0) {
            return;
        }
        int lastPos = --dirtyCount;
        if (pos != lastPos) {
            int movedSlot = dirtySlotList[lastPos];
            dirtySlotList[pos] = movedSlot;
            slotToDirtyIdx[movedSlot] = pos;
        }
        slotToDirtyIdx[idx] = -1;
        dirtyVersion++;
    }

    private void applyCompletionAt(int idx, byte lod, boolean empty) {
        byte prev = states[idx];
        if (prev == STATE_DIRTY) {
            removeDirtySlot(idx);
        } else if (prev == STATE_RESIDENT) {
            residentCount--;
        } else if (prev == STATE_PRESSURE_EVICTED) {
            pressureEvictedCount--;
        }
        residentLods[idx] = lod;
        if (empty) {
            states[idx] = STATE_RESIDENT_EMPTY;
            gpuPresence[idx] = 0;
        } else {
            states[idx] = STATE_RESIDENT;
            gpuPresence[idx] = 1;
            residentCount++;
        }
    }

    private void allocateTables(int capacity) {
        this.keys = new long[capacity]; this.slotOccupancy = new byte[capacity];
        this.states = new byte[capacity]; this.dirtyFlags = new byte[capacity];
        this.residentLods = new byte[capacity]; this.inFlightLods = new byte[capacity];
        this.gpuPresence = new byte[capacity];
        this.generations = new long[capacity]; this.dirtySlotList = new int[capacity];
        this.slotToDirtyIdx = new int[capacity];
        Arrays.fill(this.slotToDirtyIdx, -1);
        this.mask = capacity - 1;
        this.size = this.usedSlots = this.dirtyCount = this.dirtyScanCursor = this.residentCount = this.pressureEvictedCount = 0;
        this.anyHighPriorityDirty = false;
    }

    private int findSlot(long key) {
        int slot = mixHash(key) & mask;
        while (true) {
            byte occ = slotOccupancy[slot];
            if (occ == SLOT_EMPTY) return -1;
            if (occ == SLOT_OCCUPIED && keys[slot] == key) return slot;
            slot = (slot + 1) & mask;
        }
    }

    private int findOrInsertSlot(long key) {
        if ((usedSlots + 1) * 10 >= keys.length * 7) {
            rehash(size * 2 >= keys.length ? keys.length * 2 : keys.length);
        }
        int slot = mixHash(key) & mask, firstTombstone = -1;
        while (true) {
            byte occ = slotOccupancy[slot];
            if (occ == SLOT_OCCUPIED && keys[slot] == key) return slot;
            if (occ == SLOT_TOMBSTONE && firstTombstone < 0) firstTombstone = slot;
            else if (occ == SLOT_EMPTY) {
                int target = firstTombstone >= 0 ? firstTombstone : slot;
                if (firstTombstone < 0) usedSlots++;
                slotOccupancy[target] = SLOT_OCCUPIED; keys[target] = key; states[target] = STATE_UNLOADED;
                dirtyFlags[target] = residentLods[target] = inFlightLods[target] = gpuPresence[target] = 0;
                generations[target] = 0L; slotToDirtyIdx[target] = -1;
                size++;
                return target;
            }
            slot = (slot + 1) & mask;
        }
    }

    private void rehash(int newCapacity) {
        long[] oldKeys = keys, oldGens = generations;
        byte[] oldOcc = slotOccupancy, oldStates = states, oldDirty = dirtyFlags,
                oldLods = residentLods, oldInFlightLods = inFlightLods, oldGpu = gpuPresence;
        int oldRes = residentCount, oldEvict = pressureEvictedCount;
        allocateTables(newCapacity);
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldOcc[i] != SLOT_OCCUPIED) continue;
            long k = oldKeys[i];
            int slot = mixHash(k) & mask;
            while (slotOccupancy[slot] != SLOT_EMPTY) slot = (slot + 1) & mask;
            slotOccupancy[slot] = SLOT_OCCUPIED; keys[slot] = k; states[slot] = oldStates[i];
            dirtyFlags[slot] = oldDirty[i]; residentLods[slot] = oldLods[i];
            inFlightLods[slot] = oldInFlightLods[i];
            gpuPresence[slot] = oldGpu[i]; generations[slot] = oldGens[i];
            if (oldStates[i] == STATE_DIRTY) {
                addDirtySlot(slot);
                if ((oldDirty[i] & DIRTY_HIGH_PRIORITY) != 0) anyHighPriorityDirty = true;
            }
            size++; usedSlots++;
        }
        residentCount = oldRes; pressureEvictedCount = oldEvict;
    }

    static int mixHash(long k) {
        long h = k * 0x9E3779B97F4A7C15L;
        return (int) (h ^ (h >>> 32));
    }
}
