package dev.voxelc.lod.storage;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;

/**
 * Wait-free single-writer multi-reader primitive long-to-{@link VclodPyramidDiskStore.PageLocation}
 * hash table ({@code 0 B} heap allocation on concurrent lookups). Mutations occur strictly under
 * the owning store's {@code ioOwnerLock}; rehashes and clears publish a fresh immutable {@link
 * Table} reference atomically without mutating in-flight reader tables.
 */
final class PrimitivePageDirectory {

    private static final long EMPTY_KEY = Long.MIN_VALUE;
    private static final VarHandle LONG_ARRAY_VH =
            MethodHandles.arrayElementVarHandle(long[].class);
    private static final VarHandle OBJ_ARRAY_VH =
            MethodHandles.arrayElementVarHandle(VclodPyramidDiskStore.PageLocation[].class);

    private static final class Table {
        final long[] keys;
        final VclodPyramidDiskStore.PageLocation[] values;
        final int mask;

        Table(int capPow2) {
            this.keys = new long[capPow2];
            Arrays.fill(this.keys, EMPTY_KEY);
            this.values = new VclodPyramidDiskStore.PageLocation[capPow2];
            this.mask = capPow2 - 1;
        }
    }

    @FunctionalInterface
    interface EntryVisitor {
        void accept(long pageKey, VclodPyramidDiskStore.PageLocation loc);
    }

    private volatile Table table;
    private volatile int size;
    private int usedSlots;

    PrimitivePageDirectory(int initialCapPow2) {
        int cap = Integer.highestOneBit(Math.max(16, initialCapPow2 - 1)) << 1;
        this.table = new Table(cap);
    }

    VclodPyramidDiskStore.PageLocation get(long key) {
        Table t = this.table;
        long[] ks = t.keys;
        VclodPyramidDiskStore.PageLocation[] vs = t.values;
        int m = t.mask;
        int idx = mix(key) & m;
        while (true) {
            long k = (long) LONG_ARRAY_VH.getAcquire(ks, idx);
            if (k == key) {
                return (VclodPyramidDiskStore.PageLocation) OBJ_ARRAY_VH.getAcquire(vs, idx);
            }
            if (k == EMPTY_KEY) {
                return null;
            }
            idx = (idx + 1) & m;
        }
    }

    VclodPyramidDiskStore.PageLocation put(long key, VclodPyramidDiskStore.PageLocation val) {
        Table t = this.table;
        if ((usedSlots + 1) * 2 >= t.keys.length) {
            int targetCap = (size + 1) * 4 >= t.keys.length ? (t.keys.length << 1) : t.keys.length;
            rehash(targetCap);
            t = this.table;
        }
        long[] ks = t.keys;
        VclodPyramidDiskStore.PageLocation[] vs = t.values;
        int m = t.mask;
        int idx = mix(key) & m;
        while (true) {
            long k = ks[idx];
            if (k == EMPTY_KEY) {
                OBJ_ARRAY_VH.setRelease(vs, idx, val);
                LONG_ARRAY_VH.setRelease(ks, idx, key);
                usedSlots++;
                size++;
                return null;
            }
            if (k == key) {
                VclodPyramidDiskStore.PageLocation prev = vs[idx];
                OBJ_ARRAY_VH.setRelease(vs, idx, val);
                if (prev == null && val != null) {
                    size++;
                }
                return prev;
            }
            idx = (idx + 1) & m;
        }
    }

    boolean removeIfMatch(long key, VclodPyramidDiskStore.PageLocation expected) {
        Table t = this.table;
        long[] ks = t.keys;
        VclodPyramidDiskStore.PageLocation[] vs = t.values;
        int m = t.mask;
        int idx = mix(key) & m;
        while (true) {
            long k = ks[idx];
            if (k == EMPTY_KEY) {
                return false;
            }
            if (k == key) {
                if (vs[idx] == expected) {
                    OBJ_ARRAY_VH.setRelease(vs, idx, null);
                    size = Math.max(0, size - 1);
                    return true;
                }
                return false;
            }
            idx = (idx + 1) & m;
        }
    }

    void forEachLive(EntryVisitor visitor) {
        Table t = this.table;
        long[] ks = t.keys;
        VclodPyramidDiskStore.PageLocation[] vs = t.values;
        for (int i = 0; i < ks.length; i++) {
            long k = (long) LONG_ARRAY_VH.getAcquire(ks, i);
            if (k != EMPTY_KEY) {
                VclodPyramidDiskStore.PageLocation v =
                        (VclodPyramidDiskStore.PageLocation) OBJ_ARRAY_VH.getAcquire(vs, i);
                if (v != null) {
                    visitor.accept(k, v);
                }
            }
        }
    }

    void clear() {
        this.table = new Table(16);
        this.size = 0;
        this.usedSlots = 0;
    }

    int size() {
        return size;
    }

    long[] copyKeysForGeometryEpoch(int expectedEpoch) {
        Table t = this.table;
        long[] ks = t.keys;
        VclodPyramidDiskStore.PageLocation[] vs = t.values;
        long[] out = new long[Math.max(0, size)];
        int w = 0;
        for (int i = 0; i < ks.length; i++) {
            long k = (long) LONG_ARRAY_VH.getAcquire(ks, i);
            if (k != EMPTY_KEY) {
                VclodPyramidDiskStore.PageLocation loc =
                        (VclodPyramidDiskStore.PageLocation) OBJ_ARRAY_VH.getAcquire(vs, i);
                if (loc != null && loc.geometryEpoch() == expectedEpoch) {
                    if (w == out.length) {
                        out = Arrays.copyOf(out, Math.max(16, out.length << 1));
                    }
                    out[w++] = k;
                }
            }
        }
        return w == out.length ? out : Arrays.copyOf(out, w);
    }

    private void rehash(int newCap) {
        Table old = this.table;
        long[] oldK = old.keys;
        VclodPyramidDiskStore.PageLocation[] oldV = old.values;
        Table next = new Table(newCap);
        long[] nk = next.keys;
        VclodPyramidDiskStore.PageLocation[] nv = next.values;
        int nm = next.mask;
        int count = 0;
        for (int i = 0; i < oldK.length; i++) {
            long k = oldK[i];
            VclodPyramidDiskStore.PageLocation v = oldV[i];
            if (k != EMPTY_KEY && v != null) {
                int idx = mix(k) & nm;
                while (nk[idx] != EMPTY_KEY) {
                    idx = (idx + 1) & nm;
                }
                nk[idx] = k;
                nv[idx] = v;
                count++;
            }
        }
        this.table = next;
        this.usedSlots = count;
        this.size = count;
    }

    private static int mix(long k) {
        k ^= (k >>> 33);
        k *= 0xff51afd7ed558ccdL;
        k ^= (k >>> 33);
        return (int) k;
    }
}
