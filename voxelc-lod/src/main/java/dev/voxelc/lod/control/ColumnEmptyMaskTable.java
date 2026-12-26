package dev.voxelc.lod.control;

import java.util.Arrays;

/**
 * Pure-JDK mutable {@code 64b+} per-column {@code l0Known} / {@code l0CpuEmptyMask} table anchored
 * at each column's {@code minSecY}. Backed by a zero-boxing primitive open-addressed hash table and
 * tracked XZ bounding box for {@code O(1)} AABB rejection on hot control-plane queries.
 */
public final class ColumnEmptyMaskTable implements ColumnEmptyMaskView {

    private static final class ColumnMask {
        final int cx;
        final int cz;
        int minSecY;
        long[] knownWords;
        long[] emptyWords;

        ColumnMask(int cx, int cz, int minSecY, int wordCount) {
            this.cx = cx;
            this.cz = cz;
            this.minSecY = minSecY;
            this.knownWords = new long[Math.max(1, wordCount)];
            this.emptyWords = new long[Math.max(1, wordCount)];
        }

        void ensureCovers(int sy) {
            if (sy < minSecY) {
                int shiftBits = minSecY - sy;
                int shiftWords = (shiftBits + 63) >>> 6;
                int newMinSecY = minSecY - (shiftWords << 6);
                long[] newKnown = new long[knownWords.length + shiftWords];
                long[] newEmpty = new long[emptyWords.length + shiftWords];
                System.arraycopy(knownWords, 0, newKnown, shiftWords, knownWords.length);
                System.arraycopy(emptyWords, 0, newEmpty, shiftWords, emptyWords.length);
                this.minSecY = newMinSecY;
                this.knownWords = newKnown;
                this.emptyWords = newEmpty;
            }
            int wordIdx = (sy - minSecY) >>> 6;
            if (wordIdx >= knownWords.length) {
                int newLen = wordIdx + 1;
                this.knownWords = Arrays.copyOf(knownWords, newLen);
                this.emptyWords = Arrays.copyOf(emptyWords, newLen);
            }
        }

        boolean isKnown(int sy) {
            int offset = sy - minSecY;
            if (offset < 0) {
                return false;
            }
            int wordIdx = offset >>> 6;
            if (wordIdx >= knownWords.length) {
                return false;
            }
            return (knownWords[wordIdx] & (1L << (offset & 63))) != 0L;
        }

        boolean isEmpty(int sy) {
            int offset = sy - minSecY;
            if (offset < 0) {
                return false;
            }
            int wordIdx = offset >>> 6;
            if (wordIdx >= emptyWords.length) {
                return false;
            }
            long bit = 1L << (offset & 63);
            return (knownWords[wordIdx] & bit) != 0L && (emptyWords[wordIdx] & bit) != 0L;
        }

        boolean hasAnyKnown() {
            for (long w : knownWords) {
                if (w != 0L) {
                    return true;
                }
            }
            return false;
        }

        boolean hasAnyOccupied() {
            for (int i = 0; i < knownWords.length; i++) {
                if ((knownWords[i] & ~emptyWords[i]) != 0L) {
                    return true;
                }
            }
            return false;
        }

        int rangeKnownEmptyBits16(int y0, int count) {
            int clamped = Math.min(16, count);
            int startOff = y0 - minSecY;
            int endOff = startOff + clamped;
            int totalBits = knownWords.length << 6;
            if (endOff <= 0 || startOff >= totalBits) {
                return 0;
            }
            int shiftLeft = 0;
            int clampedStart = startOff;
            if (clampedStart < 0) {
                shiftLeft = -clampedStart;
                clampedStart = 0;
            }
            int clampedEnd = Math.min(endOff, totalBits);
            int clampedLen = clampedEnd - clampedStart;
            int mask = (1 << clampedLen) - 1;
            int wordIdx = clampedStart >>> 6;
            int bitOff = clampedStart & 63;
            long kWord = knownWords[wordIdx] >>> bitOff;
            long eWord = emptyWords[wordIdx] >>> bitOff;
            if (bitOff + clampedLen > 64 && wordIdx + 1 < knownWords.length) {
                int hiShift = 64 - bitOff;
                kWord |= knownWords[wordIdx + 1] << hiShift;
                eWord |= emptyWords[wordIdx + 1] << hiShift;
            }
            int kBits = (((int) kWord) & mask) << shiftLeft;
            int eBits = (((int) eWord) & mask) << shiftLeft;
            return (kBits & 0xFFFF) | ((eBits & 0xFFFF) << 16);
        }
    }

