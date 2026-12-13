package dev.voxelc.core.streaming;

import dev.voxelc.core.layout.SuperNodeCollapse;
import java.util.Arrays;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;

/**
 * Single Source of Truth (SSOT) open-addressed primitive SoA table tracking authoritative section
 * and macro-node residency, {@link SectionSourceKind} provenance, compile state fenced by
 * {@code (worldEpoch, generation)}, GPU presence, face visibility, and {@code octantFullOpaque8}
 * keyed strictly by 55-bit {@link NodeKey}.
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

    /** Zero-allocation predicate deciding whether a settled node needs a Clipmap LOD transition. */
    @FunctionalInterface
    public interface ResidentLodPredicate {
        boolean needsLodTransition(long nodeKey, byte residentLod, boolean isEmpty);
    }

    /** Predicate checking live/horizon GPU residency per {@code (sx, sy, sz)} for empty-column audits. */
    @FunctionalInterface
    public interface HorizonSectionPresencePredicate {
        boolean isResident(int sx, int sy, int sz);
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

    private final MpscSectionDropRing workerRing = new MpscSectionDropRing();
    private long activeDrainEpoch;
    private final MpscSectionDropRing.EventConsumer workerEventConsumer = this::applyWorkerEvent;
    private final SeqlockedPrimitiveMap columnTopTable =
            new SeqlockedPrimitiveMap(INITIAL_COLUMN_CAPACITY, UNKNOWN_TOP_SECTION_Y);
    private final SeqlockedPrimitiveMap octantOpaqueTable =
            new SeqlockedPrimitiveMap(INITIAL_CAPACITY, 0);
    private final ColumnHorizonIndex columnHorizon = new ColumnHorizonIndex(512);
    private LongConsumer horizonRewindCallback;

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
        return markSectionDirty(NodeKey.packLod0(sx, sy, sz), flags);
    }

    /** Marks a packed {@link NodeKey} dirty with {@code flags}, advancing its monotonic generation. */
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
        addDirtySlot(idx);
        dirtyFlags[idx] = (byte) ((dirtyFlags[idx] & 0xFF) | cleanFlags);
        if ((cleanFlags & DIRTY_HIGH_PRIORITY) != 0) {
            anyHighPriorityDirty = true;
        }
        generations[idx] = ++nextGeneration;
    }

    /** Marks an already-tracked section dirty without inserting unloaded sections. */
    public boolean markDirtyIfTracked(int sx, int sy, int sz, int flags) {
        drainPendingWorkerEvents();
        return markDirtyIfTrackedInternal(NodeKey.packLod0(sx, sy, sz), flags);
    }

    /** Marks an already-tracked {@link NodeKey} dirty without inserting unloaded entries. */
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

    /**
     * Atomically applies a Restricted Octree parent&harr;child swap paired with
     * {@code VmaRegionArena.commitNodeSwap}: retires {@code retiredNodeKeys} and commits
     * {@code installedNodeKeys} (including zero-slot {@code EMPTY_TOMBSTONE} buried-solid or
     * empty-sky super-nodes retaining {@code nodeFullOpaque8}) with zero parent/child GPU overlap.
     */
    public void applyNodeSwapCommit(
            long[] retiredNodeKeys,
            long[] installedNodeKeys,
            byte[] installedLods,
            SectionSourceKind[] installedSources,
            byte[] installedVisMasks,
            byte[] installedNodeOpaque8,
            int[] installedGpuMasks) {
        drainPendingWorkerEvents();
        if (retiredNodeKeys != null) {
            for (long rk : retiredNodeKeys) {
                removeSectionInternal(rk);
            }
        }
        if (installedNodeKeys == null || installedNodeKeys.length == 0) {
            return;
        }
        for (int i = 0; i < installedNodeKeys.length; i++) {
            long nk = installedNodeKeys[i];
            int idx = findOrInsertSlot(nk);
            byte prevOpaque = octantFullOpaque8[idx];
            SectionSourceKind src = installedSources[i];
            boolean empty = src == SectionSourceKind.EMPTY_TOMBSTONE;
            sourceAuthorities[idx] = src.code();
            visMasks[idx] = installedVisMasks != null ? installedVisMasks[i] : 0;
            applyCompletionAt(idx, installedLods[i], empty);
            if (!empty) {
                gpuPresence[idx] = (byte) (installedGpuMasks != null
                        ? installedGpuMasks[i]
                        : (installedLods[i] == 0 ? GPU_LIVE_SLOTS : GPU_HORIZON_SLOTS));
            }
            if (generations[idx] == 0L) {
                generations[idx] = ++nextGeneration;
            }
            byte nextOpaque = installedNodeOpaque8 != null ? installedNodeOpaque8[i] : 0;
            updateOctantMaskAndDirtyNeighbors(idx, nk, prevOpaque, nextOpaque);
        }
    }

    /**
     * Returns {@code true} if any strict ancestor ({@code nodeShift + 1..4}) or immediate child
     * ({@code nodeShift - 1}) of {@code nodeKey} currently owns a GPU slot, guarding against
     * overlapping parent+child Z-fighting.
     */
    public boolean hasResidentAncestorOrDescendant(long nodeKey) {
        drainPendingWorkerEvents();
        int shift = NodeKey.nodeShift(nodeKey);
        long cur = nodeKey;
        for (int s = shift; s < NodeKey.MAX_NODE_SHIFT; s++) {
            cur = NodeKey.parent(cur);
            int pIdx = findSlot(cur);
            if (pIdx >= 0 && gpuPresence[pIdx] != 0) {
                return true;
            }
        }
        if (shift > 0) {
            for (int oct = 0; oct < 8; oct++) {
                long ck = NodeKey.child(nodeKey, oct);
                int cIdx = findSlot(ck);
                if (cIdx >= 0 && gpuPresence[cIdx] != 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Checks Restricted Octree {@code 2:1} balance around {@code nodeKey}: verifies no face-adjacent
     * active node differs by more than {@code 1} {@code nodeShift} level.
     */
    public boolean isRestrictedOctreeBalanced(long nodeKey) {
        drainPendingWorkerEvents();
        int shift = NodeKey.nodeShift(nodeKey);
        int nx = NodeKey.nx(nodeKey);
        int ny = NodeKey.ny(nodeKey);
        int nz = NodeKey.nz(nodeKey);
        for (int d = 0; d < 6; d++) {
            int qx = nx + FACE_DX[d];
            int qy = ny + FACE_DY[d];
            int qz = nz + FACE_DZ[d];
            if (qx < NodeKey.MIN_NXZ || qx > NodeKey.MAX_NXZ
                    || qz < NodeKey.MIN_NXZ || qz > NodeKey.MAX_NXZ
                    || qy < NodeKey.MIN_NY || qy > NodeKey.MAX_NY) {
                continue;
            }
            long sameShiftNb = NodeKey.pack(shift, qx, qz, qy);
            // Check coarser ancestors differing by >= 2 shifts
            long anc = sameShiftNb;
            for (int s = shift; s < NodeKey.MAX_NODE_SHIFT; s++) {
                anc = NodeKey.parent(anc);
                if (!SuperNodeCollapse.isRestrictedOctreeShiftDeltaValid(shift, s + 1)) {
                    int aIdx = findSlot(anc);
                    if (aIdx >= 0 && gpuPresence[aIdx] != 0) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** Classifies a {@code 4×4×4} super-node at {@code nodeKey} against its 6 tracked cardinal neighbors. */
    public SuperNodeCollapse.CollapseKind classifySuperNode4x4x4(
            long nodeKey, long nonEmptyChildren64, long fullOpaqueChildren64, byte[] neighborMasks6Scratch) {
        drainPendingWorkerEvents();
        byte[] nb = (neighborMasks6Scratch != null && neighborMasks6Scratch.length >= 6)
                ? neighborMasks6Scratch : new byte[6];
        int shift = NodeKey.nodeShift(nodeKey);
        int nx = NodeKey.nx(nodeKey);
        int ny = NodeKey.ny(nodeKey);
        int nz = NodeKey.nz(nodeKey);
        for (int d = 0; d < 6; d++) {
            int qx = nx + FACE_DX[d];
            int qy = ny + FACE_DY[d];
            int qz = nz + FACE_DZ[d];
            nb[d] = (qx >= NodeKey.MIN_NXZ && qx <= NodeKey.MAX_NXZ
                    && qz >= NodeKey.MIN_NXZ && qz <= NodeKey.MAX_NXZ
                    && qy >= NodeKey.MIN_NY && qy <= NodeKey.MAX_NY)
                    ? readNeighborNodeFullOpaque8(NodeKey.pack(shift, qx, qz, qy))
                    : 0;
        }
        return SuperNodeCollapse.classify4x4x4Collapse(nonEmptyChildren64, fullOpaqueChildren64, nb);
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
            markNodeDirtyInternal(NodeKey.packLod0(chunkX, sy, chunkZ), DIRTY_GEO, SectionSourceKind.LIVE_WORLD);
        }
    }

    /** Removes all sections belonging to unloaded chunk column {@code (chunkX, chunkZ)}. */
    public int markChunkColumnUnloaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        drainPendingWorkerEvents();
        clearColumnTopSectionY(chunkX, chunkZ);
        int removed = 0;
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            if (removeSectionInternal(NodeKey.packLod0(chunkX, sy, chunkZ))) {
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
        columnTopTable.put(NodeKey.columnKey(0, chunkX, chunkZ),
                Math.clamp(topSecY, Short.MIN_VALUE, Short.MAX_VALUE));
    }

    /** Lock-free thread-safe read of the highest non-air section Y for {@code (chunkX, chunkZ)}. */
    public int columnTopSectionY(int chunkX, int chunkZ) {
        return columnTopTable.get(NodeKey.columnKey(0, chunkX, chunkZ));
    }

    /** Removes any recorded top section Y for {@code (chunkX, chunkZ)}. */
    public void clearColumnTopSectionY(int chunkX, int chunkZ) {
        columnTopTable.remove(NodeKey.columnKey(0, chunkX, chunkZ));
    }

    /**
     * Returns {@code true} if this column's own surface/canopy cap ({@code topSy} or {@code topSy - 1})
     * is still {@code STATE_DIRTY} or {@code STATE_IN_FLIGHT} without an existing GPU slot.
     */
    public boolean isColumnSurfaceCapPending(int chunkX, int chunkZ, int topSy) {
        return isCapSectionPending(NodeKey.packLod0(chunkX, topSy, chunkZ))
                || isCapSectionPending(NodeKey.packLod0(chunkX, topSy - 1, chunkZ));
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
        int idx = findSlot(nodeKey);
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

    /** Registers a Render-Thread callback invoked whenever a dropped horizon job clears a tracked column. */
    public void setHorizonRewindCallback(LongConsumer callback) {
        this.horizonRewindCallback = callback;
    }

    /** Enqueues an asynchronous horizon drop into the MPSC worker ring without touching Render-Thread state. */
    public void markHorizonSectionDropped(int sx, int sy, int sz) {
        workerRing.offerHorizonDrop(NodeKey.packLod0(sx, sy, sz), worldEpoch);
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
            return;
        }
        if (kind == MpscSectionDropRing.EVENT_HORIZON_DROP) {
            int sx = NodeKey.originSectionX(nodeKey);
            int sy = NodeKey.originSectionY(nodeKey);
            int sz = NodeKey.originSectionZ(nodeKey);
            long colKey = NodeKey.columnKey(0, sx, sz);
            if (columnHorizon.clearHorizonSectionInFlight(colKey, horizonSectionBit(sy))
                    && horizonRewindCallback != null) {
                horizonRewindCallback.accept(colKey);
            }
        }
    }

    private void updateOctantMaskAndDirtyNeighbors(int idx, long nodeKey, byte prevMask, byte nextMask) {
        octantFullOpaque8[idx] = nextMask;
        octantOpaqueTable.put(nodeKey, nextMask & 0xFF);
        if ((prevMask & ~nextMask) != 0) {
            int shift = NodeKey.nodeShift(nodeKey);
            int nx = NodeKey.nx(nodeKey);
            int ny = NodeKey.ny(nodeKey);
            int nz = NodeKey.nz(nodeKey);
            for (int d = 0; d < 6; d++) {
                int qx = nx + FACE_DX[d];
                int qy = ny + FACE_DY[d];
                int qz = nz + FACE_DZ[d];
                if (qx >= NodeKey.MIN_NXZ && qx <= NodeKey.MAX_NXZ
                        && qz >= NodeKey.MIN_NXZ && qz <= NodeKey.MAX_NXZ
                        && qy >= NodeKey.MIN_NY && qy <= NodeKey.MAX_NY) {
                    markDirtyIfTrackedInternal(NodeKey.pack(shift, qx, qz, qy), DIRTY_GEO);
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

    /** Synchronizes GPU arena eviction for a section whose chunk is still loaded. */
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
        return anyHighPriorityDirty && dirtyCount > 0;
    }

    public void forEachDirtyBounded(int maxEntries, DirtyEntryVisitor visitor) {
        drainPendingWorkerEvents();
        int count = dirtyCount;
        if (count == 0) {
            anyHighPriorityDirty = false;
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
            if (anyHighPriorityDirty) {
                boolean foundHigh = false;
                for (int i = 0; i < count; i++) {
                    int idx = dirtySlotList[i];
                    int fl = dirtyFlags[idx] & 0xFF;
                    if ((fl & DIRTY_HIGH_PRIORITY) != 0) {
                        foundHigh = true;
                        visitor.accept(keys[idx], fl, generations[idx], residentLods[idx]);
                    }
                }
                anyHighPriorityDirty = foundHigh;
            }
        } finally {
            iteratingDirty = false;
        }
    }

    /** Returns {@code true} if at least one {@code STATE_DIRTY} node lies within {@code maxChebDist} XZ chunks. */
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
            int sx = NodeKey.originSectionX(key);
            int sz = NodeKey.originSectionZ(key);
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

    /** Re-queues settled sections/nodes when Clipmap LOD target changes. */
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
                transitionToDirty(i, DIRTY_GEO);
                requeued++;
            }
        }
        return requeued;
    }

    /** Horizon column lifecycle helpers (consolidated from {@code HorizonColumnTable}). */
    public void onHorizonLiveChunkLoaded(int cx, int cz) {
        drainPendingWorkerEvents();
        columnHorizon.markLiveLoaded(NodeKey.columnKey(0, cx, cz));
    }

    public void removeHorizonColumn(int cx, int cz) {
        drainPendingWorkerEvents();
        columnHorizon.remove(NodeKey.columnKey(0, cx, cz));
    }

    public void clearHorizonColumnLiveAndProxy(int cx, int cz) {
        drainPendingWorkerEvents();
        columnHorizon.clearLiveAndHorizon(NodeKey.columnKey(0, cx, cz));
    }

    public void setHorizonColumnInFlight(int cx, int cz, long enqueuedMask, boolean replacedStaleLod0, long preservedMask) {
        setHorizonColumnInFlight(cx, cz, enqueuedMask, replacedStaleLod0, preservedMask, 0);
    }

    public void setHorizonColumnInFlight(
            int cx, int cz, long enqueuedMask, boolean replacedStaleLod0, long preservedMask, int targetLod) {
        drainPendingWorkerEvents();
        long colKey = NodeKey.columnKey(0, cx, cz);
        byte clampedTarget = targetLod > 0 ? (byte) Math.clamp(targetLod, 1, 7) : 0;
        if (preservedMask != 0L) {
            columnHorizon.setHorizonResidentMask(colKey, preservedMask, (byte) 0, clampedTarget);
        }
        if (replacedStaleLod0) {
            columnHorizon.markNeedsMacroReconcile(colKey);
        }
        if (enqueuedMask != 0L) {
            columnHorizon.addInFlightMask(colKey, enqueuedMask, clampedTarget);
        }
    }

    public void markHorizonColumnNeedsReconcile(int cx, int cz) {
        drainPendingWorkerEvents();
        columnHorizon.markNeedsMacroReconcile(NodeKey.columnKey(0, cx, cz));
    }

    public void setHorizonColumnAlreadyResident(int cx, int cz, boolean liveLoaded, long residentMask) {
        setHorizonColumnAlreadyResident(cx, cz, liveLoaded, residentMask, 0, 0);
    }

    public void setHorizonColumnAlreadyResident(
            int cx, int cz, boolean liveLoaded, long residentMask, int actualLod, int targetLod) {
        drainPendingWorkerEvents();
        long colKey = NodeKey.columnKey(0, cx, cz);
        columnHorizon.clearNeedsMacroReconcileAtSlot(columnHorizon.findSlot(colKey));
        if (liveLoaded) {
            columnHorizon.markLiveCommitted(colKey);
        } else {
            byte aLod = actualLod > 0 ? (byte) Math.clamp(actualLod, 1, 7) : 0;
            byte tLod = targetLod > 0 ? (byte) Math.clamp(targetLod, 1, 7) : 0;
            columnHorizon.setHorizonResidentMask(colKey, residentMask, aLod, tLod);
        }
    }

    /** Returns the tracked horizon LOD ({@code 1..7}) for column {@code (cx, cz)}, or {@code 0} when unset. */
    public int horizonResidentLod(int cx, int cz) {
        int slot = columnHorizon.findSlot(NodeKey.columnKey(0, cx, cz));
        if (slot < 0 || (columnHorizon.flags[slot] & ColumnHorizonIndex.FLAG_RESIDENT) == 0) {
            return 0;
        }
        return columnHorizon.residentLod[slot] & 0xFF;
    }

    /** Returns the 64-bit section-Y bitmask of tracked horizon sections in {@code (cx, cz)}. */
    public long horizonResidentMask(int cx, int cz) {
        int slot = columnHorizon.findSlot(NodeKey.columnKey(0, cx, cz));
        if (slot < 0 || (columnHorizon.flags[slot] & ColumnHorizonIndex.FLAG_RESIDENT) == 0) {
            return 0L;
        }
        return columnHorizon.residentMask[slot];
    }

    public boolean isHorizonColumnReadyOrInFlight(int cx, int cz) {
        return isHorizonColumnReadyOrInFlight(cx, cz, true, 0);
    }

    public boolean isHorizonColumnReadyOrInFlight(int cx, int cz, boolean liveLoaded) {
        return isHorizonColumnReadyOrInFlight(cx, cz, liveLoaded, 0);
    }

    /** Returns {@code true} if column {@code (cx, cz)} already has a horizon proxy resident or in flight. */
    public boolean isHorizonColumnInFlightOrResident(int cx, int cz) {
        int slot = columnHorizon.findSlot(NodeKey.columnKey(0, cx, cz));
        if (slot < 0) {
            return false;
        }
        return columnHorizon.inFlightMask[slot] != 0L
                || (columnHorizon.flags[slot] & ColumnHorizonIndex.FLAG_RESIDENT) != 0;
    }

    public boolean isHorizonColumnReadyOrInFlight(int cx, int cz, boolean liveLoaded, int targetLod) {
        int slot = columnHorizon.findSlot(NodeKey.columnKey(0, cx, cz));
        if (slot < 0) {
            return false;
        }
        if (!liveLoaded && (columnHorizon.flags[slot]
                & (ColumnHorizonIndex.FLAG_LIVE_LOADED | ColumnHorizonIndex.FLAG_LIVE_COMMITTED)) != 0) {
            columnHorizon.clearLiveFlagsAtSlot(slot);
        }
        if (columnHorizon.inFlightMask[slot] != 0L) {
            return true;
        }
        boolean needsReconcile = (columnHorizon.flags[slot] & ColumnHorizonIndex.FLAG_NEEDS_MACRO_RECONCILE) != 0;
        if (needsReconcile) {
            return false;
        }
        if ((columnHorizon.flags[slot] & ColumnHorizonIndex.FLAG_LIVE_COMMITTED) != 0) {
            return true;
        }
        if ((columnHorizon.flags[slot] & ColumnHorizonIndex.FLAG_RESIDENT) == 0) {
            return false;
        }
        if (!liveLoaded && targetLod > 0) {
            int curTarget = columnHorizon.reconciledTargetLod[slot] & 0xFF;
            int curLod = columnHorizon.residentLod[slot] & 0xFF;
            if (curLod == 0 || (curTarget != targetLod && curLod != targetLod)) {
                return false;
            }
        }
        return true;
    }

    public void clearHorizonLiveFlags(int cx, int cz) {
        drainPendingWorkerEvents();
        columnHorizon.clearLiveFlags(NodeKey.columnKey(0, cx, cz));
    }

    /** Updates column horizon residency on upload outcome; returns {@code true} if scan rewind is needed. */
    public boolean onHorizonUploadOutcome(int sx, int sy, int sz, byte lodLevel, boolean uploaded, boolean empty) {
        drainPendingWorkerEvents();
        long colKey = NodeKey.columnKey(0, sx, sz);
        long secBit = horizonSectionBit(sy);
        if (lodLevel == 0) {
            if (uploaded && !empty) {
                columnHorizon.onLiveLod0SectionCommitted(colKey, secBit);
            } else if (empty) {
                columnHorizon.onLiveSectionEmpty(colKey, secBit);
            } else {
                columnHorizon.clearInFlightSection(colKey, secBit);
            }
            return false;
        }
        int slot = columnHorizon.findSlot(colKey);
        if (slot < 0) {
            return false;
        }
        if ((columnHorizon.flags[slot] & ColumnHorizonIndex.FLAG_LIVE_COMMITTED) != 0) {
            columnHorizon.clearInFlightSectionAtSlot(slot, secBit);
            return false;
        }
        if ((columnHorizon.flags[slot] & ColumnHorizonIndex.FLAG_RESIDENT) == 0
                && columnHorizon.inFlightMask[slot] == 0L) {
            return false;
        }
        if (uploaded && !empty) {
            columnHorizon.promoteHorizonSectionAtSlot(slot, secBit, lodLevel);
            columnHorizon.clearInFlightSectionAtSlot(slot, secBit);
            return false;
        } else if (empty) {
            columnHorizon.clearInFlightSectionAtSlot(slot, secBit);
            return false;
        }
        columnHorizon.clearHorizonAtSlot(slot);
        return true;
    }

    public boolean onHorizonArenaEvicted(int sx, int sz) {
        drainPendingWorkerEvents();
        return columnHorizon.clearHorizonIfTracked(NodeKey.columnKey(0, sx, sz));
    }

    public void markHorizonSectionResidentForTest(int sx, int sy, int sz) {
        columnHorizon.setHorizonResidentMask(NodeKey.columnKey(0, sx, sz), horizonSectionBit(sy));
    }

    public int trackedHorizonColumnCount() {
        drainPendingWorkerEvents();
        return columnHorizon.residentCount;
    }

    public String debugHorizonColumnState(int cx, int cz) {
        drainPendingWorkerEvents();
        int slot = columnHorizon.findSlot(NodeKey.columnKey(0, cx, cz));
        if (slot < 0) {
            return "absent";
        }
        return String.format(java.util.Locale.ROOT,
                "flags=0x%X inFlight=%d inFlightMask=0x%X mask=0x%X",
                columnHorizon.flags[slot] & 0xFF,
                Long.bitCount(columnHorizon.inFlightMask[slot]),
                columnHorizon.inFlightMask[slot],
                columnHorizon.residentMask[slot]);
    }

    public int countEmptyTrackedHorizonColumns(
            HorizonSectionPresencePredicate predicate, int minSecY, int maxSecY) {
        drainPendingWorkerEvents();
        if (predicate == null || columnHorizon.residentCount == 0 || maxSecY < minSecY) {
            return 0;
        }
        return columnHorizon.countEmptyResidentColumns(predicate, minSecY, maxSecY);
    }

    public void pruneHorizonColumnsOutsideChebyshev(int camCx, int camCz, int maxRadius) {
        drainPendingWorkerEvents();
        columnHorizon.pruneOutsideChebyshev(camCx, camCz, maxRadius);
    }

    /** Canonical 64-bit section-Y bitmask shared between {@link WorldSectionResidencyTable} and {@code VclodHorizonStreamer}. */
    public static long horizonSectionBit(int sy) {
        return 1L << Math.clamp(sy + 16, 0, 63);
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
        size = 0;
        usedSlots = 0;
        dirtyCount = 0;
        residentCount = 0;
        pressureEvictedCount = 0;
        columnTopTable.clear();
        octantOpaqueTable.clear();
        columnHorizon.clear();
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
        this.mask = capacity - 1;
        this.size = 0;
        this.usedSlots = 0;
        this.dirtyCount = 0;
        this.dirtyScanCursor = 0;
        this.residentCount = 0;
        this.pressureEvictedCount = 0;
        this.anyHighPriorityDirty = false;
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
                sourceAuthorities[target] = 0;
                inFlightSources[target] = 0;
                residentLods[target] = 0;
                inFlightLods[target] = 0;
                gpuPresence[target] = 0;
                visMasks[target] = 0;
                octantFullOpaque8[target] = 0;
                generations[target] = 0L;
                slotToDirtyIdx[target] = -1;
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
                if ((oldDirty[i] & DIRTY_HIGH_PRIORITY) != 0) {
                    anyHighPriorityDirty = true;
                }
            }
            size++;
            usedSlots++;
        }
        residentCount = oldRes;
        pressureEvictedCount = oldEvict;
    }

    static int mixHash(long k) {
        long h = k * 0x9E3779B97F4A7C15L;
        return (int) (h ^ (h >>> 32));
    }
}
