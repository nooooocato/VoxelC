package dev.voxelc.adapter.world;

import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LayerLightEventListener;

/**
 * Per-frame Render-Thread open-addressed cache deduplicating {@link
 * LayerLightEventListener#getDataLayerData} and column light-readiness checks across all
 * 27-neighbor snapshot captures in one frame.
 *
 * <p>Eliminates 10×–25× redundant {@code SectionPos.of(...)} allocations and ScalableLux/Starlight
 * {@code SWMRNibbleArray.toVanillaNibble()} {@code byte[2048]} copies when capturing multiple
 * vertical sections or adjacent chunks within the same frame. Cleared unconditionally at frame exit
 * so zero {@link DataLayer} references outlive a frame.
 */
final class FrameLightLayerCache {

    private static final long EMPTY_KEY = Long.MIN_VALUE;
    private static final Object NULL_MARKER = new Object();
    static final Object CACHE_MISS = new Object();

    private static final ThreadLocal<FrameLightLayerCache> CURRENT =
            ThreadLocal.withInitial(FrameLightLayerCache::new);

    private int depth;
    private LayerLightEventListener boundSkyListener;
    private LayerLightEventListener boundBlockListener;
    private final DataLayerTable skyTable = new DataLayerTable(1024);
    private final DataLayerTable blockTable = new DataLayerTable(1024);
    private final ColumnReadyTable columnReadyTable = new ColumnReadyTable(256);
    final BlockState[] borderPaletteScratch = new BlockState[256];
    final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();

    private FrameLightLayerCache() {}

    static void beginFrame() {
        FrameLightLayerCache cache = CURRENT.get();
        if (cache.depth == 0) {
            cache.clearAll();
        }
        cache.depth++;
    }

    static void endFrame() {
        FrameLightLayerCache cache = CURRENT.get();
        if (cache.depth > 0) {
            cache.depth--;
            if (cache.depth == 0) {
                cache.clearAll();
            }
        }
    }

    /**
     * Returns the active per-frame cache for the current thread, or {@code null} outside a frame
     * scope.
     */
    static FrameLightLayerCache currentActive() {
        FrameLightLayerCache cache = CURRENT.get();
        return cache.depth > 0 ? cache : null;
    }

    DataLayer getSkyLayerFast(LayerLightEventListener listener, int cx, int sy, int cz) {
        if (listener == null) {
            return null;
        }
        if (boundSkyListener != listener) {
            skyTable.clear();
            boundSkyListener = listener;
        }
        return skyTable.getOrLoad(listener, cx, sy, cz);
    }

    DataLayer getBlockLayerFast(LayerLightEventListener listener, int cx, int sy, int cz) {
        if (listener == null) {
            return null;
        }
        if (boundBlockListener != listener) {
            blockTable.clear();
            boundBlockListener = listener;
        }
        return blockTable.getOrLoad(listener, cx, sy, cz);
    }

    /**
     * Peeks cached sky layer without triggering a listener load ({@link #CACHE_MISS} on miss,
     * {@code null} on cached null).
     */
    Object peekSkyLayerFast(LayerLightEventListener listener, int cx, int sy, int cz) {
        if (listener == null || boundSkyListener != listener) {
            return CACHE_MISS;
        }
        return skyTable.peek(cx, sy, cz);
    }

    /**
     * Peeks cached block layer without triggering a listener load ({@link #CACHE_MISS} on miss,
     * {@code null} on cached null).
     */
    Object peekBlockLayerFast(LayerLightEventListener listener, int cx, int sy, int cz) {
        if (listener == null || boundBlockListener != listener) {
            return CACHE_MISS;
        }
        return blockTable.peek(cx, sy, cz);
    }

    static DataLayer getSkyLayer(LayerLightEventListener listener, int cx, int sy, int cz) {
        if (listener == null) {
            return null;
        }
        FrameLightLayerCache cache = CURRENT.get();
        if (cache.depth <= 0) {
            return listener.getDataLayerData(SectionPos.of(cx, sy, cz));
        }
        if (cache.boundSkyListener != listener) {
            cache.skyTable.clear();
            cache.boundSkyListener = listener;
        }
        return cache.skyTable.getOrLoad(listener, cx, sy, cz);
    }

