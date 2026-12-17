package dev.voxelc.core.streaming;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.Arrays;
import java.util.function.LongPredicate;

/**
 * Single Source of Truth (SSOT) open-addressed primitive SoA table tracking authoritative section
 * and macro-node residency, {@link SectionSourceKind} provenance, compile state fenced by
 * {@code (worldEpoch, generation)}, GPU presence, face visibility, and {@code octantFullOpaque8}
 * keyed strictly by 55-bit {@link PackedNodeKey}.
 *
 * <p>Owned single-threaded by the Render Thread (zero full-table {@code synchronized} monitor):
 * cross-thread worker drop and {@code octantFullOpaque8} events arrive through
 * {@link MpscSectionDropRing}, and column surface tops + neighbor {@code octantFullOpaque8}
 * are mirrored into {@link SeqlockedPrimitiveMap} instances for lock-free worker reads.
 */
public final class WorldSectionResidencyTable {

    /** Semantic lifecycle state exposed for SSOT invariants and diagnostics. */
    public enum State {
        UNKNOWN,
        DIRTY,
        DISPATCHED,
        READY,
        EVICTED
    }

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

    /** GPU arena occupancy mask bit for live {@code LOD 0} section slots. */
    public static final int GPU_LIVE_SLOTS = 1;
    /** GPU arena occupancy mask bit for {@code .vclod} horizon proxy slots ({@code LOD >= 1}). */
    public static final int GPU_HORIZON_SLOTS = 1 << 1;

    /** Number of camera-relative Chebyshev XZ ring buckets ({@code 0..31} plus {@code 32+} overflow). */
    public static final int RADIAL_RING_BUCKET_COUNT = 33;
    /** Overflow bucket index holding dirty nodes at Chebyshev XZ distance {@code >= 32}. */
    public static final int RADIAL_OVERFLOW_BUCKET = RADIAL_RING_BUCKET_COUNT - 1;
    /** Inner Chebyshev rings ({@code 0..4}) always scanned in full for strict radial ordering. */
    public static final int STRICT_INNER_RADIAL_RINGS = 4;
    private static final int INITIAL_NEAR_RING_CAPACITY = 64;
    private static final int INITIAL_FAR_RING_CAPACITY = 128;
    /** Hard per-poll cap on high-priority dirty visits during bounded radial polls (prevents O(N) stalls). */
    public static final int MAX_HIGH_PRIO_VISITS_PER_BOUNDED_POLL = 256;

    private static final byte SLOT_EMPTY = 0;
    private static final byte SLOT_OCCUPIED = 1;
    private static final byte SLOT_TOMBSTONE = 2;
    private static final int INITIAL_CAPACITY = 4096;
    private static final int INITIAL_COLUMN_CAPACITY = 1024;
    /** Sentinel returned when a chunk column has no recorded top non-air section Y. */
    public static final int UNKNOWN_TOP_SECTION_Y = Integer.MIN_VALUE;

    private static final int[] FACE_DX = {1, -1, 0, 0, 0, 0};
    private static final int[] FACE_DY = {0, 0, 1, -1, 0, 0};
    private static final int[] FACE_DZ = {0, 0, 0, 0, 1, -1};

    /** Zero-allocation visitor for dirty node entries. */
    @FunctionalInterface
    public interface DirtyEntryVisitor {
        void accept(long nodeKey, int dirtyFlags, long generation, byte residentLod);
    }

    /** Zero-allocation early-stop predicate checked before draining each radial Chebyshev ring. */
    @FunctionalInterface
    public interface RingStopPredicate {
        boolean canStopBeforeRing(int nextChebRing);
    }

    /** Zero-allocation mid-ring early-stop predicate checked periodically inside outer rings ({@code r > 4}). */
    @FunctionalInterface
    public interface OuterRingEntryStopPredicate {
        boolean shouldStopNow();
    }

    /** Zero-allocation predicate deciding whether a settled node needs a Clipmap LOD transition. */
    @FunctionalInterface
    public interface ResidentLodPredicate {
        boolean needsLodTransition(long nodeKey, byte residentLod, boolean isEmpty);
    }

    private long[] keys;
    private byte[] slotOccupancy;
    private byte[] states;
    private byte[] dirtyFlags;
    private byte[] sourceAuthorities;
    private byte[] inFlightSources;
    private byte[] residentLods;
    private byte[] inFlightLods;
    private byte[] gpuPresence;
    private byte[] visMasks;
    private byte[] octantFullOpaque8;
    private long[] generations;
    private int[] dirtySlotList;
    private int[] slotToDirtyIdx;
    private int[] highPrioDirtySlotList;
    private int[] slotToHighPrioIdx;
    private int[][] radialRingBuckets;
    private int[] radialRingCounts;
    private final int[] radialRingCursors = new int[RADIAL_RING_BUCKET_COUNT];
    private byte[] slotRingBucket;
    private int[] slotToRingIdx;
    private int ringAnchorCamX;
    private int ringAnchorCamZ;
    private boolean ringBucketsInitialized;
    private int mask;
    private int size;
    private int usedSlots;
    private int dirtyCount;
    private int highPrioDirtyCount;
    private int highPrioScanCursor;
    private long dirtyVersion;
    private int dirtyScanCursor;
    private int reconcileScanCursor;
    private int residentCount;
    private int pressureEvictedCount;
    private volatile long worldEpoch;
    private long nextGeneration;
    private boolean iteratingDirty;

    private final MpscSectionDropRing workerRing = new MpscSectionDropRing();
    private long activeDrainEpoch;
    private final MpscSectionDropRing.EventConsumer workerEventConsumer = this::applyWorkerEvent;
    private final SeqlockedPrimitiveMap columnTopTable =
            new SeqlockedPrimitiveMap(INITIAL_COLUMN_CAPACITY, UNKNOWN_TOP_SECTION_Y);
    private final SeqlockedPrimitiveMap octantOpaqueTable =
            new SeqlockedPrimitiveMap(INITIAL_CAPACITY, 0);

    public WorldSectionResidencyTable() {
        this(INITIAL_CAPACITY);
    }

