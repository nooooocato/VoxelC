package dev.voxelc.schema.meshing;

import java.util.Arrays;

/**
 * Unified zero-allocation 2D greedy merging kernel and open-addressing plane bucket table shared
 * across Stream-0 {@code LOD 0} ({@link GreedyMesher}), Macro {@code LOD 1..4}
 * ({@code MacroSectionMesher}), Stream-1 Axial, and Flat Fluid merging ({@code FR-2}).
 */
public final class PlanarGreedyMergeKernel {

    /** Consumer receiving merged rectangles from a {@code long[]} key grid. */
    @FunctionalInterface
    public interface LongRectConsumer {
        void accept(int u, int v, int width, int height, long key);
    }

    /** Equivalence predicate for indexed {@code int[]} plane cells ({@code seedIdx, candidateIdx >= 0}). */
    @FunctionalInterface
    public interface IntCellEquivalence {
        boolean sameCell(int seedIdx, int candidateIdx);
    }

    /** Consumer receiving merged rectangles from an indexed {@code int[]} plane grid. */
    @FunctionalInterface
    public interface IntRectConsumer {
        void accept(int seedIdx, int u, int v, int width, int height);
    }

    /**
     * Reusable L1d open-addressing {@code int}-key to {@code int[256]} plane-grid table,
     * eliminating {@code HashMap}, boxed bucket keys, and {@code GridCell[][]} allocations.
     */
    public static final class PlaneBucketTable {
        public static final int GRID_DIM = 16;
        public static final int GRID_SIZE = GRID_DIM * GRID_DIM;

        private int[] passthrough = new int[256];
        private int passthroughCount;
        private int[] planeKeys = new int[64];
        private int[][] planeGrids = new int[64][];
        private int[] planeCounts = new int[64];
        private int[] htKeys = new int[128];
        private int[] htVals = new int[128];
        private int htMask = 127;
        private int planeCount;

        public PlaneBucketTable() {
            Arrays.fill(htVals, -1);
        }

        /** Resets active planes and passthrough count in O(active buckets) with zero heap allocations. */
        public void reset() {
            passthroughCount = 0;
            if (planeCount > 0) {
                Arrays.fill(htVals, -1);
                planeCount = 0;
            }
        }

        public void addPassthrough(int quadIndex) {
            if (passthroughCount >= passthrough.length) {
                passthrough = Arrays.copyOf(passthrough, passthrough.length * 2);
            }
            passthrough[passthroughCount++] = quadIndex;
        }

        public int passthroughCount() {
            return passthroughCount;
        }

        public int passthroughAt(int index) {
            return passthrough[index];
        }

        public int planeCount() {
            return planeCount;
        }

        public int planeKeyAt(int planeIdx) {
            return planeKeys[planeIdx];
        }

        public int[] planeGridAt(int planeIdx) {
            return planeGrids[planeIdx];
        }

        public int planeCellCountAt(int planeIdx) {
            return planeCounts[planeIdx];
        }

        /** Looks up or initializes the {@code 16×16} {@code int[256]} grid for {@code packedKey}. */
        public int getOrCreatePlane(int packedKey) {
            if ((planeCount + 1) * 10 >= htKeys.length * 7) {
                rehash(htKeys.length * 2);
            }
            int idx = mix(packedKey) & htMask;
            while (htVals[idx] >= 0) {
                if (htKeys[idx] == packedKey) {
                    return htVals[idx];
                }
                idx = (idx + 1) & htMask;
            }
            int pIdx = planeCount++;
            if (pIdx >= planeKeys.length) {
                int newLen = planeKeys.length * 2;
                planeKeys = Arrays.copyOf(planeKeys, newLen);
                planeGrids = Arrays.copyOf(planeGrids, newLen);
                planeCounts = Arrays.copyOf(planeCounts, newLen);
            }
            planeKeys[pIdx] = packedKey;
            planeCounts[pIdx] = 0;
            int[] grid = planeGrids[pIdx];
            if (grid == null) {
                grid = new int[GRID_SIZE];
                planeGrids[pIdx] = grid;
            }
            Arrays.fill(grid, -1);
            htKeys[idx] = packedKey;
            htVals[idx] = pIdx;
            return pIdx;
        }

