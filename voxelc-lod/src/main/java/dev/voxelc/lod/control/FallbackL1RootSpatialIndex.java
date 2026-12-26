package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.Arrays;

/**
 * Zero-boxing hierarchical spatial index over rootless fallback {@code L1_2M} ({@code shift=0})
 * roots, replacing {@code O(rootCount)} linear root scans in {@link CutSetTreeQueries} with {@code
 * O(1)} {@code L2}/{@code L3}/{@code L4} cell lookups.
 */
final class FallbackL1RootSpatialIndex {

    private static final int L2_SHIFT = 2;
    private static final int L3_SHIFT = 3;
    private static final int L4_SHIFT = 4;

    private final L2BucketMap l2Buckets = new L2BucketMap();
    private final PrimitiveLongCountMap l3Counts = new PrimitiveLongCountMap();
    private final PrimitiveLongCountMap l4Counts = new PrimitiveLongCountMap();
    private int totalCount;

    void clear() {
        l2Buckets.clear();
        l3Counts.clear();
        l4Counts.clear();
        totalCount = 0;
    }

    boolean isEmpty() {
        return totalCount == 0;
    }

    int size() {
        return totalCount;
    }

    int l4Count(long l4CanonicalKey) {
        return l4Counts.get(l4CanonicalKey);
    }

    void add(long tieredKey, long canonicalKey) {
        int sx = PackedNodeKey.originSectionX(canonicalKey);
        int sy = PackedNodeKey.originSectionY(canonicalKey);
        int sz = PackedNodeKey.originSectionZ(canonicalKey);
        long l2Key = PackedNodeKey.fromSection(L2_SHIFT, sx, sy, sz);
        if (!l2Buckets.add(l2Key, tieredKey)) {
            return;
        }
        l3Counts.increment(PackedNodeKey.fromSection(L3_SHIFT, sx, sy, sz));
        l4Counts.increment(PackedNodeKey.fromSection(L4_SHIFT, sx, sy, sz));
        totalCount++;
    }

    void remove(long tieredKey, long canonicalKey) {
        if (totalCount == 0) {
            return;
        }
        int sx = PackedNodeKey.originSectionX(canonicalKey);
        int sy = PackedNodeKey.originSectionY(canonicalKey);
        int sz = PackedNodeKey.originSectionZ(canonicalKey);
        long l2Key = PackedNodeKey.fromSection(L2_SHIFT, sx, sy, sz);
        if (!l2Buckets.remove(l2Key, tieredKey)) {
            return;
        }
        l3Counts.decrement(PackedNodeKey.fromSection(L3_SHIFT, sx, sy, sz));
        l4Counts.decrement(PackedNodeKey.fromSection(L4_SHIFT, sx, sy, sz));
        totalCount = Math.max(0, totalCount - 1);
    }