    private static final int DIRTY_RING_CAP = 4096;
    private static final int DIRTY_RING_MASK = DIRTY_RING_CAP - 1;
    private static final int REMOVED_RING_CAP = 2048;
    private static final int REMOVED_RING_MASK = REMOVED_RING_CAP - 1;

    private long[] keys = new long[64];
    private ColumnMask[] values = new ColumnMask[64];
    private int size;
    private int minCx = Integer.MAX_VALUE;
    private int maxCx = Integer.MIN_VALUE;
    private int minCz = Integer.MAX_VALUE;
    private int maxCz = Integer.MIN_VALUE;
    private boolean boundsDirty;
    private long mutationVersion;
    private long removalVersion;
    private final long[] dirtyColRing = new long[DIRTY_RING_CAP];
    private long dirtyWriteSeq;
    private final long[] removedColRing = new long[REMOVED_RING_CAP];
    private long removedWriteSeq;

    /** Sets arbitrary {@code 64b+} per-column masks anchored at {@code minSecY}. */
    public void setColumnMasks(int cx, int cz, int minSecY, long[] knownWords, long[] emptyWords) {
        if (knownWords == null || knownWords.length == 0) {
            removeColumn(cx, cz);
            return;
        }
        int wordCount = knownWords.length;
        ColumnMask mask = new ColumnMask(cx, cz, minSecY, wordCount);
        System.arraycopy(knownWords, 0, mask.knownWords, 0, wordCount);
        if (emptyWords != null) {
            int copyLen = Math.min(wordCount, emptyWords.length);
            for (int i = 0; i < copyLen; i++) {
                mask.emptyWords[i] = emptyWords[i] & knownWords[i];
            }
        }
        if (mask.hasAnyKnown()) {
            long colKey = packColumnKey(cx, cz);
            boolean existed = getMask(colKey) != null;
            putMask(colKey, mask);
            mutationVersion++;
            recordDirtyColumn(colKey);
            if (existed) {
                removalVersion++;
                recordRemovedColumn(colKey);
            }
        } else {
            removeColumn(cx, cz);
        }
    }

    /**
     * Sets 128-section per-column masks ({@code lo} = offsets {@code 0..63}, {@code hi} = {@code
     * 64..127}).
     */
    public void setColumnMasks128(
            int cx, int cz, int minSecY, long knownLo, long knownHi, long emptyLo, long emptyHi) {
        if (knownLo == 0L && knownHi == 0L) {
            removeColumn(cx, cz);
            return;
        }
        ColumnMask mask = new ColumnMask(cx, cz, minSecY, knownHi != 0L ? 2 : 1);
        mask.knownWords[0] = knownLo;
        mask.emptyWords[0] = emptyLo & knownLo;
        if (knownHi != 0L) {
            mask.knownWords[1] = knownHi;
            mask.emptyWords[1] = emptyHi & knownHi;
        }
        long colKey = packColumnKey(cx, cz);
        boolean existed = getMask(colKey) != null;
        putMask(colKey, mask);
        mutationVersion++;
        recordDirtyColumn(colKey);
        if (existed) {
            removalVersion++;
            recordRemovedColumn(colKey);
        }
    }

    /** Sets a compact 64-section per-column mask anchored at {@code minSecY}. */
    public void setColumnMasks64(int cx, int cz, int minSecY, long knownMask, long emptyMask) {
        setColumnMasks128(cx, cz, minSecY, knownMask, 0L, emptyMask, 0L);
    }

