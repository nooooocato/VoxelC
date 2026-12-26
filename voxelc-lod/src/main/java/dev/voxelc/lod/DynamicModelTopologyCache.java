package dev.voxelc.lod;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bounded emitted-quad content-hash LRU classifying dynamic multipart / custom / FRAPI models into
 * {@link ModelPrototype} + default {@code BSK-on-80B} {@code u8 dSurv} without per-cell geometry
 * rescans ({@code [DEC-20261212-01]}).
 *
 * <p>Operates directly on primitive {@link Stream1InputQuadBuffer} geometry with {@code 0 B} heap
 * allocation on cache hits (open-addressed fixed fast-path hash table backed by a bounded LRU
 * overflow).
 */
public final class DynamicModelTopologyCache {

    /** Default bounded LRU capacity. */
    public static final int DEFAULT_CAPACITY = 512;

    private static final int FAST_TABLE_SIZE = 1024;
    private static final int FAST_TABLE_MASK = FAST_TABLE_SIZE - 1;

    /** Immutable topology classification returned by the content-hash LRU. */
    public record Entry(
            ModelPrototype prototype,
            int baseSurvivalKey,
            boolean hasSolidAlphaTranslucent,
            boolean hasDiagonalPlanes) {
        public static final Entry DEFAULT_GENERAL =
                new Entry(ModelPrototype.UNKNOWN, BskSurvivalCodec.KEY_ALWAYS_KEEP, false, false);
    }

    private final int maxEntries;
    private final long[] fastKeys = new long[FAST_TABLE_SIZE];
    private final Entry[] fastVals = new Entry[FAST_TABLE_SIZE];
    private final LinkedHashMap<Long, Entry> lru;
    private long hits;
    private long misses;

    public DynamicModelTopologyCache() {
        this(DEFAULT_CAPACITY);
    }

    public DynamicModelTopologyCache(int maxEntries) {
        this.maxEntries = Math.max(16, maxEntries);
        this.lru =
                new LinkedHashMap<>(Math.min(this.maxEntries, 256), 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(
                            Map.Entry<Long, DynamicModelTopologyCache.Entry> eldest) {
                        return size() > DynamicModelTopologyCache.this.maxEntries;
                    }
                };
    }

    /**
     * Computes a deterministic 64-bit FNV-1a content hash over cell-local emitted quad geometry in
     * {@code buf} ({@code 0 B} allocation).
     */
    public static long computeContentHash(
            Stream1InputQuadBuffer buf, int cellX, int cellY, int cellZ) {
        int n = buf != null ? buf.size() : 0;
        if (n <= 0) {
            return 0L;
        }
        long h = 0xcbf29ce484222325L ^ (n * 0x9e3779b97f4a7c15L);
        for (int i = 0; i < n; i++) {
            int q0x = Math.round((buf.p0x(i) - cellX) * 16.0f);
            int q0y = Math.round((buf.p0y(i) - cellY) * 16.0f);
            int q0z = Math.round((buf.p0z(i) - cellZ) * 16.0f);
            int q1x = Math.round((buf.p1x(i) - cellX) * 16.0f);
            int q1y = Math.round((buf.p1y(i) - cellY) * 16.0f);
            int q1z = Math.round((buf.p1z(i) - cellZ) * 16.0f);
            int q3x = Math.round((buf.p3x(i) - cellX) * 16.0f);
            int q3y = Math.round((buf.p3y(i) - cellY) * 16.0f);
            int q3z = Math.round((buf.p3z(i) - cellZ) * 16.0f);
            QuadDirection hint = buf.cardinalHint(i);
            int dirCode = hint != null ? hint.dir() : 6;
            int layer = buf.renderLayer(i);
            long packed =
                    ((long) (q0x & 0x3F))
                            | ((long) (q0y & 0x3F) << 6)
                            | ((long) (q0z & 0x3F) << 12)
                            | ((long) (q1x & 0x3F) << 18)
                            | ((long) (q1y & 0x3F) << 24)
                            | ((long) (q1z & 0x3F) << 30)
                            | ((long) (q3x & 0x3F) << 36)
                            | ((long) (q3y & 0x3F) << 42)
                            | ((long) (q3z & 0x3F) << 48)
                            | ((long) ((dirCode & 7) | ((layer & 3) << 3)) << 54);
            h = (h ^ packed) * 0x100000001b3L;
        }
        return h == 0L ? 1L : h;
    }