    boolean hasNonRetiredInBounds(
            long boundsCanonicalKey, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet) {
        if (totalCount == 0) {
            return false;
        }
        long stripped = PackedNodeKey.stripTier(boundsCanonicalKey);
        int shift = PackedNodeKey.nodeShift(stripped);
        int x0 = PackedNodeKey.originSectionX(stripped);
        int y0 = PackedNodeKey.originSectionY(stripped);
        int z0 = PackedNodeKey.originSectionZ(stripped);
        boolean retireEmpty = retireSet == null || retireSet.isEmpty();

        if (shift == 0) {
            long exactTiered = PackedNodeKey.withTier(stripped, ResidencyTier.L1_2M);
            if (!retireEmpty && retireSet.contains(exactTiered)) {
                return false;
            }
            PyramidResidencyCache.NodeEntry e = cache.entry(exactTiered);
            return e != null
                    && e.parentTieredKey == PyramidResidencyCache.NO_PARENT
                    && e.nodeShift == 0
                    && e.tier == ResidencyTier.L1_2M;
        }
        if (shift == 1) {
            long l2Key = PackedNodeKey.fromSection(L2_SHIFT, x0, y0, z0);
            return l2Buckets.hasNonRetiredInSubBox(l2Key, x0, y0, z0, 2, retireSet, retireEmpty);
        }
        if (shift == L2_SHIFT) {
            return l2Buckets.hasNonRetired(stripped, retireSet, retireEmpty);
        }
        if (shift == L3_SHIFT) {
            if (l3Counts.get(stripped) == 0) {
                return false;
            }
            if (retireEmpty) {
                return true;
            }
            return hasNonRetiredInL3(x0, y0, z0, retireSet);
        }
        if (shift == L4_SHIFT) {
            if (l4Counts.get(stripped) == 0) {
                return false;
            }
            if (retireEmpty) {
                return true;
            }
            return hasNonRetiredInL4(x0, y0, z0, retireSet);
        }
        int ext = PackedNodeKey.extentSections(stripped);
        for (int bx = x0; bx < x0 + ext; bx += 16) {
            for (int by = y0; by < y0 + ext; by += 16) {
                for (int bz = z0; bz < z0 + ext; bz += 16) {
                    long l4Key = PackedNodeKey.fromSection(L4_SHIFT, bx, by, bz);
                    if (l4Counts.get(l4Key) == 0) {
                        continue;
                    }
                    if (retireEmpty || hasNonRetiredInL4(bx, by, bz, retireSet)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    void collectNonRetiredInBounds(
            long boundsCanonicalKey,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongList out) {
        if (totalCount == 0) {
            return;
        }
        long stripped = PackedNodeKey.stripTier(boundsCanonicalKey);
        int shift = PackedNodeKey.nodeShift(stripped);
        int x0 = PackedNodeKey.originSectionX(stripped);
        int y0 = PackedNodeKey.originSectionY(stripped);
        int z0 = PackedNodeKey.originSectionZ(stripped);
        boolean retireEmpty = retireSet == null || retireSet.isEmpty();

        if (shift == 0) {
            long exactTiered = PackedNodeKey.withTier(stripped, ResidencyTier.L1_2M);
            if (!retireEmpty && retireSet.contains(exactTiered)) {
                return;
            }
            PyramidResidencyCache.NodeEntry e = cache.entry(exactTiered);
            if (e != null
                    && e.parentTieredKey == PyramidResidencyCache.NO_PARENT
                    && e.nodeShift == 0
                    && e.tier == ResidencyTier.L1_2M) {
                CutSetTreeQueries.collectNonRetiredDescendants(exactTiered, cache, retireSet, out);
                out.add(exactTiered);
            }
            return;
        }
        if (shift == 1) {
            long l2Key = PackedNodeKey.fromSection(L2_SHIFT, x0, y0, z0);
            l2Buckets.collectNonRetiredInSubBox(
                    l2Key, x0, y0, z0, 2, cache, retireSet, retireEmpty, out);
            return;
        }
        if (shift == L2_SHIFT) {
            l2Buckets.collectNonRetired(stripped, cache, retireSet, retireEmpty, out);
            return;
        }
        if (shift == L3_SHIFT) {
            if (l3Counts.get(stripped) == 0) {
                return;
            }
            collectNonRetiredInL3(x0, y0, z0, cache, retireSet, retireEmpty, out);
            return;
        }
        if (shift == L4_SHIFT) {
            if (l4Counts.get(stripped) == 0) {
                return;
            }
            collectNonRetiredInL4(x0, y0, z0, cache, retireSet, retireEmpty, out);
            return;
        }
        int ext = PackedNodeKey.extentSections(stripped);
        for (int bx = x0; bx < x0 + ext; bx += 16) {
            for (int by = y0; by < y0 + ext; by += 16) {
                for (int bz = z0; bz < z0 + ext; bz += 16) {
                    long l4Key = PackedNodeKey.fromSection(L4_SHIFT, bx, by, bz);
                    if (l4Counts.get(l4Key) > 0) {
                        collectNonRetiredInL4(bx, by, bz, cache, retireSet, retireEmpty, out);
                    }
                }
            }
        }
    }

    private boolean hasNonRetiredInL3(int x0, int y0, int z0, PrimitiveLongHashSet retireSet) {
        for (int dx = 0; dx < 8; dx += 4) {
            for (int dy = 0; dy < 8; dy += 4) {
                for (int dz = 0; dz < 8; dz += 4) {
                    long l2Key = PackedNodeKey.fromSection(L2_SHIFT, x0 + dx, y0 + dy, z0 + dz);
                    if (l2Buckets.hasNonRetired(l2Key, retireSet, false)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean hasNonRetiredInL4(int x0, int y0, int z0, PrimitiveLongHashSet retireSet) {
        for (int dx = 0; dx < 16; dx += 8) {
            for (int dy = 0; dy < 16; dy += 8) {
                for (int dz = 0; dz < 16; dz += 8) {
                    long l3Key = PackedNodeKey.fromSection(L3_SHIFT, x0 + dx, y0 + dy, z0 + dz);
                    if (l3Counts.get(l3Key) > 0
                            && hasNonRetiredInL3(x0 + dx, y0 + dy, z0 + dz, retireSet)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void collectNonRetiredInL3(
            int x0,
            int y0,
            int z0,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            boolean retireEmpty,
            PrimitiveLongList out) {
        for (int dx = 0; dx < 8; dx += 4) {
            for (int dy = 0; dy < 8; dy += 4) {
                for (int dz = 0; dz < 8; dz += 4) {
                    long l2Key = PackedNodeKey.fromSection(L2_SHIFT, x0 + dx, y0 + dy, z0 + dz);
                    l2Buckets.collectNonRetired(l2Key, cache, retireSet, retireEmpty, out);
                }
            }
        }
    }

    private void collectNonRetiredInL4(
            int x0,
            int y0,
            int z0,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            boolean retireEmpty,
            PrimitiveLongList out) {
        for (int dx = 0; dx < 16; dx += 8) {
            for (int dy = 0; dy < 16; dy += 8) {
                for (int dz = 0; dz < 16; dz += 8) {
                    long l3Key = PackedNodeKey.fromSection(L3_SHIFT, x0 + dx, y0 + dy, z0 + dz);
                    if (l3Counts.get(l3Key) > 0) {
                        collectNonRetiredInL3(
                                x0 + dx, y0 + dy, z0 + dz, cache, retireSet, retireEmpty, out);
                    }
                }
            }
        }
    }

    /**
     * Zero-boxing open-addressed {@code long -> positive int} counter map with backward-shift
     * delete.
     */
    static final class PrimitiveLongCountMap {
        private long[] keys = new long[64];
        private int[] counts = new int[64];
        private int size;

        void clear() {
            if (size == 0) {
                return;
            }
            Arrays.fill(counts, 0);
            size = 0;
        }

        int get(long key) {
            if (size == 0) {
                return 0;
            }
            int mask = keys.length - 1;
            int slot = PrimitiveLongHashSet.mix(key) & mask;
            while (true) {
                int c = counts[slot];
                if (c == 0) {
                    return 0;
                }
                if (keys[slot] == key) {
                    return c;
                }
                slot = (slot + 1) & mask;
            }
        }

        void increment(long key) {
            if ((size + 1) * 2 >= keys.length) {
                rehash(keys.length << 1);
            }
            int mask = keys.length - 1;
            int slot = PrimitiveLongHashSet.mix(key) & mask;
            while (true) {
                int c = counts[slot];
                if (c == 0) {
                    keys[slot] = key;
                    counts[slot] = 1;
                    size++;
                    return;
                }
                if (keys[slot] == key) {
                    counts[slot] = c + 1;
                    return;
                }
                slot = (slot + 1) & mask;
            }
        }

        void decrement(long key) {
            if (size == 0) {
                return;
            }
            int mask = keys.length - 1;
            int slot = PrimitiveLongHashSet.mix(key) & mask;
            while (true) {
                int c = counts[slot];
                if (c == 0) {
                    return;
                }
                if (keys[slot] == key) {
                    if (c > 1) {
                        counts[slot] = c - 1;
                        return;
                    }
                    int cur = slot;
                    int next = (cur + 1) & mask;
                    while (counts[next] != 0) {
                        int home = PrimitiveLongHashSet.mix(keys[next]) & mask;
                        if (((next - home) & mask) >= ((next - cur) & mask)) {
                            keys[cur] = keys[next];
                            counts[cur] = counts[next];
                            cur = next;
                        }
                        next = (next + 1) & mask;
                    }
                    counts[cur] = 0;
                    size--;
                    return;
                }
                slot = (slot + 1) & mask;
            }
        }

        private void rehash(int newCap) {
            long[] oldKeys = keys;
            int[] oldCounts = counts;
            keys = new long[newCap];
            counts = new int[newCap];
            int mask = newCap - 1;
            for (int i = 0; i < oldCounts.length; i++) {
                int c = oldCounts[i];
                if (c == 0) {
                    continue;
                }
                long k = oldKeys[i];
                int slot = PrimitiveLongHashSet.mix(k) & mask;
                while (counts[slot] != 0) {
                    slot = (slot + 1) & mask;
                }
                keys[slot] = k;
                counts[slot] = c;
            }
        }
    }

    /**
     * Zero-boxing open-addressed {@code l2Key -> compact long[]} bucket map (<= 64 keys per L2
     * cell).
     */
    private static final class L2BucketMap {
        private long[] keys = new long[64];
        private long[][] buckets = new long[64][];
        private int[] sizes = new int[64];
        private int bucketCount;

        void clear() {
            if (bucketCount == 0) {
                return;
            }
            Arrays.fill(buckets, null);
            Arrays.fill(sizes, 0);
            bucketCount = 0;
        }

        boolean add(long l2Key, long tieredKey) {
            if ((bucketCount + 1) * 2 >= keys.length) {
                rehash(keys.length << 1);
            }
            int mask = keys.length - 1;
            int slot = PrimitiveLongHashSet.mix(l2Key) & mask;
            while (true) {
                long[] b = buckets[slot];
                if (b == null) {
                    keys[slot] = l2Key;
                    long[] fresh = new long[4];
                    fresh[0] = tieredKey;
                    buckets[slot] = fresh;
                    sizes[slot] = 1;
                    bucketCount++;
                    return true;
                }
                if (keys[slot] == l2Key) {
                    int n = sizes[slot];
                    for (int i = 0; i < n; i++) {
                        if (b[i] == tieredKey) {
                            return false;
                        }
                    }
                    if (n == b.length) {
                        b = Arrays.copyOf(b, Math.min(64, n << 1));
                        buckets[slot] = b;
                    }
                    b[n] = tieredKey;
                    sizes[slot] = n + 1;
                    return true;
                }
                slot = (slot + 1) & mask;
            }
        }

        boolean remove(long l2Key, long tieredKey) {
            if (bucketCount == 0) {
                return false;
            }
            int mask = keys.length - 1;
            int slot = PrimitiveLongHashSet.mix(l2Key) & mask;
            while (true) {
                long[] b = buckets[slot];
                if (b == null) {
                    return false;
                }
                if (keys[slot] == l2Key) {
                    int n = sizes[slot];
                    for (int i = 0; i < n; i++) {
                        if (b[i] == tieredKey) {
                            int last = n - 1;
                            if (i != last) {
                                b[i] = b[last];
                            }
                            if (last == 0) {
                                deleteSlot(slot, mask);
                                bucketCount--;
                            } else {
                                sizes[slot] = last;
                            }
                            return true;
                        }
                    }
                    return false;
                }
                slot = (slot + 1) & mask;
            }
        }

        boolean hasNonRetired(long l2Key, PrimitiveLongHashSet retireSet, boolean retireEmpty) {
            int slot = findSlot(l2Key);
            if (slot < 0) {
                return false;
            }
            if (retireEmpty) {
                return true;
            }
            long[] b = buckets[slot];
            for (int i = 0, n = sizes[slot]; i < n; i++) {
                if (!retireSet.contains(b[i])) {
                    return true;
                }
            }
            return false;
        }

        boolean hasNonRetiredInSubBox(
                long l2Key,
                int x0,
                int y0,
                int z0,
                int ext,
                PrimitiveLongHashSet retireSet,
                boolean retireEmpty) {
            int slot = findSlot(l2Key);
            if (slot < 0) {
                return false;
            }
            long[] b = buckets[slot];
            for (int i = 0, n = sizes[slot]; i < n; i++) {
                long k = b[i];
                if (!retireEmpty && retireSet.contains(k)) {
                    continue;
                }
                int rx = PackedNodeKey.originSectionX(k);
                int ry = PackedNodeKey.originSectionY(k);
                int rz = PackedNodeKey.originSectionZ(k);
                if (rx >= x0
                        && rx < x0 + ext
                        && ry >= y0
                        && ry < y0 + ext
                        && rz >= z0
                        && rz < z0 + ext) {
                    return true;
                }
            }
            return false;
        }

        void collectNonRetired(
                long l2Key,
                PyramidResidencyCache cache,
                PrimitiveLongHashSet retireSet,
                boolean retireEmpty,
                PrimitiveLongList out) {
            int slot = findSlot(l2Key);
            if (slot < 0) {
                return;
            }
            long[] b = buckets[slot];
            for (int i = 0, n = sizes[slot]; i < n; i++) {
                long k = b[i];
                if (retireEmpty || !retireSet.contains(k)) {
                    CutSetTreeQueries.collectNonRetiredDescendants(k, cache, retireSet, out);
                    out.add(k);
                }
            }
        }

        void collectNonRetiredInSubBox(
                long l2Key,
                int x0,
                int y0,
                int z0,
                int ext,
                PyramidResidencyCache cache,
                PrimitiveLongHashSet retireSet,
                boolean retireEmpty,
                PrimitiveLongList out) {
            int slot = findSlot(l2Key);
            if (slot < 0) {
                return;
            }
            long[] b = buckets[slot];
            for (int i = 0, n = sizes[slot]; i < n; i++) {
                long k = b[i];
                if (!retireEmpty && retireSet.contains(k)) {
                    continue;
                }
                int rx = PackedNodeKey.originSectionX(k);
                int ry = PackedNodeKey.originSectionY(k);
                int rz = PackedNodeKey.originSectionZ(k);
                if (rx >= x0
                        && rx < x0 + ext
                        && ry >= y0
                        && ry < y0 + ext
                        && rz >= z0
                        && rz < z0 + ext) {
                    CutSetTreeQueries.collectNonRetiredDescendants(k, cache, retireSet, out);
                    out.add(k);
                }
            }
        }

        private int findSlot(long l2Key) {
            if (bucketCount == 0) {
                return -1;
            }
            int mask = keys.length - 1;
            int slot = PrimitiveLongHashSet.mix(l2Key) & mask;
            while (true) {
                if (buckets[slot] == null) {
                    return -1;
                }
                if (keys[slot] == l2Key) {
                    return slot;
                }
                slot = (slot + 1) & mask;
            }
        }

        private void deleteSlot(int removedSlot, int mask) {
            int cur = removedSlot;
            int next = (cur + 1) & mask;
            while (buckets[next] != null) {
                int home = PrimitiveLongHashSet.mix(keys[next]) & mask;
                if (((next - home) & mask) >= ((next - cur) & mask)) {
                    keys[cur] = keys[next];
                    buckets[cur] = buckets[next];
                    sizes[cur] = sizes[next];
                    cur = next;
                }
                next = (next + 1) & mask;
            }
            buckets[cur] = null;
            sizes[cur] = 0;
        }

        private void rehash(int newCap) {
            long[] oldKeys = keys;
            long[][] oldBuckets = buckets;
            int[] oldSizes = sizes;
            keys = new long[newCap];
            buckets = new long[newCap][];
            sizes = new int[newCap];
            int mask = newCap - 1;
            for (int i = 0; i < oldBuckets.length; i++) {
                long[] b = oldBuckets[i];
                if (b == null) {
                    continue;
                }
                long k = oldKeys[i];
                int slot = PrimitiveLongHashSet.mix(k) & mask;
                while (buckets[slot] != null) {
                    slot = (slot + 1) & mask;
                }
                keys[slot] = k;
                buckets[slot] = b;
                sizes[slot] = oldSizes[i];
            }
        }
    }
}
