package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Zero-boxing horizontal column index, compact {@code DORMANT_HIDDEN} super-node list, and
 * monotonic dirty-node ring supporting O(dirty) incremental {@code reconcileL0Precedence} in {@link
 * CutSetTreeQueries} without bloating {@link PyramidResidencyCache}.
 */
final class PyramidHorizIndex {

    private static final int DIRTY_NODE_RING_CAP = 4096;
    private static final int DIRTY_NODE_RING_MASK = DIRTY_NODE_RING_CAP - 1;

    private long[] keys = new long[128];
    private PyramidResidencyCache.NodeEntry[] heads = new PyramidResidencyCache.NodeEntry[128];
    private int columnCount;
    private final ArrayList<PyramidResidencyCache.NodeEntry> activeSuperEntries =
            new ArrayList<>(64);
    private final ArrayList<PyramidResidencyCache.NodeEntry> dormantSuperEntries =
            new ArrayList<>(64);
    private final ArrayList<PyramidResidencyCache.NodeEntry> derivedEntries = new ArrayList<>(16);
    private final ArrayList<PyramidResidencyCache.NodeEntry> zoomBoostedEntries =
            new ArrayList<>(16);
    private final ArrayList<PyramidResidencyCache.NodeEntry> activeFine1mEntries =
            new ArrayList<>(16);
    private final long[] dirtyNodeRing = new long[DIRTY_NODE_RING_CAP];
    private long dirtyNodeWriteSeq;
    private final FallbackL1RootSpatialIndex.PrimitiveLongCountMap l4ResidentCounts =
            new FallbackL1RootSpatialIndex.PrimitiveLongCountMap();
    private int oversizedShiftCount;

    void clear() {
        Arrays.fill(heads, null);
        columnCount = 0;
        l4ResidentCounts.clear();
        oversizedShiftCount = 0;
        for (int i = 0, n = activeSuperEntries.size(); i < n; i++) {
            activeSuperEntries.get(i).activeSuperIndex = -1;
        }
        activeSuperEntries.clear();
        for (int i = 0, n = dormantSuperEntries.size(); i < n; i++) {
            dormantSuperEntries.get(i).dormantSuperIndex = -1;
        }
        dormantSuperEntries.clear();
        for (int i = 0, n = derivedEntries.size(); i < n; i++) {
            derivedEntries.get(i).derivedIndex = -1;
        }
        derivedEntries.clear();
        for (int i = 0, n = zoomBoostedEntries.size(); i < n; i++) {
            zoomBoostedEntries.get(i).zoomBoostedIndex = -1;
        }
        zoomBoostedEntries.clear();
        for (int i = 0, n = activeFine1mEntries.size(); i < n; i++) {
            activeFine1mEntries.get(i).activeFine1mIndex = -1;
        }
        activeFine1mEntries.clear();
        dirtyNodeWriteSeq += DIRTY_NODE_RING_CAP + 1L;
    }

    static long horizKeyOf(long canonicalKey) {
        return canonicalKey & ~0xFFL;
    }

    PyramidResidencyCache.NodeEntry head(long horizKey) {
        if (columnCount == 0) {
            return null;
        }
        int mask = keys.length - 1;
        int slot = mixSlot(horizKey, mask);
        while (true) {
            PyramidResidencyCache.NodeEntry h = heads[slot];
            if (h == null) {
                return null;
            }
            if (keys[slot] == horizKey) {
                return h;
            }
            slot = (slot + 1) & mask;
        }
    }

    int l4ResidentCount(long l4CanonicalKey) {
        return l4ResidentCounts.get(l4CanonicalKey);
    }

    boolean hasOversizedNodes() {
        return oversizedShiftCount > 0;
    }

    void add(PyramidResidencyCache.NodeEntry entry) {
        if (entry.nodeShift <= 4) {
            l4ResidentCounts.increment(l4KeyOf(entry.canonicalKey));
        } else {
            oversizedShiftCount++;
        }
        long hk = horizKeyOf(entry.canonicalKey);
        if ((columnCount + 1) * 2 >= keys.length) {
            rehash(keys.length * 2);
        }
        int mask = keys.length - 1;
        int slot = mixSlot(hk, mask);
        while (true) {
            PyramidResidencyCache.NodeEntry existing = heads[slot];
            if (existing == null) {
                keys[slot] = hk;
                entry.horizNext = null;
                heads[slot] = entry;
                columnCount++;
                return;
            }
            if (keys[slot] == hk) {
                entry.horizNext = existing;
                heads[slot] = entry;
                return;
            }
            slot = (slot + 1) & mask;
        }
    }