    /**
     * Looks up or classifies the topology of dynamic/custom quads in {@code buf}. Cache hits
     * allocate {@code 0 B} via the direct-mapped fast table.
     */
    public Entry classifyOrGet(
            Stream1InputQuadBuffer buf,
            int cellX,
            int cellY,
            int cellZ,
            boolean strictGlassCandidate,
            Stream1LodConfig config) {
        int n = buf != null ? buf.size() : 0;
        if (n <= 0) {
            return Entry.DEFAULT_GENERAL;
        }
        long hash = computeContentHash(buf, cellX, cellY, cellZ);
        if (strictGlassCandidate) {
            hash ^= 0x517cc1b727220a95L;
            if (hash == 0L) {
                hash = 2L;
            }
        }
        int slot = ((int) (hash ^ (hash >>> 32))) & FAST_TABLE_MASK;
        if (fastKeys[slot] == hash) {
            Entry cached = fastVals[slot];
            if (cached != null) {
                hits++;
                return cached;
            }
        }
        synchronized (lru) {
            Long boxed = hash;
            Entry existing = lru.get(boxed);
            if (existing != null) {
                fastKeys[slot] = hash;
                fastVals[slot] = existing;
                hits++;
                return existing;
            }
            misses++;
            Entry computed = classifyUncached(buf, strictGlassCandidate, config);
            lru.put(boxed, computed);
            fastKeys[slot] = hash;
            fastVals[slot] = computed;
            return computed;
        }
    }

    public long hits() {
        return hits;
    }

    public long misses() {
        return misses;
    }

    public int size() {
        synchronized (lru) {
            return lru.size();
        }
    }

    public void clear() {
        synchronized (lru) {
            lru.clear();
            for (int i = 0; i < FAST_TABLE_SIZE; i++) {
                fastKeys[i] = 0L;
                fastVals[i] = null;
            }
        }
    }

    private static Entry classifyUncached(
            Stream1InputQuadBuffer buf, boolean strictGlassCandidate, Stream1LodConfig config) {
        int n = buf.size();
        int cardinalCount = 0;
        int diagonalCount = 0;
        int translucentCount = 0;
        int cutoutCount = 0;
        float maxSpan = 0.0f;

        for (int i = 0; i < n; i++) {
            int layer = buf.renderLayer(i);
            if (layer == GeneralQuadLayout.LAYER_TRANSLUCENT) {
                translucentCount++;
            } else if (layer == GeneralQuadLayout.LAYER_CUTOUT) {
                cutoutCount++;
            }
            float euX = buf.p1x(i) - buf.p0x(i);
            float euY = buf.p1y(i) - buf.p0y(i);
            float euZ = buf.p1z(i) - buf.p0z(i);
            float evX = buf.p3x(i) - buf.p0x(i);
            float evY = buf.p3y(i) - buf.p0y(i);
            float evZ = buf.p3z(i) - buf.p0z(i);
            float lenU = (float) Math.sqrt(euX * euX + euY * euY + euZ * euZ);
            float lenV = (float) Math.sqrt(evX * evX + evY * evY + evZ * evZ);
            maxSpan = Math.max(maxSpan, Math.max(lenU, lenV));

            if (buf.cardinalHint(i) != null) {
                cardinalCount++;
            } else {
                float nx = euY * evZ - euZ * evY;
                float nz = euX * evY - euY * evX;
                if (Math.abs(nx) > 0.1f && Math.abs(nz) > 0.1f) {
                    diagonalCount++;
                }
            }
        }

        boolean hasSolidAlphaTranslucent = translucentCount > 0 && translucentCount == n;
        if (strictGlassCandidate && translucentCount == n && cardinalCount == n && n <= 6) {
            return new Entry(
                    ModelPrototype.CUBE_GLASS, BskSurvivalCodec.KEY_ALWAYS_KEEP, true, false);
        }
        if (cutoutCount == n && diagonalCount >= 2 && (n <= 4 || (diagonalCount == n && n <= 8))) {
            int key = Stream1BskRules.computeCrossPlaneSurvivalKey(0, maxSpan >= 0.75f, config);
            return new Entry(ModelPrototype.CROSS, key, false, true);
        }
        if (cutoutCount == n && diagonalCount == 0 && (n == 4 || n == 8) && cardinalCount == 0) {
            int key = Stream1BskRules.computeCropPlaneSurvivalKey(0, config);
            return new Entry(ModelPrototype.CROP_GRID, key, false, false);
        }
        if (cutoutCount == n && n <= 2 && maxSpan >= 0.85f) {
            return new Entry(
                    ModelPrototype.FLAT_SHEET,
                    BskSurvivalCodec.encodeMeters(
                            config != null
                                    ? config.vineChainMeters()
                                    : Stream1LodConfig.DEFAULTS.vineChainMeters()),
                    false,
                    false);
        }
        return new Entry(
                ModelPrototype.UNKNOWN,
                BskSurvivalCodec.KEY_ALWAYS_KEEP,
                hasSolidAlphaTranslucent,
                diagonalCount > 0);
    }
}