        public int incrementPlaneCount(int planeIdx) {
            return ++planeCounts[planeIdx];
        }

        private void rehash(int newCap) {
            htKeys = new int[newCap];
            htVals = new int[newCap];
            Arrays.fill(htVals, -1);
            htMask = newCap - 1;
            for (int i = 0; i < planeCount; i++) {
                int k = planeKeys[i];
                int idx = mix(k) & htMask;
                while (htVals[idx] >= 0) {
                    idx = (idx + 1) & htMask;
                }
                htKeys[idx] = k;
                htVals[idx] = i;
            }
        }

        private static int mix(int k) {
            int h = k * 0x9E3779B9;
            return h ^ (h >>> 16);
        }
    }

    private PlanarGreedyMergeKernel() {
    }

    /**
     * Greedily merges a {@code dim × dim} {@code long[]} key grid in-place (clearing consumed cells to
     * {@code 0L}). When {@code noVerticalMergeMask != 0L} and {@code (key & noVerticalMergeMask) != 0L},
     * enforces strict {@code h = 1} horizontal-only merging (preventing diagonal stair-step distortion
     * on {@code drop4 > 0} side faces).
     */
    public static void mergeLongGrid(
            long[] gridKeys,
            int dim,
            long noVerticalMergeMask,
            LongRectConsumer out) {
        for (int v = 0; v < dim; v++) {
            int rowBase = v * dim;
            for (int u = 0; u < dim; u++) {
                long key = gridKeys[rowBase + u];
                if (key == 0L) {
                    continue;
                }
                int w = 1;
                while (u + w < dim && gridKeys[rowBase + u + w] == key) {
                    w++;
                }
                int h = 1;
                if (noVerticalMergeMask == 0L || (key & noVerticalMergeMask) == 0L) {
                    outer:
                    while (v + h < dim) {
                        int hRow = (v + h) * dim + u;
                        for (int du = 0; du < w; du++) {
                            if (gridKeys[hRow + du] != key) {
                                break outer;
                            }
                        }
                        h++;
                    }
                }
                for (int dv = 0; dv < h; dv++) {
                    int clearRow = (v + dv) * dim + u;
                    for (int du = 0; du < w; du++) {
                        gridKeys[clearRow + du] = 0L;
                    }
                }
                out.accept(u, v, w, h, key);
            }
        }
    }

    /**
     * Greedily merges an indexed {@code dim × dim} {@code int[]} plane grid in-place (empty slots {@code < 0}),
     * matching cells with {@code eq} and clearing merged slots to {@code -1}.
     */
    public static void mergeIntGrid(
            int[] grid,
            int dim,
            int stride,
            IntCellEquivalence eq,
            IntRectConsumer out) {
        for (int v = 0; v < dim; v++) {
            int rowBase = v * stride;
            for (int u = 0; u < dim; u++) {
                int seedIdx = grid[rowBase + u];
                if (seedIdx < 0) {
                    continue;
                }
                int w = 1;
                while (u + w < dim) {
                    int cand = grid[rowBase + u + w];
                    if (cand < 0 || !eq.sameCell(seedIdx, cand)) {
                        break;
                    }
                    w++;
                }
                int h = 1;
                outer:
                while (v + h < dim) {
                    int hRow = (v + h) * stride + u;
                    for (int du = 0; du < w; du++) {
                        int cand = grid[hRow + du];
                        if (cand < 0 || !eq.sameCell(seedIdx, cand)) {
                            break outer;
                        }
                    }
                    h++;
                }
                for (int dv = 0; dv < h; dv++) {
                    int clearRow = (v + dv) * stride + u;
                    for (int du = 0; du < w; du++) {
                        grid[clearRow + du] = -1;
                    }
                }
                out.accept(seedIdx, u, v, w, h);
            }
        }
    }
}