    static DataLayer getBlockLayer(LayerLightEventListener listener, int cx, int sy, int cz) {
        if (listener == null) {
            return null;
        }
        FrameLightLayerCache cache = CURRENT.get();
        if (cache.depth <= 0) {
            return listener.getDataLayerData(SectionPos.of(cx, sy, cz));
        }
        if (cache.boundBlockListener != listener) {
            cache.blockTable.clear();
            cache.boundBlockListener = listener;
        }
        return cache.blockTable.getOrLoad(listener, cx, sy, cz);
    }

    private static long packColumn(int cx, int cz) {
        return (cx & 0xFFFFFFFFL) | (((long) cz) << 32);
    }

    /**
     * Returns {@code 1} if cached ready, {@code 0} if cached unready, or {@code -1} on
     * miss/inactive cache.
     */
    static int getCachedColumnLightReady(int cx, int cz) {
        FrameLightLayerCache cache = CURRENT.get();
        if (cache.depth <= 0) {
            return -1;
        }
        return cache.columnReadyTable.get(packColumn(cx, cz));
    }

    static void putCachedColumnLightReady(int cx, int cz, boolean ready) {
        FrameLightLayerCache cache = CURRENT.get();
        if (cache.depth <= 0) {
            return;
        }
        cache.columnReadyTable.put(packColumn(cx, cz), ready);
    }

    private void clearAll() {
        boundSkyListener = null;
        boundBlockListener = null;
        skyTable.clear();
        blockTable.clear();
        columnReadyTable.clear();
    }

    private static int mixLong(long k) {
        long z = (k ^ (k >>> 33)) * 0xFF51AFD7ED558CCDL;
        return (int) (z ^ (z >>> 33));
    }

    private static final class DataLayerTable {
        private long[] keys;
        private Object[] vals;
        private int[] usedSlots;
        private int mask;
        private int size;

        DataLayerTable(int initialCap) {
            int cap = Integer.highestOneBit(Math.max(16, initialCap) - 1) << 1;
            this.keys = new long[cap];
            this.vals = new Object[cap];
            this.usedSlots = new int[cap];
            this.mask = cap - 1;
            Arrays.fill(this.keys, EMPTY_KEY);
        }

        Object peek(int cx, int sy, int cz) {
            if (size == 0) {
                return CACHE_MISS;
            }
            long key = SectionPos.asLong(cx, sy, cz);
            if (key == EMPTY_KEY) {
                return CACHE_MISS;
            }
            int idx = mixLong(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == key) {
                    Object v = vals[idx];
                    return v == NULL_MARKER ? null : v;
                }
                if (k == EMPTY_KEY) {
                    return CACHE_MISS;
                }
                idx = (idx + 1) & mask;
            }
        }