    /** Updates a single section's live {@code L0} known/empty state. */
    public void setSectionState(int sx, int sy, int sz, boolean known, boolean empty) {
        long colKey = packColumnKey(sx, sz);
        ColumnMask mask = getMask(colKey);
        if (!known && mask == null) {
            return;
        }
        if (mask == null) {
            mask = new ColumnMask(sx, sz, sy & ~63, 1);
            putMask(colKey, mask);
        }
        mask.ensureCovers(sy);
        int offset = sy - mask.minSecY;
        int wordIdx = offset >>> 6;
        long bit = 1L << (offset & 63);
        if (known) {
            mask.knownWords[wordIdx] |= bit;
            if (empty) {
                mask.emptyWords[wordIdx] |= bit;
            } else {
                mask.emptyWords[wordIdx] &= ~bit;
            }
            mutationVersion++;
            recordDirtyColumn(colKey);
        } else {
            mask.knownWords[wordIdx] &= ~bit;
            mask.emptyWords[wordIdx] &= ~bit;
            mutationVersion++;
            removalVersion++;
            recordDirtyColumn(colKey);
            recordRemovedColumn(colKey);
            if (!mask.hasAnyKnown()) {
                removeColumn(sx, sz);
            }
        }
    }

    /** Removes all live {@code L0} residency state for chunk column {@code (cx, cz)}. */
    public void removeColumn(int cx, int cz) {
        long colKey = packColumnKey(cx, cz);
        int mask = keys.length - 1;
        int slot = mixSlot(colKey, mask);
        while (true) {
            ColumnMask v = values[slot];
            if (v == null) {
                return;
            }
            if (keys[slot] == colKey) {
                deleteSlot(slot, mask);
                size--;
                mutationVersion++;
                removalVersion++;
                recordDirtyColumn(colKey);
                recordRemovedColumn(colKey);
                if (size == 0) {
                    resetBounds();
                } else if (cx == minCx || cx == maxCx || cz == minCz || cz == maxCz) {
                    boundsDirty = true;
                }
                return;
            }
            slot = (slot + 1) & mask;
        }
    }

    /** Clears all live {@code L0} column masks. */
    public void clear() {
        if (size == 0) {
            return;
        }
        Arrays.fill(values, null);
        size = 0;
        mutationVersion++;
        removalVersion++;
        dirtyWriteSeq += DIRTY_RING_CAP + 1L;
        removedWriteSeq += REMOVED_RING_CAP + 1L;
        resetBounds();
    }

    /**
     * Prunes any live {@code L0} column mask strictly outside {@code maxCheb} chunks of {@code
     * (camCx, camCz)}, keeping {@code l0CpuEmptyMask} synchronized with retention-evicted {@code
     * L0} VRAM slots after fast teleports. Executes in {@code O(1)} (4 comparisons) during steady
     * state when all tracked columns lie within bounds.
     */
    public int pruneOutsideChebyshev(int camCx, int camCz, int maxCheb) {
        if (size == 0 || maxCheb < 0) {
            return 0;
        }
        int minKeepX = camCx - maxCheb;
        int maxKeepX = camCx + maxCheb;
        int minKeepZ = camCz - maxCheb;
        int maxKeepZ = camCz + maxCheb;
        if (minCx >= minKeepX && maxCx <= maxKeepX && minCz >= minKeepZ && maxCz <= maxKeepZ) {
            return 0;
        }
        int removed = 0;
        int mask = keys.length - 1;
        int newMinCx = Integer.MAX_VALUE;
        int newMaxCx = Integer.MIN_VALUE;
        int newMinCz = Integer.MAX_VALUE;
        int newMaxCz = Integer.MIN_VALUE;
        int i = 0;
        while (i < values.length) {
            ColumnMask v = values[i];
            if (v != null
                    && (v.cx < minKeepX || v.cx > maxKeepX || v.cz < minKeepZ || v.cz > maxKeepZ)) {
                long removedKey = keys[i];
                deleteSlot(i, mask);
                size--;
                removed++;
                recordDirtyColumn(removedKey);
                recordRemovedColumn(removedKey);
            } else {
                if (v != null) {
                    if (v.cx < newMinCx) newMinCx = v.cx;
                    if (v.cx > newMaxCx) newMaxCx = v.cx;
                    if (v.cz < newMinCz) newMinCz = v.cz;
                    if (v.cz > newMaxCz) newMaxCz = v.cz;
                }
                i++;
            }
        }
        if (size == 0) {
            resetBounds();
        } else {
            minCx = newMinCx;
            maxCx = newMaxCx;
            minCz = newMinCz;
            maxCz = newMaxCz;
            boundsDirty = false;
        }
        if (removed > 0) {
            mutationVersion++;
            removalVersion++;
        }
        return removed;
    }

