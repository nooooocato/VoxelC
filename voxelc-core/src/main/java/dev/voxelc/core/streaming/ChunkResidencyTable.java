package dev.voxelc.core.streaming;

import java.util.Arrays;

/**
 * Pure primitive open-addressed hash table tracking authoritative world-section residency,
 * dirty flags, monotonic table-wide generations, GPU slot presence, and Clipmap LOD levels
 * keyed strictly by 64-bit packed section coordinates (matching Minecraft's {@code SectionPos.asLong}).
 *
 * <p>Uses a dedicated {@code slotOccupancy} array so all 64-bit {@code long} keys are collision-free
 * (no magic key sentinels) and a table-wide monotonic {@code nextGeneration} counter to eliminate
 * unload/reload ABA races ({@code FR-4}).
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
    private byte[] gpuPresence;
    private long[] generations;
    private int mask;
    private int size;
    private int usedSlots;
    private int dirtyCount;
    private int residentCount;
    private int pressureEvictedCount;
    private long worldEpoch;
    private long nextGeneration;

    // Zero-allocation primitive open-addressed column table: packed (cx, cz) -> topNonAirSecY.
    private long[] colKeys;
    private byte[] colOccupancy;
    private short[] colTopSy;
    private int colMask;
    private int colSize;
    private int colUsedSlots;

    public ChunkResidencyTable() {
        this(INITIAL_CAPACITY);
    }

    public ChunkResidencyTable(int initialCapacity) {
        int cap = Integer.highestOneBit(Math.max(16, initialCapacity) - 1) << 1;
        allocateTables(cap);
        allocateColumnTable(INITIAL_COLUMN_CAPACITY);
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

    public synchronized long worldEpoch() {
        return worldEpoch;
    }

    public synchronized int size() {
        return size;
    }

    public synchronized int dirtyCount() {
        return dirtyCount;
    }

    public synchronized int residentCount() {
        return residentCount;
    }

    public synchronized int pressureEvictedCount() {
        return pressureEvictedCount;
    }

    public synchronized byte stateOf(long sectionKey) {
        int idx = findSlot(sectionKey);
        return idx >= 0 ? states[idx] : STATE_UNLOADED;
    }

    public synchronized int dirtyFlagsOf(long sectionKey) {
        int idx = findSlot(sectionKey);
        return idx >= 0 ? (dirtyFlags[idx] & 0xFF) : 0;
    }

    public synchronized long generationOf(long sectionKey) {
        int idx = findSlot(sectionKey);
        return idx >= 0 ? generations[idx] : 0L;
    }

    public synchronized byte residentLodOf(long sectionKey) {
        int idx = findSlot(sectionKey);
        return idx >= 0 ? residentLods[idx] : 0;
    }

    /** Returns {@code true} if this section currently owns (or last uploaded) a GPU slot. */
    public synchronized boolean hasGpuSlot(long sectionKey) {
        int idx = findSlot(sectionKey);
        return idx >= 0 && gpuPresence[idx] != 0;
    }

    /** Marks a section dirty with {@code flags}, advancing its table-wide monotonic generation. */
    public synchronized long markSectionDirty(int sx, int sy, int sz, int flags) {
        return markSectionDirty(packSectionPos(sx, sy, sz), flags);
    }

    /** Marks a packed section coordinate dirty with {@code flags}, advancing its table-wide monotonic generation. */
    public synchronized long markSectionDirty(long sectionKey, int flags) {
        int cleanFlags = (flags & 0xFF) == 0 ? DIRTY_GEO : (flags & 0xFF);
        int idx = findOrInsertSlot(sectionKey);
        byte prevState = states[idx];
        if (prevState == STATE_RESIDENT) {
            residentCount--;
        } else if (prevState == STATE_PRESSURE_EVICTED) {
            pressureEvictedCount--;
        }
        if (prevState != STATE_DIRTY) {
            dirtyCount++;
        }
        states[idx] = STATE_DIRTY;
        dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | cleanFlags);
        long nextGen = ++nextGeneration;
        generations[idx] = nextGen;
        return nextGen;
    }

    /**
     * Marks an already-tracked ({@code STATE_RESIDENT} or {@code STATE_IN_FLIGHT}) section dirty
     * without inserting unloaded sections (used for neighbor chunk-border & light-halo updates).
     */
    public synchronized boolean markDirtyIfTracked(int sx, int sy, int sz, int flags) {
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
        if (st != STATE_DIRTY) {
            dirtyCount++;
        }
        states[idx] = STATE_DIRTY;
        dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | cleanFlags);
        generations[idx] = ++nextGeneration;
        return true;
    }

    /** Marks an entire loaded chunk column {@code [minSecY..maxSecY]} dirty for geometry streaming. */
    public synchronized void markChunkColumnLoaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            markSectionDirty(packSectionPos(chunkX, sy, chunkZ), DIRTY_GEO);
        }
    }

    /** Removes all sections belonging to unloaded chunk column {@code (chunkX, chunkZ)}. */
    public synchronized int markChunkColumnUnloaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        clearColumnTopSectionY(chunkX, chunkZ);
        int removed = 0;
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            if (removeSection(packSectionPos(chunkX, sy, chunkZ))) {
                removed++;
            }
        }
        return removed;
    }

    /** Records the highest non-air section Y for column {@code (chunkX, chunkZ)} to gate subsurface caves. */
    public synchronized void setColumnTopSectionY(int chunkX, int chunkZ, int topSecY) {
        if (topSecY == UNKNOWN_TOP_SECTION_Y) {
            clearColumnTopSectionY(chunkX, chunkZ);
            return;
        }
        int idx = findOrInsertColumnSlot(packColumnPos(chunkX, chunkZ));
        colTopSy[idx] = (short) Math.clamp(topSecY, Short.MIN_VALUE, Short.MAX_VALUE);
    }

    /** Returns the highest non-air section Y for {@code (chunkX, chunkZ)}, or {@link #UNKNOWN_TOP_SECTION_Y}. */
    public synchronized int columnTopSectionY(int chunkX, int chunkZ) {
        int idx = findColumnSlot(packColumnPos(chunkX, chunkZ));
        return idx >= 0 ? colTopSy[idx] : UNKNOWN_TOP_SECTION_Y;
    }

    /** Removes any recorded top section Y for {@code (chunkX, chunkZ)}. */
    public synchronized void clearColumnTopSectionY(int chunkX, int chunkZ) {
        int idx = findColumnSlot(packColumnPos(chunkX, chunkZ));
        if (idx >= 0) {
            colOccupancy[idx] = SLOT_TOMBSTONE;
            colKeys[idx] = 0L;
            colTopSy[idx] = 0;
            colSize--;
        }
    }

    /**
     * Returns {@code true} if the surface/canopy cap ({@code topSy} or {@code topSy - 1}) of column
     * {@code (chunkX, chunkZ)} is still {@code STATE_DIRTY} or {@code STATE_IN_FLIGHT} without an
     * existing GPU slot, indicating subsurface caves below it should wait for the surface cap first.
     */
    public synchronized boolean isColumnSurfaceCapPending(int chunkX, int chunkZ, int topSy) {
        if (isCapSectionPending(packSectionPos(chunkX, topSy, chunkZ))
                || isCapSectionPending(packSectionPos(chunkX, topSy - 1, chunkZ))) {
            return true;
        }
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                int colIdx = findColumnSlot(packColumnPos(chunkX + dx, chunkZ + dz));
                if (colIdx >= 0) {
                    int nTop = colTopSy[colIdx];
                    if (isCapSectionPending(packSectionPos(chunkX + dx, nTop, chunkZ + dz))) {
                        return true;
                    }
                }
            }
        }
        return false;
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
    public synchronized boolean removeSection(long sectionKey) {
        int idx = findSlot(sectionKey);
        if (idx < 0) {
            return false;
        }
        byte prev = states[idx];
        if (prev == STATE_DIRTY) {
            dirtyCount--;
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
        gpuPresence[idx] = 0;
        generations[idx] = 0L;
        size--;
        return true;
    }

    /**
     * Transitions a {@code DIRTY} entry to {@code IN_FLIGHT}, clearing its queued dirty mask and
     * returning the captured generation (or {@code -1L} if no longer dirty).
     */
    public synchronized long markInFlight(long sectionKey) {
        int idx = findSlot(sectionKey);
        if (idx < 0 || states[idx] != STATE_DIRTY) {
            return -1L;
        }
        dirtyCount--;
        states[idx] = STATE_IN_FLIGHT;
        dirtyFlags[idx] = 0;
        return generations[idx];
    }

    /**
     * Records a completed worker/upload result guarded by {@code (epoch, generation)}. If a newer
     * edit dirtied the section while it was in flight ({@code generation != currentGeneration}),
     * the section stays {@code DIRTY} so no live edit is ever dropped.
     */
    public synchronized boolean markCompleted(
            long sectionKey, long epoch, long generation, byte lod, boolean empty) {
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
     * If a newer edit already re-dirtied the entry ({@code STATE_DIRTY}), updates {@code gpuPresence}
     * without clearing {@code STATE_DIRTY} so the newer edit still streams.
     */
    public synchronized boolean markUploadOutcome(long sectionKey, byte lod, boolean uploaded, boolean empty) {
        int idx = findSlot(sectionKey);
        if (idx < 0) {
            return false;
        }
        if (empty) {
            gpuPresence[idx] = 0;
            if (states[idx] == STATE_IN_FLIGHT) {
                applyCompletionAt(idx, lod, true);
            }
            return true;
        }
        if (uploaded) {
            gpuPresence[idx] = 1;
            if (states[idx] == STATE_IN_FLIGHT) {
                applyCompletionAt(idx, lod, false);
            }
            return true;
        }
        // Upload rejected (arena slab full or Schmidt-trigger backpressure):
        // Transition IN_FLIGHT -> STATE_PRESSURE_EVICTED (NEVER immediate STATE_DIRTY) to prevent eviction livelock.
        if (states[idx] == STATE_IN_FLIGHT) {
            states[idx] = STATE_PRESSURE_EVICTED;
            dirtyFlags[idx] = 0;
            generations[idx] = ++nextGeneration;
            pressureEvictedCount++;
        }
        return false;
    }

    /**
     * Re-marks an {@code IN_FLIGHT} section back to {@code DIRTY} when dropped/pruned/backpressured
     * in {@code TerrainCoordinator} so zero loaded sections are ever stranded in {@code IN_FLIGHT}.
     */
    public synchronized boolean markInFlightBackToDirty(long sectionKey, int restoredFlags) {
        int idx = findSlot(sectionKey);
        if (idx < 0 || states[idx] != STATE_IN_FLIGHT) {
            return false;
        }
        states[idx] = STATE_DIRTY;
        dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | ((restoredFlags & 0xFF) == 0 ? DIRTY_GEO : restoredFlags));
        dirtyCount++;
        return true;
    }

    /**
     * Re-marks an in-flight section as {@code DIRTY} when cancelled/backpressured (generation-checked).
     */
    public synchronized boolean markCancelled(long sectionKey, long epoch, long generation, int restoredFlags) {
        if (epoch != worldEpoch) {
            return false;
        }
        int idx = findSlot(sectionKey);
        if (idx < 0 || generations[idx] != generation || states[idx] != STATE_IN_FLIGHT) {
            return false;
        }
        states[idx] = STATE_DIRTY;
        dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | ((restoredFlags & 0xFF) == 0 ? DIRTY_GEO : restoredFlags));
        dirtyCount++;
        return true;
    }

    /**
     * Synchronizes GPU arena eviction (retention or slab pressure) for a section whose chunk is
     * still loaded: clears {@code gpuPresence} and transitions {@code RESIDENT -> STATE_PRESSURE_EVICTED}
     * (NEVER immediate {@code STATE_DIRTY}) to eliminate infinite eviction livelocks under high RD/3D packs.
     */
    public synchronized boolean markEvictedFromArena(long sectionKey) {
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
    public synchronized int readmitPressureEvicted(java.util.function.LongPredicate predicate, int maxCount) {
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
                    dirtyCount++;
                    readmitted++;
                }
            }
        }
        return readmitted;
    }

    /** Visits every {@code STATE_DIRTY} entry with zero boxing allocations. */
    public synchronized void forEachDirty(DirtyEntryVisitor visitor) {
        if (dirtyCount == 0) {
            return;
        }
        for (int i = 0; i < keys.length; i++) {
            if (slotOccupancy[i] == SLOT_OCCUPIED && states[i] == STATE_DIRTY) {
                visitor.accept(keys[i], dirtyFlags[i] & 0xFF, generations[i], residentLods[i]);
            }
        }
    }

    /**
     * Transitions settled {@code STATE_RESIDENT} sections (and coarse {@code LOD > 0} {@code STATE_EMPTY}
     * sections) back to {@code STATE_DIRTY} whenever {@code predicate} reports a Clipmap LOD ring
     * transition, preserving {@code gpuPresence} and {@code residentLods} until the new LOD uploads
     * so zero visual void flash occurs during refinement or coarsening.
     *
     * @return number of sections re-queued for LOD transition
     */
    public synchronized int reDirtyMismatchedLods(ResidentLodPredicate predicate) {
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
                dirtyCount++;
                requeued++;
            }
        }
        return requeued;
    }

    /** Clears all residency entries and advances {@code worldEpoch} on dimension change or unload. */
    public synchronized long resetWorld() {
        worldEpoch++;
        Arrays.fill(slotOccupancy, SLOT_EMPTY);
        Arrays.fill(keys, 0L);
        Arrays.fill(states, STATE_UNLOADED);
        Arrays.fill(dirtyFlags, (byte) 0);
        Arrays.fill(residentLods, (byte) 0);
        Arrays.fill(gpuPresence, (byte) 0);
        Arrays.fill(generations, 0L);
        size = 0;
        usedSlots = 0;
        dirtyCount = 0;
        residentCount = 0;
        pressureEvictedCount = 0;
        Arrays.fill(colOccupancy, SLOT_EMPTY);
        Arrays.fill(colKeys, 0L);
        Arrays.fill(colTopSy, (short) 0);
        colSize = 0;
        colUsedSlots = 0;
        return worldEpoch;
    }

    private void applyCompletionAt(int idx, byte lod, boolean empty) {
        byte prev = states[idx];
        if (prev == STATE_DIRTY) {
            dirtyCount--;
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
        this.keys = new long[capacity];
        this.slotOccupancy = new byte[capacity];
        this.states = new byte[capacity];
        this.dirtyFlags = new byte[capacity];
        this.residentLods = new byte[capacity];
        this.gpuPresence = new byte[capacity];
        this.generations = new long[capacity];
        this.mask = capacity - 1;
        this.size = 0;
        this.usedSlots = 0;
        this.dirtyCount = 0;
        this.residentCount = 0;
        this.pressureEvictedCount = 0;
    }

    private int findSlot(long key) {
        int slot = mixHash(key) & mask;
        while (true) {
            byte occ = slotOccupancy[slot];
            if (occ == SLOT_EMPTY) {
                return -1;
            }
            if (occ == SLOT_OCCUPIED && keys[slot] == key) {
                return slot;
            }
            slot = (slot + 1) & mask;
        }
    }

    private int findOrInsertSlot(long key) {
        if ((usedSlots + 1) * 10 >= keys.length * 7) {
            rehash(size * 2 >= keys.length ? keys.length * 2 : keys.length);
        }
        int slot = mixHash(key) & mask;
        int firstTombstone = -1;
        while (true) {
            byte occ = slotOccupancy[slot];
            if (occ == SLOT_OCCUPIED && keys[slot] == key) {
                return slot;
            }
            if (occ == SLOT_TOMBSTONE && firstTombstone < 0) {
                firstTombstone = slot;
            } else if (occ == SLOT_EMPTY) {
                int target = firstTombstone >= 0 ? firstTombstone : slot;
                if (firstTombstone < 0) {
                    usedSlots++;
                }
                slotOccupancy[target] = SLOT_OCCUPIED;
                keys[target] = key;
                states[target] = STATE_UNLOADED;
                dirtyFlags[target] = 0;
                residentLods[target] = 0;
                gpuPresence[target] = 0;
                generations[target] = 0L;
                size++;
                return target;
            }
            slot = (slot + 1) & mask;
        }
    }

    private void rehash(int newCapacity) {
        long[] oldKeys = keys;
        byte[] oldOcc = slotOccupancy;
        byte[] oldStates = states;
        byte[] oldDirty = dirtyFlags;
        byte[] oldLods = residentLods;
        byte[] oldGpu = gpuPresence;
        long[] oldGens = generations;
        int oldDirtyCount = dirtyCount;
        int oldResidentCount = residentCount;
        int oldPressureEvictedCount = pressureEvictedCount;

        allocateTables(newCapacity);
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldOcc[i] != SLOT_OCCUPIED) {
                continue;
            }
            long k = oldKeys[i];
            int slot = mixHash(k) & mask;
            while (slotOccupancy[slot] != SLOT_EMPTY) {
                slot = (slot + 1) & mask;
            }
            slotOccupancy[slot] = SLOT_OCCUPIED;
            keys[slot] = k;
            states[slot] = oldStates[i];
            dirtyFlags[slot] = oldDirty[i];
            residentLods[slot] = oldLods[i];
            gpuPresence[slot] = oldGpu[i];
            generations[slot] = oldGens[i];
            size++;
            usedSlots++;
        }
        dirtyCount = oldDirtyCount;
        residentCount = oldResidentCount;
        pressureEvictedCount = oldPressureEvictedCount;
    }

    private static int mixHash(long k) {
        long h = k * 0x9E3779B97F4A7C15L;
        return (int) (h ^ (h >>> 32));
    }

    private void allocateColumnTable(int capacity) {
        this.colKeys = new long[capacity];
        this.colOccupancy = new byte[capacity];
        this.colTopSy = new short[capacity];
        this.colMask = capacity - 1;
        this.colSize = 0;
        this.colUsedSlots = 0;
    }

    private int findColumnSlot(long colKey) {
        int slot = mixHash(colKey) & colMask;
        while (true) {
            byte occ = colOccupancy[slot];
            if (occ == SLOT_EMPTY) {
                return -1;
            }
            if (occ == SLOT_OCCUPIED && colKeys[slot] == colKey) {
                return slot;
            }
            slot = (slot + 1) & colMask;
        }
    }

    private int findOrInsertColumnSlot(long colKey) {
        if ((colUsedSlots + 1) * 10 >= colKeys.length * 7) {
            rehashColumns(colSize * 2 >= colKeys.length ? colKeys.length * 2 : colKeys.length);
        }
        int slot = mixHash(colKey) & colMask;
        int firstTombstone = -1;
        while (true) {
            byte occ = colOccupancy[slot];
            if (occ == SLOT_OCCUPIED && colKeys[slot] == colKey) {
                return slot;
            }
            if (occ == SLOT_TOMBSTONE && firstTombstone < 0) {
                firstTombstone = slot;
            } else if (occ == SLOT_EMPTY) {
                int target = firstTombstone >= 0 ? firstTombstone : slot;
                if (firstTombstone < 0) {
                    colUsedSlots++;
                }
                colOccupancy[target] = SLOT_OCCUPIED;
                colKeys[target] = colKey;
                colTopSy[target] = 0;
                colSize++;
                return target;
            }
            slot = (slot + 1) & colMask;
        }
    }

    private void rehashColumns(int newCap) {
        long[] oldKeys = colKeys;
        byte[] oldOcc = colOccupancy;
        short[] oldTop = colTopSy;
        allocateColumnTable(newCap);
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldOcc[i] != SLOT_OCCUPIED) {
                continue;
            }
            int slot = mixHash(oldKeys[i]) & colMask;
            while (colOccupancy[slot] != SLOT_EMPTY) {
                slot = (slot + 1) & colMask;
            }
            colOccupancy[slot] = SLOT_OCCUPIED;
            colKeys[slot] = oldKeys[i];
            colTopSy[slot] = oldTop[i];
            colSize++;
            colUsedSlots++;
        }
    }
}