        DataLayer getOrLoad(LayerLightEventListener listener, int cx, int sy, int cz) {
            long key = SectionPos.asLong(cx, sy, cz);
            if (key == EMPTY_KEY) {
                return listener.getDataLayerData(SectionPos.of(cx, sy, cz));
            }
            int idx = mixLong(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == key) {
                    Object v = vals[idx];
                    return v == NULL_MARKER ? null : (DataLayer) v;
                }
                if (k == EMPTY_KEY) {
                    DataLayer loaded = listener.getDataLayerData(SectionPos.of(cx, sy, cz));
                    Object stored = loaded != null ? loaded : NULL_MARKER;
                    keys[idx] = key;
                    vals[idx] = stored;
                    usedSlots[size++] = idx;
                    if ((size << 1) >= keys.length) {
                        rehash();
                    }
                    return loaded;
                }
                idx = (idx + 1) & mask;
            }
        }

        void clear() {
            int n = size;
            if (n == 0) {
                return;
            }
            if (n <= (keys.length >>> 2)) {
                long[] ks = keys;
                Object[] vs = vals;
                int[] used = usedSlots;
                for (int i = 0; i < n; i++) {
                    int s = used[i];
                    ks[s] = EMPTY_KEY;
                    vs[s] = null;
                }
            } else {
                Arrays.fill(keys, EMPTY_KEY);
                Arrays.fill(vals, null);
            }
            size = 0;
        }

        private void rehash() {
            long[] oldKeys = this.keys;
            Object[] oldVals = this.vals;
            int newCap = oldKeys.length << 1;
            long[] nextKeys = new long[newCap];
            Object[] nextVals = new Object[newCap];
            int[] nextUsed = new int[newCap];
            Arrays.fill(nextKeys, EMPTY_KEY);
            int nextMask = newCap - 1;
            int nextCount = 0;
            for (int i = 0; i < oldKeys.length; i++) {
                long k = oldKeys[i];
                if (k != EMPTY_KEY) {
                    int idx = mixLong(k) & nextMask;
                    while (nextKeys[idx] != EMPTY_KEY) {
                        idx = (idx + 1) & nextMask;
                    }
                    nextKeys[idx] = k;
                    nextVals[idx] = oldVals[i];
                    nextUsed[nextCount++] = idx;
                }
            }
            this.keys = nextKeys;
            this.vals = nextVals;
            this.usedSlots = nextUsed;
            this.mask = nextMask;
        }
    }

    private static final class ColumnReadyTable {
        private long[] keys;
        private byte[] vals;
        private int[] usedSlots;
        private int mask;
        private int size;

        ColumnReadyTable(int initialCap) {
            int cap = Integer.highestOneBit(Math.max(16, initialCap) - 1) << 1;
            this.keys = new long[cap];
            this.vals = new byte[cap];
            this.usedSlots = new int[cap];
            this.mask = cap - 1;
            Arrays.fill(this.keys, EMPTY_KEY);
        }

        int get(long key) {
            if (key == EMPTY_KEY || size == 0) {
                return -1;
            }
            int idx = mixLong(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == key) {
                    return vals[idx] == 1 ? 1 : 0;
                }
                if (k == EMPTY_KEY) {
                    return -1;
                }
                idx = (idx + 1) & mask;
            }
        }

        void put(long key, boolean ready) {
            if (key == EMPTY_KEY) {
                return;
            }
            if ((size + 1) * 2 >= keys.length) {
                rehash();
            }
            int idx = mixLong(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == key) {
                    vals[idx] = ready ? (byte) 1 : (byte) 2;
                    return;
                }
                if (k == EMPTY_KEY) {
                    keys[idx] = key;
                    vals[idx] = ready ? (byte) 1 : (byte) 2;
                    usedSlots[size++] = idx;
                    return;
                }
                idx = (idx + 1) & mask;
            }
        }

        void clear() {
            int n = size;
            if (n == 0) {
                return;
            }
            if (n <= (keys.length >>> 2)) {
                long[] ks = keys;
                int[] used = usedSlots;
                for (int i = 0; i < n; i++) {
                    ks[used[i]] = EMPTY_KEY;
                }
            } else {
                Arrays.fill(keys, EMPTY_KEY);
            }
            size = 0;
        }

        private void rehash() {
            long[] oldKeys = this.keys;
            byte[] oldVals = this.vals;
            int newCap = oldKeys.length << 1;
            long[] nextKeys = new long[newCap];
            byte[] nextVals = new byte[newCap];
            int[] nextUsed = new int[newCap];
            Arrays.fill(nextKeys, EMPTY_KEY);
            int nextMask = newCap - 1;
            int nextCount = 0;
            for (int i = 0; i < oldKeys.length; i++) {
                long k = oldKeys[i];
                if (k != EMPTY_KEY) {
                    int idx = mixLong(k) & nextMask;
                    while (nextKeys[idx] != EMPTY_KEY) {
                        idx = (idx + 1) & nextMask;
                    }
                    nextKeys[idx] = k;
                    nextVals[idx] = oldVals[i];
                    nextUsed[nextCount++] = idx;
                }
            }
            this.keys = nextKeys;
            this.vals = nextVals;
            this.usedSlots = nextUsed;
            this.mask = nextMask;
        }
    }
}