    @Override
    public long mutationVersion() {
        return mutationVersion;
    }

    @Override
    public long removalVersion() {
        return removalVersion;
    }

    /** Monotonic dirty-column write cursor for O(dirty) incremental L0 reconciliation. */
    long dirtyWriteSeq() {
        return dirtyWriteSeq;
    }

    /**
     * Copies every column key mutated since {@code sinceSeq} into {@code outColKeys}
     * (deduplicated). Returns {@code false} when the ring overflowed or {@link #clear()}
     * invalidated incremental state.
     */
    boolean copyDirtyColumnsSince(long sinceSeq, PrimitiveLongHashSet outColKeys) {
        long delta = dirtyWriteSeq - sinceSeq;
        if (delta < 0L || delta > DIRTY_RING_CAP) {
            return false;
        }
        for (long seq = sinceSeq; seq < dirtyWriteSeq; seq++) {
            outColKeys.add(dirtyColRing[(int) (seq & DIRTY_RING_MASK)]);
        }
        return true;
    }

    /**
     * Monotonic removed-column write cursor for zero-gap atomic {@code L0 -> L1} handoff priority.
     */
    long removedWriteSeq() {
        return removedWriteSeq;
    }

    /**
     * Copies columns removed or replaced since {@code sinceSeq} into {@code outColKeys}; returns
     * {@code false} on overflow.
     */
    boolean copyRemovedColumnsSince(long sinceSeq, PrimitiveLongHashSet outColKeys) {
        long delta = removedWriteSeq - sinceSeq;
        if (delta < 0L || delta > REMOVED_RING_CAP) {
            return false;
        }
        for (long seq = sinceSeq; seq < removedWriteSeq; seq++) {
            outColKeys.add(removedColRing[(int) (seq & REMOVED_RING_MASK)]);
        }
        return true;
    }

    static int unpackColX(long colKey) {
        return (int) (colKey >>> 32);
    }

    static int unpackColZ(long colKey) {
        return (int) colKey;
    }

    private void recordDirtyColumn(long colKey) {
        dirtyColRing[(int) (dirtyWriteSeq & DIRTY_RING_MASK)] = colKey;
        dirtyWriteSeq++;
    }

    private void recordRemovedColumn(long colKey) {
        removedColRing[(int) (removedWriteSeq & REMOVED_RING_MASK)] = colKey;
        removedWriteSeq++;
    }

    /** Returns the number of live-loaded {@code L0} chunk columns currently tracked. */
    public int liveColumnCount() {
        return size;
    }

    @Override
    public boolean mayIntersectL0Columns(
            int minCxQuery, int maxCxExcl, int minCzQuery, int maxCzExcl) {
        return size > 0
                && maxCxExcl > minCx
                && minCxQuery <= maxCx
                && maxCzExcl > minCz
                && minCzQuery <= maxCz;
    }

    @Override
    public boolean hasLiveL0Bounds() {
        return true;
    }

    @Override
    public int minL0Cx() {
        ensureBounds();
        return minCx;
    }

    @Override
    public int maxL0Cx() {
        ensureBounds();
        return maxCx;
    }

    @Override
    public int minL0Cz() {
        ensureBounds();
        return minCz;
    }

    @Override
    public int maxL0Cz() {
        ensureBounds();
        return maxCz;
    }

    /**
     * Returns {@code true} iff column {@code (cx, cz)} already has at least one occupied
     * (non-empty) live {@code L0} section.
     */
    public boolean hasAnyOccupiedInColumn(int cx, int cz) {
        if (size == 0 || cx < minCx || cx > maxCx || cz < minCz || cz > maxCz) {
            return false;
        }
        ColumnMask mask = getMask(packColumnKey(cx, cz));
        return mask != null && mask.hasAnyOccupied();
    }

    @Override
    public boolean isColumnLiveLoaded(int cx, int cz) {
        return size > 0
                && cx >= minCx
                && cx <= maxCx
                && cz >= minCz
                && cz <= maxCz
                && getMask(packColumnKey(cx, cz)) != null;
    }

    @Override
    public boolean isL0Known(int sx, int sy, int sz) {
        if (size == 0 || sx < minCx || sx > maxCx || sz < minCz || sz > maxCz) {
            return false;
        }
        ColumnMask mask = getMask(packColumnKey(sx, sz));
        return mask != null && mask.isKnown(sy);
    }