    void remove(PyramidResidencyCache.NodeEntry entry) {
        if (entry.nodeShift <= 4) {
            l4ResidentCounts.decrement(l4KeyOf(entry.canonicalKey));
        } else {
            oversizedShiftCount = Math.max(0, oversizedShiftCount - 1);
        }
        long hk = horizKeyOf(entry.canonicalKey);
        int mask = keys.length - 1;
        int slot = mixSlot(hk, mask);
        while (true) {
            PyramidResidencyCache.NodeEntry cur = heads[slot];
            if (cur == null) {
                entry.horizNext = null;
                return;
            }
            if (keys[slot] == hk) {
                if (cur == entry) {
                    PyramidResidencyCache.NodeEntry nextHead = entry.horizNext;
                    entry.horizNext = null;
                    if (nextHead != null) {
                        heads[slot] = nextHead;
                    } else {
                        deleteEmptySlot(slot, mask);
                        columnCount--;
                    }
                    return;
                }
                PyramidResidencyCache.NodeEntry prev = cur;
                cur = cur.horizNext;
                while (cur != null) {
                    if (cur == entry) {
                        prev.horizNext = cur.horizNext;
                        entry.horizNext = null;
                        return;
                    }
                    prev = cur;
                    cur = cur.horizNext;
                }
                entry.horizNext = null;
                return;
            }
            slot = (slot + 1) & mask;
        }
    }

    void trackActiveSuper(PyramidResidencyCache.NodeEntry e, boolean shouldTrack) {
        if (shouldTrack) {
            if (e.nodeShift > 0 && e.activeSuperIndex < 0) {
                e.activeSuperIndex = activeSuperEntries.size();
                activeSuperEntries.add(e);
            }
        } else if (e.activeSuperIndex >= 0) {
            int idx = e.activeSuperIndex;
            int lastIdx = activeSuperEntries.size() - 1;
            if (idx != lastIdx) {
                PyramidResidencyCache.NodeEntry moved = activeSuperEntries.get(lastIdx);
                activeSuperEntries.set(idx, moved);
                moved.activeSuperIndex = idx;
            }
            activeSuperEntries.remove(lastIdx);
            e.activeSuperIndex = -1;
        }
    }

    List<PyramidResidencyCache.NodeEntry> activeSuperEntries() {
        return activeSuperEntries;
    }

    void trackDormantSuper(PyramidResidencyCache.NodeEntry e, boolean shouldTrack) {
        if (shouldTrack) {
            if (e.nodeShift > 0 && e.dormantSuperIndex < 0) {
                e.dormantSuperIndex = dormantSuperEntries.size();
                dormantSuperEntries.add(e);
            }
        } else if (e.dormantSuperIndex >= 0) {
            int idx = e.dormantSuperIndex;
            int lastIdx = dormantSuperEntries.size() - 1;
            if (idx != lastIdx) {
                PyramidResidencyCache.NodeEntry moved = dormantSuperEntries.get(lastIdx);
                dormantSuperEntries.set(idx, moved);
                moved.dormantSuperIndex = idx;
            }
            dormantSuperEntries.remove(lastIdx);
            e.dormantSuperIndex = -1;
        }
    }

    List<PyramidResidencyCache.NodeEntry> dormantSuperEntries() {
        return dormantSuperEntries;
    }

    void trackDerived(PyramidResidencyCache.NodeEntry e, boolean shouldTrack) {
        if (shouldTrack) {
            if (e.derivedIndex < 0) {
                e.derivedIndex = derivedEntries.size();
                derivedEntries.add(e);
            }
        } else if (e.derivedIndex >= 0) {
            int idx = e.derivedIndex;
            int lastIdx = derivedEntries.size() - 1;
            if (idx != lastIdx) {
                PyramidResidencyCache.NodeEntry moved = derivedEntries.get(lastIdx);
                derivedEntries.set(idx, moved);
                moved.derivedIndex = idx;
            }
            derivedEntries.remove(lastIdx);
            e.derivedIndex = -1;
        }
    }

    List<PyramidResidencyCache.NodeEntry> derivedEntries() {
        return derivedEntries;
    }