    public WorldSectionResidencyTable(int initialCapacity) {
        int cap = Integer.highestOneBit(Math.max(16, initialCapacity) - 1) << 1;
        allocateTables(cap);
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

    /** Returns the current open-addressing hash-table capacity (for bounded incremental scans). */
    public int tableCapacity() {
        return keys.length;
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

    public byte stateOf(long nodeKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        return idx >= 0 ? states[idx] : STATE_UNLOADED;
    }

    /** Semantic compile/residency state for {@code nodeKey}. */
    public State state(long nodeKey) {
        return switch (stateOf(nodeKey)) {
            case STATE_DIRTY -> State.DIRTY;
            case STATE_IN_FLIGHT -> State.DISPATCHED;
            case STATE_RESIDENT, STATE_EMPTY -> State.READY;
            case STATE_PRESSURE_EVICTED -> State.EVICTED;
            default -> State.UNKNOWN;
        };
    }

    /** Authoritative {@link SectionSourceKind} currently owning {@code nodeKey}. */
    public SectionSourceKind sourceAuthority(long nodeKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        return idx >= 0 ? SectionSourceKind.fromCode(sourceAuthorities[idx]) : SectionSourceKind.NONE;
    }

    public int dirtyFlagsOf(long nodeKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        return idx >= 0 ? (dirtyFlags[idx] & 0xFF) : 0;
    }

    /** Convenience alias for {@link #dirtyFlagsOf(long)}. */
    public int dirtyFlags(long nodeKey) {
        return dirtyFlagsOf(nodeKey);
    }

    public long generationOf(long nodeKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        return idx >= 0 ? generations[idx] : 0L;
    }

    /** Convenience alias for {@link #generationOf(long)}. */
    public long generation(long nodeKey) {
        return generationOf(nodeKey);
    }

    public byte residentLodOf(long nodeKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        return idx >= 0 ? residentLods[idx] : 0;
    }

    /** Convenience alias for {@link #residentLodOf(long)}. */
    public byte residentLod(long nodeKey) {
        return residentLodOf(nodeKey);
    }

    /** Returns the target Clipmap LOD currently in flight for {@code nodeKey}. */
    public byte inFlightLodOf(long nodeKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        return idx >= 0 ? inFlightLods[idx] : 0;
    }

    /** Returns {@code true} if this node currently owns a GPU arena slot. */
    public boolean hasGpuSlot(long nodeKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        return idx >= 0 && gpuPresence[idx] != 0;
    }

    /** Returns {@code true} if any bits in {@code gpuMask} are present on GPU for {@code nodeKey}. */
    public boolean hasGpuPresence(long nodeKey, int gpuMask) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        return idx >= 0 && ((gpuPresence[idx] & gpuMask) != 0);
    }

    /** Lock-free worker read of cached neighbor {@code octantFullOpaque8} ({@code 0x00} when unbaked). */
    public byte readNeighborOctantFullOpaque8(long neighborNodeKey) {
        return (byte) (octantOpaqueTable.get(neighborNodeKey) & 0xFF);
    }

    /** Generalized {@code nodeFullOpaque8} alias for {@link #readNeighborOctantFullOpaque8(long)} ({@code nodeShift 0..4}). */
    public byte readNeighborNodeFullOpaque8(long neighborNodeKey) {
        return readNeighborOctantFullOpaque8(neighborNodeKey);
    }

    /** Returns the Render-Thread recorded {@code nodeFullOpaque8} byte for {@code nodeKey} ({@code 0} if absent). */
    public byte readNodeFullOpaque8(long nodeKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        return idx >= 0 ? octantFullOpaque8[idx] : 0;
    }

    /** Lock-free MPSC worker publication of {@code octantFullOpaque8} fenced by {@code (epoch, generation)}. */
    public boolean publishOctantFullOpaque8(long nodeKey, long epoch, long generation, byte octantMask8) {
        return workerRing.offerOctantOpaque(nodeKey, epoch, generation, octantMask8);
    }

    /** Generalized {@code nodeFullOpaque8} alias for {@link #publishOctantFullOpaque8}. */
    public boolean publishNodeFullOpaque8(long nodeKey, long epoch, long generation, byte nodeOpaqueMask8) {
        return publishOctantFullOpaque8(nodeKey, epoch, generation, nodeOpaqueMask8);
    }

    /** Marks a {@code LOD 0} section dirty with {@code flags}, advancing its monotonic generation. */
    public long markSectionDirty(int sx, int sy, int sz, int flags) {
        return markSectionDirty(PackedNodeKey.packLod0(sx, sy, sz), flags);
    }

    /** Marks a packed {@link PackedNodeKey} dirty with {@code flags}, advancing its monotonic generation. */
    public long markSectionDirty(long nodeKey, int flags) {
        drainPendingWorkerEvents();
        return markNodeDirtyInternal(nodeKey, flags, SectionSourceKind.LIVE_WORLD);
    }

    private long markNodeDirtyInternal(long nodeKey, int flags, SectionSourceKind authority) {
        int cleanFlags = (flags & 0xFF) == 0 ? DIRTY_GEO : (flags & 0xFF);
        int idx = findOrInsertSlot(nodeKey);
        transitionToDirty(idx, cleanFlags);
        if (authority != SectionSourceKind.NONE) {
            sourceAuthorities[idx] = authority.code();
        }
        return generations[idx];
    }

    private void transitionToDirty(int idx, int cleanFlags) {
        byte prevState = states[idx];
        if (prevState == STATE_RESIDENT) {
            residentCount--;
        } else if (prevState == STATE_PRESSURE_EVICTED) {
            pressureEvictedCount--;
        }
        states[idx] = STATE_DIRTY;
        dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | cleanFlags);
        addDirtySlot(idx);
        if ((dirtyFlags[idx] & DIRTY_HIGH_PRIORITY) != 0) {
            addHighPrioSlot(idx);
        }
        generations[idx] = ++nextGeneration;
    }

    /** Marks an already-tracked section dirty without inserting unloaded sections. */
    public boolean markDirtyIfTracked(int sx, int sy, int sz, int flags) {
        drainPendingWorkerEvents();
        return markDirtyIfTrackedInternal(PackedNodeKey.packLod0(sx, sy, sz), flags);
    }

    /** Marks an already-tracked {@link PackedNodeKey} dirty without inserting unloaded entries. */
    public boolean markDirtyIfTracked(long nodeKey, int flags) {
        drainPendingWorkerEvents();
        return markDirtyIfTrackedInternal(nodeKey, flags);
    }

    private boolean markDirtyIfTrackedInternal(long nodeKey, int flags) {
        int idx = findSlot(nodeKey);
        if (idx < 0) {
            return false;
        }
        byte st = states[idx];
        boolean buriedSolidTombstone = st == STATE_EMPTY && octantFullOpaque8[idx] != 0;
        if (st != STATE_RESIDENT && st != STATE_IN_FLIGHT && st != STATE_PRESSURE_EVICTED
                && gpuPresence[idx] == 0 && !buriedSolidTombstone) {
            return false;
        }
        int cleanFlags = (flags & 0xFF) == 0 ? DIRTY_GEO : (flags & 0xFF);
        transitionToDirty(idx, cleanFlags);
        return true;
    }

    /** Clears pending dirty flags at {@code nodeKey} and moves it back to {@code READY} (if resident) for tests. */
    public void clearDirtyFlags(long nodeKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        if (idx < 0) {
            return;
        }
        dirtyFlags[idx] = 0;
        removeDirtySlot(idx);
        if (gpuPresence[idx] != 0) {
            if (states[idx] != STATE_RESIDENT) {
                residentCount++;
            }
            states[idx] = STATE_RESIDENT;
        }
    }

    /** Commutative chunk-load transition enforcing {@code LIVE_WORLD} authority without losing work. */
    public void onChunkLoad(long nodeKey, long stamp) {
        drainPendingWorkerEvents();
        int idx = findOrInsertSlot(nodeKey);
        byte prevAuth = sourceAuthorities[idx];
        sourceAuthorities[idx] = SectionSourceKind.LIVE_WORLD.code();
        byte st = states[idx];
        if (st == STATE_DIRTY
                || (st == STATE_IN_FLIGHT && inFlightSources[idx] == SectionSourceKind.LIVE_WORLD.code())
                || (st == STATE_RESIDENT && prevAuth == SectionSourceKind.LIVE_WORLD.code()
                        && residentLods[idx] == 0 && (gpuPresence[idx] & GPU_LIVE_SLOTS) != 0)) {
            return;
        }
        transitionToDirty(idx, DIRTY_GEO);
    }

    /** Light-ready notification upgrading tracked sections to include {@code DIRTY_LIGHT}. */
    public void onLightReady(long nodeKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        if (idx < 0 || states[idx] == STATE_UNLOADED) {
            return;
        }
        if (states[idx] != STATE_PRESSURE_EVICTED) {
            transitionToDirty(idx, DIRTY_LIGHT);
        }
    }

