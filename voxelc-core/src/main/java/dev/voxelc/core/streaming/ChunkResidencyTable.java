package dev.voxelc.core.streaming;

import java.util.Arrays;

/**
 * Pure primitive open-addressed hash table tracking authoritative world-section residency,
 * dirty flags, monotonic per-section generations, and Clipmap LOD levels keyed strictly by
 * 64-bit packed section coordinates (matching Minecraft's {@code SectionPos.asLong} layout).
 *
 * <p>Retains zero world-chunk or {@code RenderSectionRegion} heap objects, eliminating GC spikes
 * and reactive missing-section recovery loops ({@code FR-4}).
 */
public final class ChunkResidencyTable {

    public static final byte STATE_UNLOADED = 0;
    public static final byte STATE_DIRTY = 1;
    public static final byte STATE_IN_FLIGHT = 2;
    public static final byte STATE_RESIDENT = 3;
    public static final byte STATE_EMPTY = 4;

    public static final int DIRTY_GEO = 1;
    public static final int DIRTY_LIGHT = 1 << 1;
    public static final int DIRTY_BIOME = 1 << 2;
    public static final int DIRTY_HIGH_PRIORITY = 1 << 3;

    private static final long EMPTY_KEY = Long.MIN_VALUE;
    private static final long TOMBSTONE_KEY = Long.MIN_VALUE + 1L;
    private static final int INITIAL_CAPACITY = 4096;

    /** Zero-allocation visitor for dirty section entries. */
    @FunctionalInterface
    public interface DirtyEntryVisitor {
        void accept(long sectionKey, int dirtyFlags, long generation, byte residentLod);
    }

    private long[] keys;
    private byte[] states;
    private byte[] dirtyFlags;
    private byte[] residentLods;
    private long[] generations;
    private int mask;
    private int size;
    private int usedSlots;
    private int dirtyCount;
    private int residentCount;
    private long worldEpoch;

    public ChunkResidencyTable() {
        this(INITIAL_CAPACITY);
    }

    public ChunkResidencyTable(int initialCapacity) {
        int cap = Integer.highestOneBit(Math.max(16, initialCapacity) - 1) << 1;
        allocateTables(cap);
    }

    /** Packs {@code (sx, sy, sz)} using Minecraft's exact {@code SectionPos.asLong} bit layout. */
    public static long packSectionPos(int sx, int sy, int sz) {
        long packed = (((long) sx & 0x3FFFFFL) << 42)
                | (((long) sz & 0x3FFFFFL) << 20)
                | ((long) sy & 0xFFFFFL);
        // Guard against colliding with sentinel values (unreachable in Minecraft's +/-30M coordinate bounds).
        return (packed == EMPTY_KEY || packed == TOMBSTONE_KEY) ? (packed ^ 1L) : packed;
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

    /** Marks a section dirty with {@code flags}, advancing its monotonic generation. */
    public synchronized long markSectionDirty(int sx, int sy, int sz, int flags) {
        return markSectionDirty(packSectionPos(sx, sy, sz), flags);
    }

    /** Marks a packed section coordinate dirty with {@code flags}, advancing its monotonic generation. */
    public synchronized long markSectionDirty(long sectionKey, int flags) {
        int cleanFlags = (flags & 0xFF) == 0 ? DIRTY_GEO : (flags & 0xFF);
        int idx = findOrInsertSlot(sectionKey);
        byte prevState = states[idx];
        if (prevState == STATE_RESIDENT) {
            residentCount--;
        }
        if (prevState != STATE_DIRTY) {
            dirtyCount++;
        }
        states[idx] = STATE_DIRTY;
        dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | cleanFlags);
        long nextGen = generations[idx] + 1L;
        generations[idx] = nextGen;
        return nextGen;
    }