    void trackZoomBoosted(PyramidResidencyCache.NodeEntry e, boolean shouldTrack) {
        if (shouldTrack) {
            if (e.zoomBoostedIndex < 0) {
                e.zoomBoostedIndex = zoomBoostedEntries.size();
                zoomBoostedEntries.add(e);
            }
        } else if (e.zoomBoostedIndex >= 0) {
            int idx = e.zoomBoostedIndex;
            int lastIdx = zoomBoostedEntries.size() - 1;
            if (idx != lastIdx) {
                PyramidResidencyCache.NodeEntry moved = zoomBoostedEntries.get(lastIdx);
                zoomBoostedEntries.set(idx, moved);
                moved.zoomBoostedIndex = idx;
            }
            zoomBoostedEntries.remove(lastIdx);
            e.zoomBoostedIndex = -1;
        }
    }

    List<PyramidResidencyCache.NodeEntry> zoomBoostedEntries() {
        return zoomBoostedEntries;
    }

    void trackActiveFine1m(PyramidResidencyCache.NodeEntry e, boolean shouldTrack) {
        if (shouldTrack) {
            if (e.nodeShift == 0 && e.tier == ResidencyTier.L1_1M && e.activeFine1mIndex < 0) {
                e.activeFine1mIndex = activeFine1mEntries.size();
                activeFine1mEntries.add(e);
            }
        } else if (e.activeFine1mIndex >= 0) {
            int idx = e.activeFine1mIndex;
            int lastIdx = activeFine1mEntries.size() - 1;
            if (idx != lastIdx) {
                PyramidResidencyCache.NodeEntry moved = activeFine1mEntries.get(lastIdx);
                activeFine1mEntries.set(idx, moved);
                moved.activeFine1mIndex = idx;
            }
            activeFine1mEntries.remove(lastIdx);
            e.activeFine1mIndex = -1;
        }
    }

    List<PyramidResidencyCache.NodeEntry> activeFine1mEntries() {
        return activeFine1mEntries;
    }

    void recordDirtyNode(long tieredKey) {
        dirtyNodeRing[(int) (dirtyNodeWriteSeq & DIRTY_NODE_RING_MASK)] = tieredKey;
        dirtyNodeWriteSeq++;
    }

    long dirtyNodeWriteSeq() {
        return dirtyNodeWriteSeq;
    }

    boolean copyDirtyNodesSince(long sinceSeq, PrimitiveLongList outKeys) {
        long delta = dirtyNodeWriteSeq - sinceSeq;
        if (delta < 0L || delta > DIRTY_NODE_RING_CAP) {
            return false;
        }
        for (long seq = sinceSeq; seq < dirtyNodeWriteSeq; seq++) {
            outKeys.add(dirtyNodeRing[(int) (seq & DIRTY_NODE_RING_MASK)]);
        }
        return true;
    }

    private void deleteEmptySlot(int removedSlot, int mask) {
        int cur = removedSlot;
        int next = (cur + 1) & mask;
        while (heads[next] != null) {
            int home = mixSlot(keys[next], mask);
            if (((next - home) & mask) >= ((next - cur) & mask)) {
                keys[cur] = keys[next];
                heads[cur] = heads[next];
                cur = next;
            }
            next = (next + 1) & mask;
        }
        heads[cur] = null;
    }

    private void rehash(int newCap) {
        long[] oldKeys = keys;
        PyramidResidencyCache.NodeEntry[] oldHeads = heads;
        keys = new long[newCap];
        heads = new PyramidResidencyCache.NodeEntry[newCap];
        int mask = newCap - 1;
        for (int i = 0; i < oldHeads.length; i++) {
            PyramidResidencyCache.NodeEntry h = oldHeads[i];
            if (h == null) {
                continue;
            }
            long k = oldKeys[i];
            int slot = mixSlot(k, mask);
            while (heads[slot] != null) {
                slot = (slot + 1) & mask;
            }
            keys[slot] = k;
            heads[slot] = h;
        }
    }

    private static long l4KeyOf(long canonicalKey) {
        return PackedNodeKey.nodeShift(canonicalKey) == 4
                ? canonicalKey
                : PackedNodeKey.fromSection(
                        4,
                        PackedNodeKey.originSectionX(canonicalKey),
                        PackedNodeKey.originSectionY(canonicalKey),
                        PackedNodeKey.originSectionZ(canonicalKey));
    }

    private static int mixSlot(long key, int mask) {
        long h = key ^ (key >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        return (int) h & mask;
    }
}