    @Override
    public boolean isL0Empty(int sx, int sy, int sz) {
        if (size == 0 || sx < minCx || sx > maxCx || sz < minCz || sz > maxCz) {
            return false;
        }
        ColumnMask mask = getMask(packColumnKey(sx, sz));
        return mask != null && mask.isEmpty(sy);
    }

    @Override
    public boolean isL0Occupied(int sx, int sy, int sz) {
        if (size == 0 || sx < minCx || sx > maxCx || sz < minCz || sz > maxCz) {
            return false;
        }
        ColumnMask mask = getMask(packColumnKey(sx, sz));
        return mask != null && mask.isKnown(sy) && !mask.isEmpty(sy);
    }

    @Override
    public int columnRangeKnownEmptyBits16(int cx, int cz, int y0, int count) {
        if (size == 0 || count <= 0 || cx < minCx || cx > maxCx || cz < minCz || cz > maxCz) {
            return 0;
        }
        ColumnMask mask = getMask(packColumnKey(cx, cz));
        return mask != null ? mask.rangeKnownEmptyBits16(y0, count) : 0;
    }

    private ColumnMask getMask(long colKey) {
        int mask = keys.length - 1;
        int slot = mixSlot(colKey, mask);
        while (true) {
            ColumnMask v = values[slot];
            if (v == null) {
                return null;
            }
            if (keys[slot] == colKey) {
                return v;
            }
            slot = (slot + 1) & mask;
        }
    }

    private void putMask(long colKey, ColumnMask value) {
        if ((size + 1) * 2 >= keys.length) {
            rehash(keys.length * 2);
        }
        int mask = keys.length - 1;
        int slot = mixSlot(colKey, mask);
        while (true) {
            ColumnMask existing = values[slot];
            if (existing == null) {
                keys[slot] = colKey;
                values[slot] = value;
                size++;
                includeBounds(value.cx, value.cz);
                return;
            }
            if (keys[slot] == colKey) {
                values[slot] = value;
                return;
            }
            slot = (slot + 1) & mask;
        }
    }

    private void deleteSlot(int removedSlot, int mask) {
        int cur = removedSlot;
        int next = (cur + 1) & mask;
        while (values[next] != null) {
            int home = mixSlot(keys[next], mask);
            if (((next - home) & mask) >= ((next - cur) & mask)) {
                keys[cur] = keys[next];
                values[cur] = values[next];
                cur = next;
            }
            next = (next + 1) & mask;
        }
        values[cur] = null;
    }

    private void rehash(int newCap) {
        long[] oldKeys = keys;
        ColumnMask[] oldValues = values;
        keys = new long[newCap];
        values = new ColumnMask[newCap];
        int mask = newCap - 1;
        for (int i = 0; i < oldValues.length; i++) {
            ColumnMask v = oldValues[i];
            if (v == null) {
                continue;
            }
            long k = oldKeys[i];
            int slot = mixSlot(k, mask);
            while (values[slot] != null) {
                slot = (slot + 1) & mask;
            }
            keys[slot] = k;
            values[slot] = v;
        }
    }

    private void includeBounds(int cx, int cz) {
        if (cx < minCx) {
            minCx = cx;
        }
        if (cx > maxCx) {
            maxCx = cx;
        }
        if (cz < minCz) {
            minCz = cz;
        }
        if (cz > maxCz) {
            maxCz = cz;
        }
    }

    private void resetBounds() {
        minCx = Integer.MAX_VALUE;
        maxCx = Integer.MIN_VALUE;
        minCz = Integer.MAX_VALUE;
        maxCz = Integer.MIN_VALUE;
        boundsDirty = false;
    }

    private void ensureBounds() {
        if (boundsDirty) {
            recomputeBounds();
        }
    }

    private void recomputeBounds() {
        resetBounds();
        for (ColumnMask v : values) {
            if (v != null) {
                includeBounds(v.cx, v.cz);
            }
        }
    }

    private static int mixSlot(long key, int mask) {
        long h = key ^ (key >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        return (int) h & mask;
    }

    private static long packColumnKey(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFF_FFFFL);
    }
}