    /** Marks an entire loaded chunk column {@code [minSecY..maxSecY]} dirty for geometry streaming. */
    public synchronized void markChunkColumnLoaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            markSectionDirty(packSectionPos(chunkX, sy, chunkZ), DIRTY_GEO);
        }
    }

    /** Removes all sections belonging to unloaded chunk column {@code (chunkX, chunkZ)}. */
    public synchronized int markChunkColumnUnloaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        int removed = 0;
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            if (removeSection(packSectionPos(chunkX, sy, chunkZ))) {
                removed++;
            }
        }
        return removed;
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
        }
        keys[idx] = TOMBSTONE_KEY;
        states[idx] = STATE_UNLOADED;
        dirtyFlags[idx] = 0;
        residentLods[idx] = 0;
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
     * Records a completed worker/upload result. If a newer edit dirtied the section while it was
     * in flight ({@code generation != currentGeneration}), the section stays {@code DIRTY} so no
     * live edit is ever dropped.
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
        byte prev = states[idx];
        if (prev == STATE_DIRTY) {
            dirtyCount--;
        } else if (prev == STATE_RESIDENT) {
            residentCount--;
        }
        residentLods[idx] = lod;
        if (empty) {
            states[idx] = STATE_EMPTY;
        } else {
            states[idx] = STATE_RESIDENT;
            residentCount++;
        }
        return true;
    }

    /**
     * Re-marks an in-flight section as {@code DIRTY} when cancelled/backpressured so it is never lost.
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

    /** Visits every {@code STATE_DIRTY} entry with zero boxing allocations. */
    public synchronized void forEachDirty(DirtyEntryVisitor visitor) {
        if (dirtyCount == 0) {
            return;
        }
        for (int i = 0; i < keys.length; i++) {
            long k = keys[i];
            if (k != EMPTY_KEY && k != TOMBSTONE_KEY && states[i] == STATE_DIRTY) {
                visitor.accept(k, dirtyFlags[i] & 0xFF, generations[i], residentLods[i]);
            }
        }
    }

    /** Clears all residency entries and advances {@code worldEpoch} on dimension change or unload. */
    public synchronized long resetWorld() {
        worldEpoch++;
        Arrays.fill(keys, EMPTY_KEY);
        Arrays.fill(states, STATE_UNLOADED);
        Arrays.fill(dirtyFlags, (byte) 0);
        Arrays.fill(residentLods, (byte) 0);
        Arrays.fill(generations, 0L);
        size = 0;
        usedSlots = 0;
        dirtyCount = 0;
        residentCount = 0;
        return worldEpoch;
    }

    private void allocateTables(int capacity) {
        this.keys = new long[capacity];
        Arrays.fill(this.keys, EMPTY_KEY);
        this.states = new byte[capacity];
        this.dirtyFlags = new byte[capacity];
        this.residentLods = new byte[capacity];
        this.generations = new long[capacity];
        this.mask = capacity - 1;
        this.size = 0;
        this.usedSlots = 0;
        this.dirtyCount = 0;
        this.residentCount = 0;
    }

    private int findSlot(long key) {
        int slot = mixHash(key) & mask;
        while (true) {
            long k = keys[slot];
            if (k == key) {
                return slot;
            }
            if (k == EMPTY_KEY) {
                return -1;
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
            long k = keys[slot];
            if (k == key) {
                return slot;
            }
            if (k == TOMBSTONE_KEY && firstTombstone < 0) {
                firstTombstone = slot;
            } else if (k == EMPTY_KEY) {
                int target = firstTombstone >= 0 ? firstTombstone : slot;
                if (firstTombstone < 0) {
                    usedSlots++;
                }
                keys[target] = key;
                states[target] = STATE_UNLOADED;
                dirtyFlags[target] = 0;
                residentLods[target] = 0;
                generations[target] = 0L;
                size++;
                return target;
            }
            slot = (slot + 1) & mask;
        }
    }

    private void rehash(int newCapacity) {
        long[] oldKeys = keys;
        byte[] oldStates = states;
        byte[] oldDirty = dirtyFlags;
        byte[] oldLods = residentLods;
        long[] oldGens = generations;
        int oldDirtyCount = dirtyCount;
        int oldResidentCount = residentCount;

        allocateTables(newCapacity);
        for (int i = 0; i < oldKeys.length; i++) {
            long k = oldKeys[i];
            if (k == EMPTY_KEY || k == TOMBSTONE_KEY) {
                continue;
            }
            int slot = mixHash(k) & mask;
            while (keys[slot] != EMPTY_KEY) {
                slot = (slot + 1) & mask;
            }
            keys[slot] = k;
            states[slot] = oldStates[i];
            dirtyFlags[slot] = oldDirty[i];
            residentLods[slot] = oldLods[i];
            generations[slot] = oldGens[i];
            size++;
            usedSlots++;
        }
        dirtyCount = oldDirtyCount;
        residentCount = oldResidentCount;
    }

    private static int mixHash(long k) {
        long h = k * 0x9E3779B97F4A7C15L;
        return (int) (h ^ (h >>> 32));
    }
}