    /** Records a {@code .vclod} cache hit without ever overwriting live {@code LOD 0} residency/in-flight. */
    public void onVclodHit(long nodeKey, byte lod, long stamp) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        if (idx >= 0) {
            boolean isLive = sourceAuthorities[idx] == SectionSourceKind.LIVE_WORLD.code();
            if (isLive && ((residentLods[idx] == 0 && (gpuPresence[idx] & GPU_LIVE_SLOTS) != 0)
                    || (states[idx] == STATE_IN_FLIGHT && inFlightLods[idx] == 0))) {
                return;
            }
            if (states[idx] == STATE_RESIDENT
                    && sourceAuthorities[idx] == SectionSourceKind.VCLOD_CACHE.code()
                    && residentLods[idx] == lod
                    && (gpuPresence[idx] & GPU_HORIZON_SLOTS) != 0) {
                return;
            }
        } else {
            idx = findOrInsertSlot(nodeKey);
        }
        sourceAuthorities[idx] = SectionSourceKind.VCLOD_CACHE.code();
        transitionToDirty(idx, DIRTY_GEO);
    }

    /** Handles live chunk unload, removing or yielding authority to horizon cache cleanly. */
    public void onChunkUnload(long nodeKey, boolean keepAsHorizon) {
        drainPendingWorkerEvents();
        if (!keepAsHorizon) {
            removeSectionInternal(nodeKey);
            return;
        }
        int idx = findSlot(nodeKey);
        if (idx < 0) {
            return;
        }
        if (sourceAuthorities[idx] == SectionSourceKind.LIVE_WORLD.code()) {
            gpuPresence[idx] = (byte) ((gpuPresence[idx] & 0xFF) & ~GPU_LIVE_SLOTS);
            sourceAuthorities[idx] = (gpuPresence[idx] != 0)
                    ? SectionSourceKind.VCLOD_CACHE.code()
                    : SectionSourceKind.NONE.code();
            if (states[idx] == STATE_RESIDENT && gpuPresence[idx] == 0) {
                residentCount--;
                states[idx] = STATE_DIRTY;
                dirtyFlags[idx] = (byte) DIRTY_GEO;
                addDirtySlot(idx);
                generations[idx] = ++nextGeneration;
            }
        }
    }

    /** Marks a node directly into {@code DISPATCHED} with explicit {@link SectionSourceKind}. */
    public long markDispatched(long nodeKey, byte targetLod, SectionSourceKind sourceKind) {
        drainPendingWorkerEvents();
        int idx = findOrInsertSlot(nodeKey);
        byte prev = states[idx];
        if (prev == STATE_DIRTY) {
            removeDirtySlot(idx);
        } else if (prev == STATE_RESIDENT) {
            residentCount--;
        } else if (prev == STATE_PRESSURE_EVICTED) {
            pressureEvictedCount--;
        }
        states[idx] = STATE_IN_FLIGHT;
        inFlightLods[idx] = targetLod;
        inFlightSources[idx] = sourceKind.code();
        dirtyFlags[idx] = 0;
        if (generations[idx] == 0L) {
            generations[idx] = ++nextGeneration;
        }
        return generations[idx];
    }

    /** Commits GPU upload result guarded by generation, authority, and {@code octantFullOpaque8} diff. */
    public boolean onGpuCommit(
            long nodeKey,
            byte lod,
            SectionSourceKind sourceKind,
            long expectedGeneration,
            byte visMask6,
            byte octantOpaque8,
            int gpuMask) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        if (idx < 0 || generations[idx] != expectedGeneration) {
            return false;
        }
        if (sourceKind == SectionSourceKind.VCLOD_CACHE
                && sourceAuthorities[idx] == SectionSourceKind.LIVE_WORLD.code()
                && residentLods[idx] == 0
                && (gpuPresence[idx] & GPU_LIVE_SLOTS) != 0) {
            return false;
        }
        byte prevOctant = octantFullOpaque8[idx];
        sourceAuthorities[idx] = sourceKind.code();
        visMasks[idx] = visMask6;
        boolean empty = sourceKind == SectionSourceKind.EMPTY_TOMBSTONE;
        applyCompletionAt(idx, lod, empty);
        if (!empty) {
            gpuPresence[idx] = (byte) ((gpuPresence[idx] & 0xFF) | gpuMask);
        }
        updateOctantMaskAndDirtyNeighbors(idx, nodeKey, prevOctant, octantOpaque8);
        return true;
    }

    /** Synchronizes GPU arena eviction on a mask bit without stranding live chunks. */
    public boolean onArenaEvict(long nodeKey, int gpuMask) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        if (idx < 0) {
            return false;
        }
        gpuPresence[idx] = (byte) ((gpuPresence[idx] & 0xFF) & ~gpuMask);
        if (gpuPresence[idx] == 0 && states[idx] == STATE_RESIDENT) {
            residentCount--;
            states[idx] = STATE_PRESSURE_EVICTED;
            dirtyFlags[idx] = 0;
            generations[idx] = ++nextGeneration;
            pressureEvictedCount++;
            return true;
        }
        return false;
    }

    /** Marks an entire loaded chunk column {@code [minSecY..maxSecY]} dirty for geometry streaming. */
    public void markChunkColumnLoaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        drainPendingWorkerEvents();
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            markNodeDirtyInternal(PackedNodeKey.packLod0(chunkX, sy, chunkZ), DIRTY_GEO, SectionSourceKind.LIVE_WORLD);
        }
    }

    /** Removes all sections belonging to unloaded chunk column {@code (chunkX, chunkZ)}. */
    public int markChunkColumnUnloaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        drainPendingWorkerEvents();
        clearColumnTopSectionY(chunkX, chunkZ);
        int removed = 0;
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            if (removeSectionInternal(PackedNodeKey.packLod0(chunkX, sy, chunkZ))) {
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
        columnTopTable.put(PackedNodeKey.columnKey(0, chunkX, chunkZ),
                Math.clamp(topSecY, Short.MIN_VALUE, Short.MAX_VALUE));
    }

    /** Lock-free thread-safe read of the highest non-air section Y for {@code (chunkX, chunkZ)}. */
    public int columnTopSectionY(int chunkX, int chunkZ) {
        return columnTopTable.get(PackedNodeKey.columnKey(0, chunkX, chunkZ));
    }

    /** Removes any recorded top section Y for {@code (chunkX, chunkZ)}. */
    public void clearColumnTopSectionY(int chunkX, int chunkZ) {
        columnTopTable.remove(PackedNodeKey.columnKey(0, chunkX, chunkZ));
    }

    /**
     * Returns {@code true} if this column's own surface/canopy cap ({@code topSy} or {@code topSy - 1})
     * is still {@code STATE_DIRTY} or {@code STATE_IN_FLIGHT} without an existing GPU slot.
     */
    public boolean isColumnSurfaceCapPending(int chunkX, int chunkZ, int topSy) {
        return isCapSectionPending(PackedNodeKey.packLod0(chunkX, topSy, chunkZ))
                || isCapSectionPending(PackedNodeKey.packLod0(chunkX, topSy - 1, chunkZ));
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
    public boolean removeSection(long nodeKey) {
        drainPendingWorkerEvents();
        return removeSectionInternal(nodeKey);
    }

    private boolean removeSectionInternal(long nodeKey) {
        int idx = findSlot(nodeKey);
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
        octantOpaqueTable.remove(nodeKey);
        slotOccupancy[idx] = SLOT_TOMBSTONE;
        keys[idx] = 0L;
        states[idx] = STATE_UNLOADED;
        dirtyFlags[idx] = 0;
        sourceAuthorities[idx] = 0;
        inFlightSources[idx] = 0;
        residentLods[idx] = 0;
        inFlightLods[idx] = 0;
        gpuPresence[idx] = 0;
        visMasks[idx] = 0;
        octantFullOpaque8[idx] = 0;
        generations[idx] = 0L;
        size--;
        return true;
    }

    /** Transitions a {@code DIRTY} entry to {@code IN_FLIGHT} for {@code LOD 0}. */
    public long markInFlight(long nodeKey) {
        return markInFlight(nodeKey, (byte) 0);
    }

    /** Transitions a {@code DIRTY} entry to {@code IN_FLIGHT} recording {@code targetLod}. */
    public long markInFlight(long nodeKey, byte targetLod) {
        drainPendingWorkerEvents();
        return markInFlightAtSlotNoDrain(findSlot(nodeKey), nodeKey, targetLod);
    }

    /** Fast-path {@link #markInFlight} for {@link WorldStreamingScheduler} right after radial poll drain. */
    long markInFlightAtSlotNoDrain(int slotHint, long nodeKey, byte targetLod) {
        int idx = (slotHint >= 0 && slotHint < keys.length
                && slotOccupancy[slotHint] == SLOT_OCCUPIED && keys[slotHint] == nodeKey)
                ? slotHint
                : findSlot(nodeKey);
        if (idx < 0 || states[idx] != STATE_DIRTY) {
            return -1L;
        }
        removeDirtySlot(idx);
        states[idx] = STATE_IN_FLIGHT;
        inFlightLods[idx] = targetLod;
        inFlightSources[idx] = targetLod > 0
                ? SectionSourceKind.VCLOD_CACHE.code()
                : SectionSourceKind.LIVE_WORLD.code();
        dirtyFlags[idx] = 0;
        return generations[idx];
    }

    /** Records a completed worker/upload result guarded by {@code (epoch, generation)}. */
    public boolean markCompleted(long nodeKey, long epoch, long generation, byte lod, boolean empty) {
        drainPendingWorkerEvents();
        if (epoch != worldEpoch) {
            return false;
        }
        int idx = findSlot(nodeKey);
        if (idx < 0 || generations[idx] != generation) {
            return false;
        }
        applyCompletionAt(idx, lod, empty);
        return true;
    }

    /**
     * Commits an actual GPU upload or empty-section eviction outcome for an {@code IN_FLIGHT} entry
     * with explicit {@link SectionSourceKind} provenance.
     */
    public boolean markUploadOutcome(long nodeKey, byte lod, boolean uploaded, boolean empty) {
        return markUploadOutcome(
                nodeKey,
                lod,
                empty ? SectionSourceKind.EMPTY_TOMBSTONE
                        : (lod == 0 ? SectionSourceKind.LIVE_WORLD : SectionSourceKind.VCLOD_CACHE),
                uploaded,
                empty);
    }

    /** Explicit-source overload for upload outcomes. */
    public boolean markUploadOutcome(
            long nodeKey, byte lod, SectionSourceKind sourceKind, boolean uploaded, boolean empty) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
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
            sourceAuthorities[idx] = SectionSourceKind.EMPTY_TOMBSTONE.code();
            if (inFlight) {
                applyCompletionAt(idx, lod, true);
            }
            return true;
        }
        if (uploaded) {
            if (sourceKind == SectionSourceKind.VCLOD_CACHE
                    && sourceAuthorities[idx] == SectionSourceKind.LIVE_WORLD.code()
                    && residentLods[idx] == 0
                    && (gpuPresence[idx] & GPU_LIVE_SLOTS) != 0) {
                return false;
            }
            gpuPresence[idx] = (byte) (lod == 0 ? GPU_LIVE_SLOTS : GPU_HORIZON_SLOTS);
            residentLods[idx] = lod;
            if (!inFlight || lodMatchesInFlight) {
                sourceAuthorities[idx] = sourceKind.code();
            }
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

    /** Lock-free MPSC producer entry point: enqueues a worker drop/prune event. */
    public boolean markInFlightBackToDirty(long nodeKey, int restoredFlags) {
        int cleanFlags = (restoredFlags & 0xFF) == 0 ? DIRTY_GEO : (restoredFlags & 0xFF);
        workerRing.offer(nodeKey, worldEpoch, cleanFlags);
        return true;
    }

    /** Drains pending worker events from the internal MPSC ring against {@link #worldEpoch()}. */
    public int drainPendingWorkerEvents() {
        if (iteratingDirty || !workerRing.hasPending()) {
            return 0;
        }
        activeDrainEpoch = worldEpoch;
        return workerRing.drainEvents(workerEventConsumer);
    }

    /** Drains an external {@link MpscSectionDropRing} (e.g. worker {@code octantFullOpaque8} publications). */
    public int drainEvents(MpscSectionDropRing ring, long expectedEpoch) {
        if (iteratingDirty || ring == null || !ring.hasPending()) {
            return 0;
        }
        activeDrainEpoch = expectedEpoch;
        return ring.drainEvents(workerEventConsumer);
    }

    private void applyWorkerEvent(byte kind, long nodeKey, long eventEpoch, long generation, int payload) {
        if (eventEpoch != activeDrainEpoch) {
            return;
        }
        if (kind == MpscSectionDropRing.EVENT_DROP) {
            int idx = findSlot(nodeKey);
            if (idx < 0 || states[idx] != STATE_IN_FLIGHT) {
                return;
            }
            states[idx] = STATE_DIRTY;
            dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | payload);
            addDirtySlot(idx);
            return;
        }
        if (kind == MpscSectionDropRing.EVENT_OCTANT_OPAQUE) {
            int idx = findSlot(nodeKey);
            if (idx < 0 || generations[idx] != generation) {
                return;
            }
            byte nextMask = (byte) (payload & 0xFF);
            byte prevMask = octantFullOpaque8[idx];
            updateOctantMaskAndDirtyNeighbors(idx, nodeKey, prevMask, nextMask);
        }
    }

    private void updateOctantMaskAndDirtyNeighbors(int idx, long nodeKey, byte prevMask, byte nextMask) {
        octantFullOpaque8[idx] = nextMask;
        octantOpaqueTable.put(nodeKey, nextMask & 0xFF);
        if ((prevMask & ~nextMask) != 0) {
            int shift = PackedNodeKey.nodeShift(nodeKey);
            int nx = PackedNodeKey.nx(nodeKey);
            int ny = PackedNodeKey.ny(nodeKey);
            int nz = PackedNodeKey.nz(nodeKey);
            for (int d = 0; d < 6; d++) {
                int qx = nx + FACE_DX[d];
                int qy = ny + FACE_DY[d];
                int qz = nz + FACE_DZ[d];
                if (qx >= PackedNodeKey.MIN_NXZ && qx <= PackedNodeKey.MAX_NXZ
                        && qz >= PackedNodeKey.MIN_NXZ && qz <= PackedNodeKey.MAX_NXZ
                        && qy >= PackedNodeKey.MIN_NY && qy <= PackedNodeKey.MAX_NY) {
                    markDirtyIfTrackedInternal(PackedNodeKey.pack(shift, qx, qz, qy), DIRTY_GEO);
                }
            }
        }
    }

    /** Re-marks an in-flight section as {@code DIRTY} when cancelled/backpressured (generation-checked). */
    public boolean markCancelled(long nodeKey, long epoch, long generation, int restoredFlags) {
        drainPendingWorkerEvents();
        if (epoch != worldEpoch) {
            return false;
        }
        int idx = findSlot(nodeKey);
        if (idx < 0 || generations[idx] != generation || states[idx] != STATE_IN_FLIGHT) {
            return false;
        }
        states[idx] = STATE_DIRTY;
        dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | ((restoredFlags & 0xFF) == 0 ? DIRTY_GEO : restoredFlags));
        addDirtySlot(idx);
        return true;
    }

    /** Synchronizes GPU arena pressure eviction for a section whose chunk is still loaded. */
    public boolean markEvictedFromArena(long nodeKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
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
     * Synchronizes non-pressure GPU eviction (retention sweep / swap retire / unload) without
     * marking {@link #STATE_PRESSURE_EVICTED}, eliminating {@code evict <-> readmit} ping-pong
     * while preserving automatic {@code LOD 0} re-promotion if the camera moves back within {@code R0}.
     */
    public boolean markRetentionEvictedFromArena(long nodeKey) {
        drainPendingWorkerEvents();
        int idx = findSlot(nodeKey);
        if (idx < 0) {
            return false;
        }
        gpuPresence[idx] = 0;
        if (states[idx] == STATE_RESIDENT) {
            residentCount--;
            states[idx] = STATE_EMPTY;
            dirtyFlags[idx] = 0;
            if ((residentLods[idx] & 0x7) == 0) {
                residentLods[idx] = 1;
            }
            generations[idx] = ++nextGeneration;
            return true;
        }
        return false;
    }

    /** Readmits up to {@code maxCount} {@code STATE_PRESSURE_EVICTED} entries matching {@code predicate}. */
    public int readmitPressureEvicted(LongPredicate predicate, int maxCount) {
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

    public boolean hasHighPriorityDirty() {
        return highPrioDirtyCount > 0 && dirtyCount > 0;
    }

    /** Returns the number of currently dirty sections tagged with {@link #DIRTY_HIGH_PRIORITY}. */
    public int highPrioDirtyCount() {
        drainPendingWorkerEvents();
        return highPrioDirtyCount;
    }

    /**
     * Demotes stale {@link #DIRTY_HIGH_PRIORITY} / {@link #DIRTY_SYNC_EDIT} dirty slots whose XZ
     * Chebyshev distance from {@code (camSecX, camSecZ)} exceeds {@code maxChebXz} back to normal
     * radial {@link #DIRTY_GEO} priority without dropping their dirty state.
     */
    public int demoteFarHighPriorityDirty(int camSecX, int camSecZ, int maxChebXz) {
        drainPendingWorkerEvents();
        if (highPrioDirtyCount == 0 || maxChebXz < 0) {
            return 0;
        }
        int demoted = 0;
        long[] keyArr = keys;
        byte[] flagArr = dirtyFlags;
        for (int i = highPrioDirtyCount - 1; i >= 0; i--) {
            int idx = highPrioDirtySlotList[i];
            long key = keyArr[idx];
            int chebXz = Math.max(
                    Math.abs(PackedNodeKey.originSectionX(key) - camSecX),
                    Math.abs(PackedNodeKey.originSectionZ(key) - camSecZ));
            if (chebXz > maxChebXz) {
                int remainingFlags = (flagArr[idx] & 0xFF) & ~(DIRTY_HIGH_PRIORITY | DIRTY_SYNC_EDIT);
                flagArr[idx] = (byte) (remainingFlags == 0 ? DIRTY_GEO : remainingFlags);
                removeHighPrioSlot(idx);
                demoted++;
            }
        }
        if (highPrioDirtyCount == 0 || highPrioScanCursor >= highPrioDirtyCount) {
            highPrioScanCursor = 0;
        }
        return demoted;
    }

    public void forEachDirtyBounded(int maxEntries, DirtyEntryVisitor visitor) {
        drainPendingWorkerEvents();
        int count = dirtyCount;
        if (count == 0) {
            highPrioDirtyCount = 0;
            return;
        }
        if (count <= maxEntries) {
            forEachDirty(visitor);
            return;
        }
        iteratingDirty = true;
        try {
            int start = dirtyScanCursor >= count ? 0 : dirtyScanCursor;
            for (int k = 0; k < maxEntries; k++) {
                int idx = dirtySlotList[(start + k) % count];
                visitor.accept(keys[idx], dirtyFlags[idx] & 0xFF, generations[idx], residentLods[idx]);
            }
            dirtyScanCursor = (start + maxEntries) % count;
            int hpCount = highPrioDirtyCount;
            if (hpCount > 0) {
                for (int i = 0; i < hpCount; i++) {
                    int idx = highPrioDirtySlotList[i];
                    int rel = slotToDirtyIdx[idx] - start;
                    if (rel < 0) {
                        rel += count;
                    }
                    if (rel >= maxEntries) {
                        visitor.accept(keys[idx], dirtyFlags[idx] & 0xFF, generations[idx], residentLods[idx]);
                    }
                }
            }
        } finally {
            iteratingDirty = false;
        }
    }

    /**
     * Visits dirty sections strictly radially outward from {@code (camSecX, camSecZ)} across
     * 33 Chebyshev XZ distance buckets ({@code 0..31} and {@code 32+} overflow), always visiting
     * {@link #DIRTY_HIGH_PRIORITY} slots first and visiting every slot at most once with zero
     * steady-state heap allocation.
     */
    public void forEachDirtyRadial(
            int camSecX,
            int camSecZ,
            int maxChebDist,
            RingStopPredicate stopPredicate,
            DirtyEntryVisitor visitor) {
        forEachDirtyRadial(camSecX, camSecZ, maxChebDist, stopPredicate, null, visitor);
    }

    /**
     * Time/entry-bounded radial dirty iterator: inner rings ({@code 0..4}) always visit every dirty
     * entry in strict concentric order, while outer rings ({@code r > 4}) use a per-ring rolling
     * cursor and honor {@code outerEntryStop} mid-ring so large outer-ring bursts never stall RT.
     */
    public void forEachDirtyRadial(
            int camSecX,
            int camSecZ,
            int maxChebDist,
            RingStopPredicate stopPredicate,
            OuterRingEntryStopPredicate outerEntryStop,
            DirtyEntryVisitor visitor) {
        forEachDirtyRadial(camSecX, camSecZ, maxChebDist, stopPredicate, outerEntryStop, 0, visitor);
    }

    /**
     * Time/entry-bounded radial dirty iterator with optional per-outer-ring slice cap
     * ({@code maxEntriesPerOuterRing > 0} saves the ring's rolling cursor and advances to the next
     * Chebyshev ring so outer rings {@code r+1..maxChebDist} are never starved behind one dense ring).
     */
    public void forEachDirtyRadial(
            int camSecX,
            int camSecZ,
            int maxChebDist,
            RingStopPredicate stopPredicate,
            OuterRingEntryStopPredicate outerEntryStop,
            int maxEntriesPerOuterRing,
            DirtyEntryVisitor visitor) {
        forEachDirtyRadial(
                camSecX, camSecZ, maxChebDist, stopPredicate, outerEntryStop,
                maxEntriesPerOuterRing, 0, visitor);
    }

    /**
     * Entry-bounded radial dirty iterator with strided per-outer-ring sampling ({@code maxEntriesPerOuterRing > 0})
     * and an optional total outer-ring visit ceiling ({@code maxTotalOuterVisits > 0}) so warm Render-Thread polls
     * sample all 360 degrees of every outer ring in O(1) bounded work without scanning thousands of entries.
     */
    public void forEachDirtyRadial(
            int camSecX,
            int camSecZ,
            int maxChebDist,
            RingStopPredicate stopPredicate,
            OuterRingEntryStopPredicate outerEntryStop,
            int maxEntriesPerOuterRing,
            int maxTotalOuterVisits,
            DirtyEntryVisitor visitor) {
        forEachDirtyRadialCore(
                camSecX, camSecZ, maxChebDist, stopPredicate, outerEntryStop,
                maxEntriesPerOuterRing, maxTotalOuterVisits, visitor, null);
    }

    /** Monomorphic direct-dispatch radial poll entry point for {@link WorldStreamingScheduler}. */
    void forEachDirtyRadialDirect(
            int camSecX,
            int camSecZ,
            int maxChebDist,
            RingStopPredicate stopPredicate,
            OuterRingEntryStopPredicate outerEntryStop,
            int maxEntriesPerOuterRing,
            int maxTotalOuterVisits,
            WorldStreamingScheduler directScheduler) {
        forEachDirtyRadialCore(
                camSecX, camSecZ, maxChebDist, stopPredicate, outerEntryStop,
                maxEntriesPerOuterRing, maxTotalOuterVisits, null, directScheduler);
    }

    private void forEachDirtyRadialCore(
            int camSecX,
            int camSecZ,
            int maxChebDist,
            RingStopPredicate stopPredicate,
            OuterRingEntryStopPredicate outerEntryStop,
            int maxEntriesPerOuterRing,
            int maxTotalOuterVisits,
            DirtyEntryVisitor visitor,
            WorldStreamingScheduler directScheduler) {
        drainPendingWorkerEvents();
        int count = dirtyCount;
        if (count == 0) {
            highPrioDirtyCount = 0;
            return;
        }
        ensureRadialAnchor(camSecX, camSecZ);
        int anchorDrift = Math.max(Math.abs(camSecX - ringAnchorCamX), Math.abs(camSecZ - ringAnchorCamZ));
        iteratingDirty = true;
        try {
            long[] keyArr = keys;
            byte[] flagArr = dirtyFlags;
            long[] genArr = generations;
            byte[] lodArr = residentLods;
            byte[] gpuArr = gpuPresence;
            int hpCount = highPrioDirtyCount;
            if (hpCount > 0) {
                boolean boundedPoll = maxTotalOuterVisits > 0 || outerEntryStop != null;
                if (!boundedPoll || hpCount <= MAX_HIGH_PRIO_VISITS_PER_BOUNDED_POLL) {
                    for (int i = 0; i < hpCount; i++) {
                        int idx = highPrioDirtySlotList[i];
                        if (directScheduler != null) {
                            directScheduler.visitDirtyFromTable(
                                    idx, keyArr[idx], flagArr[idx] & 0xFF, lodArr[idx], gpuArr[idx] != 0);
                        } else {
                            visitor.accept(keyArr[idx], flagArr[idx] & 0xFF, genArr[idx], lodArr[idx]);
                        }
                    }
                } else {
                    int start = highPrioScanCursor >= hpCount ? 0 : highPrioScanCursor;
                    for (int k = 0; k < MAX_HIGH_PRIO_VISITS_PER_BOUNDED_POLL; k++) {
                        int pos = start + k;
                        if (pos >= hpCount) {
                            pos -= hpCount;
                        }
                        int idx = highPrioDirtySlotList[pos];
                        if (directScheduler != null) {
                            directScheduler.visitDirtyFromTable(
                                    idx, keyArr[idx], flagArr[idx] & 0xFF, lodArr[idx], gpuArr[idx] != 0);
                        } else {
                            visitor.accept(keyArr[idx], flagArr[idx] & 0xFF, genArr[idx], lodArr[idx]);
                        }
                    }
                    highPrioScanCursor = (start + MAX_HIGH_PRIO_VISITS_PER_BOUNDED_POLL) % hpCount;
                }
            }
            int maxDistWithDrift = maxChebDist >= RADIAL_OVERFLOW_BUCKET - anchorDrift
                    ? RADIAL_OVERFLOW_BUCKET
                    : Math.max(0, maxChebDist + anchorDrift);
            int strictInnerLimit = STRICT_INNER_RADIAL_RINGS + anchorDrift;
            int totalOuterVisited = 0;
            for (int r = 0; r <= maxDistWithDrift; r++) {
                if (stopPredicate != null && stopPredicate.canStopBeforeRing(Math.max(0, r - anchorDrift))) {
                    break;
                }
                int rCount = radialRingCounts[r];
                if (rCount == 0) {
                    continue;
                }
                int[] bucket = radialRingBuckets[r];
                if (r <= strictInnerLimit
                        || (outerEntryStop == null && maxEntriesPerOuterRing <= 0 && maxTotalOuterVisits <= 0)) {
                    if (directScheduler != null) {
                        for (int i = 0; i < rCount; i++) {
                            int idx = bucket[i];
                            int flags = flagArr[idx] & 0xFF;
                            if ((flags & DIRTY_HIGH_PRIORITY) != 0) {
                                continue;
                            }
                            directScheduler.visitDirtyFromTable(idx, keyArr[idx], flags, lodArr[idx], gpuArr[idx] != 0);
                        }
                    } else {
                        for (int i = 0; i < rCount; i++) {
                            int idx = bucket[i];
                            int flags = flagArr[idx] & 0xFF;
                            if ((flags & DIRTY_HIGH_PRIORITY) != 0) {
                                continue;
                            }
                            visitor.accept(keyArr[idx], flags, genArr[idx], lodArr[idx]);
                        }
                    }
                    continue;
                }
                if (maxTotalOuterVisits > 0 && totalOuterVisited >= maxTotalOuterVisits) {
                    break;
                }
                int deltaVisited = (maxEntriesPerOuterRing > 0 && rCount > maxEntriesPerOuterRing)
                        ? visitOuterRingStrided(
                                r, bucket, rCount, keyArr, flagArr, genArr, lodArr, gpuArr,
                                maxEntriesPerOuterRing, maxTotalOuterVisits - totalOuterVisited,
                                maxTotalOuterVisits > 0, outerEntryStop, visitor, directScheduler)
                        : visitOuterRingSequential(
                                r, bucket, rCount, keyArr, flagArr, genArr, lodArr, gpuArr,
                                maxEntriesPerOuterRing, maxTotalOuterVisits - totalOuterVisited,
                                maxTotalOuterVisits > 0, outerEntryStop, visitor, directScheduler);
                if (deltaVisited < 0) {
                    return;
                }
                totalOuterVisited += deltaVisited;
            }
        } finally {
            iteratingDirty = false;
        }
    }

    private int visitOuterRingStrided(
            int ring, int[] bucket, int rCount,
            long[] keyArr, byte[] flagArr, long[] genArr, byte[] lodArr, byte[] gpuArr,
            int maxPerRing, int remTotal, boolean hasTotalCap,
            OuterRingEntryStopPredicate outerEntryStop, DirtyEntryVisitor visitor,
            WorldStreamingScheduler directScheduler) {
        int stride = Math.max(1, rCount / maxPerRing);
        int phase = radialRingCursors[ring];
        if (phase < 0 || phase >= stride) {
            phase = 0;
        }
        int nextPhase = (phase + 1 < stride) ? (phase + 1) : 0;
        int visited = 0;
        for (int pos = phase; pos < rCount && visited < maxPerRing; pos += stride) {
            int idx = bucket[pos];
            int flags = flagArr[idx] & 0xFF;
            if ((flags & DIRTY_HIGH_PRIORITY) != 0) {
                continue;
            }
            if (directScheduler != null) {
                directScheduler.visitDirtyFromTable(idx, keyArr[idx], flags, lodArr[idx], gpuArr[idx] != 0);
            } else {
                visitor.accept(keyArr[idx], flags, genArr[idx], lodArr[idx]);
            }
            visited++;
            if ((outerEntryStop != null && (visited & 15) == 0 && outerEntryStop.shouldStopNow())
                    || (hasTotalCap && visited >= remTotal)) {
                radialRingCursors[ring] = nextPhase;
                return -1;
            }
        }
        radialRingCursors[ring] = nextPhase;
        return visited;
    }

    private int visitOuterRingSequential(
            int ring, int[] bucket, int rCount,
            long[] keyArr, byte[] flagArr, long[] genArr, byte[] lodArr, byte[] gpuArr,
            int maxPerRing, int remTotal, boolean hasTotalCap,
            OuterRingEntryStopPredicate outerEntryStop, DirtyEntryVisitor visitor,
            WorldStreamingScheduler directScheduler) {
        int cursor = radialRingCursors[ring];
        if (cursor < 0 || cursor >= rCount) {
            cursor = 0;
        }
        int visited = 0;
        boolean sliceAdvanced = false;
        for (int k = 0; k < rCount; k++) {
            int pos = cursor + k;
            if (pos >= rCount) {
                pos -= rCount;
            }
            int idx = bucket[pos];
            int flags = flagArr[idx] & 0xFF;
            if ((flags & DIRTY_HIGH_PRIORITY) != 0) {
                continue;
            }
            if (directScheduler != null) {
                directScheduler.visitDirtyFromTable(idx, keyArr[idx], flags, lodArr[idx], gpuArr[idx] != 0);
            } else {
                visitor.accept(keyArr[idx], flags, genArr[idx], lodArr[idx]);
            }
            visited++;
            if ((outerEntryStop != null && (visited & 15) == 0 && outerEntryStop.shouldStopNow())
                    || (hasTotalCap && visited >= remTotal)) {
                int nextCursor = pos + 1;
                radialRingCursors[ring] = nextCursor >= rCount ? 0 : nextCursor;
                return -1;
            }
            if (maxPerRing > 0 && visited >= maxPerRing && k + 1 < rCount) {
                int nextCursor = pos + 1;
                radialRingCursors[ring] = nextCursor >= rCount ? 0 : nextCursor;
                sliceAdvanced = true;
                break;
            }
        }
        if (!sliceAdvanced) {
            radialRingCursors[ring] = 0;
        }
        return visited;
    }

    /** Counts {@code STATE_DIRTY} nodes within {@code maxChebDist} XZ chunks in O(33) when radially anchored. */
    public int countDirtyWithinChebyshevXz(int camSecX, int camSecZ, int maxChebDist) {
        return countDirtyWithinChebyshevXzCapped(camSecX, camSecZ, maxChebDist, Integer.MAX_VALUE);
    }

    /** Returns {@code true} if at least one {@code STATE_DIRTY} node lies within {@code maxChebDist} XZ chunks. */
    public boolean hasDirtyWithinChebyshevXz(int camSecX, int camSecZ, int maxChebDist) {
        return hasDirtyWithinChebyshevXzAtLeast(camSecX, camSecZ, maxChebDist, 1);
    }

    /** Returns {@code true} if at least {@code threshold} {@code STATE_DIRTY} nodes lie within {@code maxChebDist} XZ chunks (early-exit). */
    public boolean hasDirtyWithinChebyshevXzAtLeast(int camSecX, int camSecZ, int maxChebDist, int threshold) {
        if (threshold <= 0) {
            return true;
        }
        return countDirtyWithinChebyshevXzCapped(camSecX, camSecZ, maxChebDist, threshold) >= threshold;
    }

    private int countDirtyWithinChebyshevXzCapped(int camSecX, int camSecZ, int maxChebDist, int stopAt) {
        drainPendingWorkerEvents();
        int count = dirtyCount;
        if (count == 0 || maxChebDist < 0) {
            return 0;
        }
        if (stopAt != Integer.MAX_VALUE && count < stopAt) {
            return 0;
        }
        if (ringBucketsInitialized) {
            int drift = Math.max(Math.abs(camSecX - ringAnchorCamX), Math.abs(camSecZ - ringAnchorCamZ));
            int matched = 0;
            // Triangle inequality: every slot in ring r <= maxChebDist - drift is guaranteed <= maxChebDist.
            int guaranteedMax = Math.min(maxChebDist - drift, RADIAL_OVERFLOW_BUCKET - 1);
            for (int r = 0; r <= guaranteedMax; r++) {
                matched += radialRingCounts[r];
                if (matched >= stopAt) {
                    return matched;
                }
            }
            // Only inspect boundary rings [max(0, maxChebDist - drift + 1) .. min(OVERFLOW, maxChebDist + drift)].
            int bandStart = Math.max(0, guaranteedMax + 1);
            int bandEnd = maxChebDist >= RADIAL_OVERFLOW_BUCKET - drift
                    ? RADIAL_OVERFLOW_BUCKET
                    : Math.min(RADIAL_OVERFLOW_BUCKET, maxChebDist + drift);
            long[] keyArr = keys;
            for (int r = bandStart; r <= bandEnd; r++) {
                int rCount = radialRingCounts[r];
                if (rCount == 0) {
                    continue;
                }
                int[] bucket = radialRingBuckets[r];
                for (int i = 0; i < rCount; i++) {
                    long key = keyArr[bucket[i]];
                    int sx = PackedNodeKey.originSectionX(key);
                    int sz = PackedNodeKey.originSectionZ(key);
                    if (Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)) <= maxChebDist) {
                        if (++matched >= stopAt) {
                            return matched;
                        }
                    }
                }
            }
            return matched;
        }
        int[] list = dirtySlotList;
        long[] keyArr = keys;
        int matched = 0;
        for (int i = 0; i < count; i++) {
            long key = keyArr[list[i]];
            int sx = PackedNodeKey.originSectionX(key);
            int sz = PackedNodeKey.originSectionZ(key);
            if (Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)) <= maxChebDist) {
                if (++matched >= stopAt) {
                    return matched;
                }
            }
        }
        return matched;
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

    /** Re-queues settled sections/nodes when Clipmap LOD target changes. */
    public int reDirtyMismatchedLods(ResidentLodPredicate predicate) {
        drainPendingWorkerEvents();
        if (size == 0 || predicate == null) {
            return 0;
        }
        int requeued = 0;
        byte[] stateArr = states;
        byte[] lodArr = residentLods;
        long[] keyArr = keys;
        for (int i = 0; i < keyArr.length; i++) {
            byte st = stateArr[i];
            if (st != STATE_RESIDENT && (st != STATE_EMPTY || (lodArr[i] & 0xFF) == 0)) {
                continue;
            }
            if (predicate.needsLodTransition(keyArr[i], lodArr[i], st == STATE_EMPTY)) {
                transitionToDirty(i, DIRTY_GEO);
                requeued++;
            }
        }
        reconcileScanCursor = 0;
        return requeued;
    }

    /**
     * Incrementally re-queues settled sections/nodes with mismatched Clipmap LOD targets using a
     * persistent table cursor, bounding single-frame Render-Thread work on large residency tables.
     */
    public int reDirtyMismatchedLodsBounded(
            ResidentLodPredicate predicate, int maxTableSlots, int maxCheckedResidents, int[] outSlotsScanned) {
        drainPendingWorkerEvents();
        if (outSlotsScanned != null && outSlotsScanned.length > 0) {
            outSlotsScanned[0] = 0;
        }
        if (size == 0 || predicate == null || maxTableSlots <= 0 || maxCheckedResidents <= 0) {
            return 0;
        }
        byte[] stateArr = states;
        byte[] lodArr = residentLods;
        long[] keyArr = keys;
        int len = keyArr.length;
        int limitSlots = Math.min(maxTableSlots, len);
        int cursor = reconcileScanCursor;
        if (cursor < 0 || cursor >= len) {
            cursor = 0;
        }
        int requeued = 0;
        int checked = 0;
        int scanned = 0;
        while (scanned < limitSlots && checked < maxCheckedResidents) {
            byte st = stateArr[cursor];
            if (st == STATE_RESIDENT || (st == STATE_EMPTY && (lodArr[cursor] & 0xFF) != 0)) {
                checked++;
                if (predicate.needsLodTransition(keyArr[cursor], lodArr[cursor], st == STATE_EMPTY)) {
                    transitionToDirty(cursor, DIRTY_GEO);
                    requeued++;
                }
            }
            scanned++;
            if (++cursor >= len) {
                cursor = 0;
            }
        }
        reconcileScanCursor = cursor;
        if (outSlotsScanned != null && outSlotsScanned.length > 0) {
            outSlotsScanned[0] = scanned;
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
        Arrays.fill(sourceAuthorities, (byte) 0);
        Arrays.fill(inFlightSources, (byte) 0);
        Arrays.fill(residentLods, (byte) 0);
        Arrays.fill(inFlightLods, (byte) 0);
        Arrays.fill(gpuPresence, (byte) 0);
        Arrays.fill(visMasks, (byte) 0);
        Arrays.fill(octantFullOpaque8, (byte) 0);
        Arrays.fill(generations, 0L);
        Arrays.fill(slotToDirtyIdx, -1);
        Arrays.fill(slotToHighPrioIdx, -1);
        Arrays.fill(slotRingBucket, (byte) -1);
        Arrays.fill(slotToRingIdx, -1);
        Arrays.fill(radialRingCounts, 0);
        Arrays.fill(radialRingCursors, 0);
        ringBucketsInitialized = false;
        size = 0;
        usedSlots = 0;
        dirtyCount = 0;
        highPrioDirtyCount = 0;
        highPrioScanCursor = 0;
        dirtyScanCursor = 0;
        reconcileScanCursor = 0;
        residentCount = 0;
        pressureEvictedCount = 0;
        columnTopTable.clear();
        octantOpaqueTable.clear();
        dirtyVersion++;
        return nextEpoch;
    }

    private void addDirtySlot(int idx) {
        if (slotToDirtyIdx[idx] >= 0) {
            if ((dirtyFlags[idx] & DIRTY_HIGH_PRIORITY) != 0) {
                addHighPrioSlot(idx);
            }
            return;
        }
        int pos = dirtyCount++;
        dirtySlotList[pos] = idx;
        slotToDirtyIdx[idx] = pos;
        addToRadialBucket(idx);
        if ((dirtyFlags[idx] & DIRTY_HIGH_PRIORITY) != 0) {
            addHighPrioSlot(idx);
        }
        dirtyVersion++;
    }

    private void removeDirtySlot(int idx) {
        removeHighPrioSlot(idx);
        removeFromRadialBucket(idx);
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

    private void ensureRadialAnchor(int camSecX, int camSecZ) {
        if (ringBucketsInitialized) {
            int drift = Math.max(Math.abs(camSecX - ringAnchorCamX), Math.abs(camSecZ - ringAnchorCamZ));
            if (drift == 0 || (dirtyCount > 256 && drift <= 2)) {
                return;
            }
        }
        Arrays.fill(radialRingCounts, 0);
        Arrays.fill(radialRingCursors, 0);
        ringAnchorCamX = camSecX;
        ringAnchorCamZ = camSecZ;
        ringBucketsInitialized = true;
        int count = dirtyCount;
        int[] list = dirtySlotList;
        long[] keyArr = keys;
        int[][] buckets = radialRingBuckets;
        int[] counts = radialRingCounts;
        byte[] slotRing = slotRingBucket;
        int[] slotIdx = slotToRingIdx;
        for (int i = 0; i < count; i++) {
            int idx = list[i];
            long key = keyArr[idx];
            long dx = Math.abs((long) PackedNodeKey.originSectionX(key) - camSecX);
            long dz = Math.abs((long) PackedNodeKey.originSectionZ(key) - camSecZ);
            long cheb = Math.max(dx, dz);
            int b = cheb >= RADIAL_OVERFLOW_BUCKET ? RADIAL_OVERFLOW_BUCKET : (int) cheb;
            int[] bucket = buckets[b];
            int pos = counts[b];
            if (pos == bucket.length) {
                bucket = Arrays.copyOf(bucket, bucket.length << 1);
                buckets[b] = bucket;
            }
            bucket[pos] = idx;
            counts[b] = pos + 1;
            slotRing[idx] = (byte) b;
            slotIdx[idx] = pos;
        }
    }

    private int computeRadialBucket(long key) {
        long dx = Math.abs((long) PackedNodeKey.originSectionX(key) - ringAnchorCamX);
        long dz = Math.abs((long) PackedNodeKey.originSectionZ(key) - ringAnchorCamZ);
        long cheb = Math.max(dx, dz);
        return cheb >= RADIAL_OVERFLOW_BUCKET ? RADIAL_OVERFLOW_BUCKET : (int) cheb;
    }

    private void addToRadialBucket(int idx) {
        if (!ringBucketsInitialized || slotRingBucket[idx] >= 0) {
            return;
        }
        int b = computeRadialBucket(keys[idx]);
        int[] bucket = radialRingBuckets[b];
        int pos = radialRingCounts[b];
        if (pos == bucket.length) {
            bucket = Arrays.copyOf(bucket, bucket.length << 1);
            radialRingBuckets[b] = bucket;
        }
        bucket[pos] = idx;
        radialRingCounts[b] = pos + 1;
        slotRingBucket[idx] = (byte) b;
        slotToRingIdx[idx] = pos;
    }

    private void removeFromRadialBucket(int idx) {
        int b = slotRingBucket[idx];
        if (b < 0) {
            return;
        }
        int pos = slotToRingIdx[idx];
        int lastPos = --radialRingCounts[b];
        int[] bucket = radialRingBuckets[b];
        if (pos != lastPos) {
            int movedSlot = bucket[lastPos];
            bucket[pos] = movedSlot;
            slotToRingIdx[movedSlot] = pos;
        }
        slotRingBucket[idx] = -1;
        slotToRingIdx[idx] = -1;
    }

    private void addHighPrioSlot(int idx) {
        if (slotToHighPrioIdx[idx] >= 0) {
            return;
        }
        int pos = highPrioDirtyCount++;
        highPrioDirtySlotList[pos] = idx;
        slotToHighPrioIdx[idx] = pos;
    }

    private void removeHighPrioSlot(int idx) {
        int pos = slotToHighPrioIdx[idx];
        if (pos < 0) {
            return;
        }
        int lastPos = --highPrioDirtyCount;
        if (pos != lastPos) {
            int movedSlot = highPrioDirtySlotList[lastPos];
            highPrioDirtySlotList[pos] = movedSlot;
            slotToHighPrioIdx[movedSlot] = pos;
        }
        slotToHighPrioIdx[idx] = -1;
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
            if (gpuPresence[idx] == 0) {
                gpuPresence[idx] = lod == 0 ? (byte) GPU_LIVE_SLOTS : (byte) GPU_HORIZON_SLOTS;
            }
            residentCount++;
        }
    }

    private void allocateTables(int capacity) {
        this.keys = new long[capacity];
        this.slotOccupancy = new byte[capacity];
        this.states = new byte[capacity];
        this.dirtyFlags = new byte[capacity];
        this.sourceAuthorities = new byte[capacity];
        this.inFlightSources = new byte[capacity];
        this.residentLods = new byte[capacity];
        this.inFlightLods = new byte[capacity];
        this.gpuPresence = new byte[capacity];
        this.visMasks = new byte[capacity];
        this.octantFullOpaque8 = new byte[capacity];
        this.generations = new long[capacity];
        this.dirtySlotList = new int[capacity];
        this.slotToDirtyIdx = new int[capacity];
        Arrays.fill(this.slotToDirtyIdx, -1);
        this.highPrioDirtySlotList = new int[capacity];
        this.slotToHighPrioIdx = new int[capacity];
        Arrays.fill(this.slotToHighPrioIdx, -1);
        this.slotRingBucket = new byte[capacity];
        Arrays.fill(this.slotRingBucket, (byte) -1);
        this.slotToRingIdx = new int[capacity];
        Arrays.fill(this.slotToRingIdx, -1);
        if (this.radialRingBuckets == null) {
            this.radialRingBuckets = new int[RADIAL_RING_BUCKET_COUNT][];
            this.radialRingCounts = new int[RADIAL_RING_BUCKET_COUNT];
            for (int r = 0; r < RADIAL_RING_BUCKET_COUNT; r++) {
                this.radialRingBuckets[r] = new int[r < 4 ? INITIAL_NEAR_RING_CAPACITY : INITIAL_FAR_RING_CAPACITY];
            }
        } else {
            Arrays.fill(this.radialRingCounts, 0);
        }
        this.mask = capacity - 1;
        this.size = 0;
        this.usedSlots = 0;
        this.dirtyCount = 0;
        this.highPrioDirtyCount = 0;
        this.highPrioScanCursor = 0;
        this.dirtyScanCursor = 0;
        this.reconcileScanCursor = 0;
        this.residentCount = 0;
        this.pressureEvictedCount = 0;
    }

    private int findSlot(long key) {
        byte[] occArr = slotOccupancy;
        long[] keyArr = keys;
        int m = mask;
        int slot = mixHash(key) & m;
        while (true) {
            byte occ = occArr[slot];
            if (occ == SLOT_EMPTY) return -1;
            if (occ == SLOT_OCCUPIED && keyArr[slot] == key) return slot;
            slot = (slot + 1) & m;
        }
    }

    private int findOrInsertSlot(long key) {
        if ((usedSlots + 1) * 2 >= keys.length) {
            rehash(size * 3 >= keys.length ? keys.length * 2 : keys.length);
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
                sourceAuthorities[target] = 0;
                inFlightSources[target] = 0;
                residentLods[target] = 0;
                inFlightLods[target] = 0;
                gpuPresence[target] = 0;
                visMasks[target] = 0;
                octantFullOpaque8[target] = 0;
                generations[target] = 0L;
                slotToDirtyIdx[target] = -1;
                slotToHighPrioIdx[target] = -1;
                slotRingBucket[target] = -1;
                slotToRingIdx[target] = -1;
                size++;
                return target;
            }
            slot = (slot + 1) & mask;
        }
    }

    private void rehash(int newCapacity) {
        long[] oldKeys = keys;
        long[] oldGens = generations;
        byte[] oldOcc = slotOccupancy;
        byte[] oldStates = states;
        byte[] oldDirty = dirtyFlags;
        byte[] oldAuth = sourceAuthorities;
        byte[] oldInFlightAuth = inFlightSources;
        byte[] oldLods = residentLods;
        byte[] oldInFlightLods = inFlightLods;
        byte[] oldGpu = gpuPresence;
        byte[] oldVis = visMasks;
        byte[] oldOctant = octantFullOpaque8;
        int oldRes = residentCount;
        int oldEvict = pressureEvictedCount;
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
            sourceAuthorities[slot] = oldAuth[i];
            inFlightSources[slot] = oldInFlightAuth[i];
            residentLods[slot] = oldLods[i];
            inFlightLods[slot] = oldInFlightLods[i];
            gpuPresence[slot] = oldGpu[i];
            visMasks[slot] = oldVis[i];
            octantFullOpaque8[slot] = oldOctant[i];
            generations[slot] = oldGens[i];
            if (oldStates[i] == STATE_DIRTY) {
                addDirtySlot(slot);
            }
            size++;
            usedSlots++;
        }
        residentCount = oldRes;
        pressureEvictedCount = oldEvict;
    }

    static int mixHash(long k) {
        long h = (k ^ (k >>> 33)) * 0xff51afd7ed558ccdL;
        return (int) (h ^ (h >>> 33));
    }
}
