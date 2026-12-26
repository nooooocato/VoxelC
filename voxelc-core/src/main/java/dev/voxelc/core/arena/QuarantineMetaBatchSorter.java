package dev.voxelc.core.arena;

import java.util.Arrays;

/**
 * Reusable zero-allocation collector and deterministic in-place ascending-{@code ownerSlot} sorter
 * for {@code N+3} quarantine / retirement {@code SectionMeta} {@code FLAG_ACTIVE = 0} writes.
 *
 * <p>Sorting slots strictly ascending before staging through {@link ArenaSectionPoolWriter} lets
 * {@code RingStagingBelt} coalesce contiguous runs in {@code O(1)} without triggering {@code
 * O(K^2)} {@code carveOutOverlap} scans during burst coarsening or batch retirements.
 */
final class QuarantineMetaBatchSorter {

    private static final int INSERTION_SORT_THRESHOLD = 32;

    private int[] slots;
    private int count;

    QuarantineMetaBatchSorter(int initialCapacity) {
        this.slots = new int[Math.max(16, initialCapacity)];
    }

    void clear() {
        count = 0;
    }

    int size() {
        return count;
    }

    void add(int ownerSlot) {
        if (ownerSlot < 0) {
            return;
        }
        if (count == slots.length) {
            slots = Arrays.copyOf(slots, slots.length << 1);
        }
        slots[count++] = ownerSlot;
    }

    void addAll(int primarySlot, int[] continuationSlots) {
        add(primarySlot);
        if (continuationSlots != null) {
            for (int cs : continuationSlots) {
                add(cs);
            }
        }
    }

    /**
     * Sorts all collected {@code ownerSlot}s in strictly ascending order, deduplicates, coalesces
     * adjacent runs, and stages {@code SectionMeta} {@code FLAG_ACTIVE = 0} writes through {@code
     * writer}.
     */
    void flushZeroedSectionMeta(ArenaSectionPoolWriter writer) {
        int n = count;
        if (n <= 0) {
            return;
        }
        count = 0;
        flushZeroedSectionMeta(slots, n, writer);
    }

    /**
     * Pure stateless helper sorting {@code slots[0..length)} ascending and staging zeroed {@code
     * SectionMeta}.
     */
    static void flushZeroedSectionMeta(int[] slots, int length, ArenaSectionPoolWriter writer) {
        if (length <= 0) {
            return;
        }
        if (length == 1) {
            writer.zeroSectionMetaSlot(slots[0]);
            return;
        }
        sortAscending(slots, length);
        int i = 0;
        while (i < length) {
            int runStart = slots[i];
            int runEnd = runStart;
            i++;
            while (i < length) {
                int next = slots[i];
                if (next == runEnd) {
                    i++;
                    continue;
                }
                if (next == runEnd + 1) {
                    runEnd = next;
                    i++;
                } else {
                    break;
                }
            }
            int runLen = runEnd - runStart + 1;
            if (runLen == 1) {
                writer.zeroSectionMetaSlot(runStart);
            } else {
                writer.zeroSectionMetaRange(runStart, runLen);
            }
        }
    }

    /**
     * Strictly zero-allocation in-place ascending sort of {@code a[0..length)}. Uses insertion sort
     * for small batches ({@code <= 32}) and bottom-up in-place heapsort for larger batches so
     * OpenJDK merge-run temporary buffers are never allocated.
     */
    static void sortAscending(int[] a, int length) {
        if (length <= 1) {
            return;
        }
        if (length <= INSERTION_SORT_THRESHOLD) {
            insertionSort(a, length);
            return;
        }
        for (int start = (length >>> 1) - 1; start >= 0; start--) {
            siftDown(a, start, length);
        }
        for (int end = length - 1; end > 0; end--) {
            int max = a[0];
            a[0] = a[end];
            a[end] = max;
            siftDown(a, 0, end);
        }
    }

    private static void insertionSort(int[] a, int length) {
        for (int i = 1; i < length; i++) {
            int val = a[i];
            int j = i - 1;
            while (j >= 0 && a[j] > val) {
                a[j + 1] = a[j];
                j--;
            }
            a[j + 1] = val;
        }
    }

    private static void siftDown(int[] a, int root, int end) {
        int val = a[root];
        int half = end >>> 1;
        while (root < half) {
            int child = (root << 1) + 1;
            int right = child + 1;
            if (right < end && a[right] > a[child]) {
                child = right;
            }
            if (a[child] <= val) {
                break;
            }
            a[root] = a[child];
            root = child;
        }
        a[root] = val;
    }
}
