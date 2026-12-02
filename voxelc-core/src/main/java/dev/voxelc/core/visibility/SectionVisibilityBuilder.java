package dev.voxelc.core.visibility;

import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.meshing.VoxelCoords;

import java.util.Arrays;
import java.util.Objects;

/**
 * Pure {@code voxelc-core} 15-bit 6-face section visibility graph builder (FR-4.1).
 *
 * <p>Computes the symmetric {@code C(6, 2) = 15}-bit face-to-face connectivity mask from a section's
 * {@code solidOpaque[18^3]} array using a zero-allocation {@link ThreadLocal} flood-fill scratch
 * buffer (~5–15 us on complex cave sections, O(1) on empty or solid-filled sections).
 *
 * <p>Face indices follow {@link QuadDirection}:
 * {@code 0=EAST (+X), 1=WEST (-X), 2=UP (+Y), 3=DOWN (-Y), 4=SOUTH (+Z), 5=NORTH (-Z)}.
 */
public final class SectionVisibilityBuilder {

    /** All 15 unordered face pairs mutually visible. */
    public static final short ALL_VISIBLE = 0x7FFF;

    /** No face pair mutually visible (fully occluded section). */
    public static final short NONE_VISIBLE = 0;

    private static final int FACE_COUNT = 6;
    private static final int SIZE = VoxelCoords.SECTION_SIZE;
    private static final int CORE_VOLUME = VoxelCoords.CORE_VOLUME;
    /** Minimum solid-block vertex cut required to separate any two faces of a 16x16x16 cube. */
    private static final int MIN_CUT_SOLID_VOXELS = SIZE * SIZE;

    private static final int[][] PAIR_BIT = buildPairBitTable();
    private static final int[] BOUNDARY_INDICES = buildBoundaryIndices();

    private static final class FloodScratch {
        final int[] visitedStamp = new int[CORE_VOLUME];
        final int[] queue = new int[CORE_VOLUME];
        int stamp;

        int nextStamp() {
            int next = ++stamp;
            if (next == 0) {
                Arrays.fill(visitedStamp, 0);
                stamp = 1;
                next = 1;
            }
            return next;
        }
    }

    private static final ThreadLocal<FloodScratch> SCRATCH = ThreadLocal.withInitial(FloodScratch::new);

    private SectionVisibilityBuilder() {
    }

    private static int[][] buildPairBitTable() {
        int[][] table = new int[FACE_COUNT][FACE_COUNT];
        int bit = 0;
        for (int a = 0; a < FACE_COUNT; a++) {
            for (int b = a + 1; b < FACE_COUNT; b++) {
                int mask = 1 << bit++;
                table[a][b] = mask;
                table[b][a] = mask;
            }
        }
        return table;
    }

    private static int[] buildBoundaryIndices() {
        int[] buf = new int[CORE_VOLUME];
        int n = 0;
        for (int y = 0; y < SIZE; y++) {
            for (int z = 0; z < SIZE; z++) {
                for (int x = 0; x < SIZE; x++) {
                    if (x == 0 || x == 15 || y == 0 || y == 15 || z == 0 || z == 15) {
                        buf[n++] = (y << 8) | (z << 4) | x;
                    }
                }
            }
        }
        return Arrays.copyOf(buf, n);
    }

    /**
     * Returns the canonical opposite face index ({@code 0<->1, 2<->3, 4<->5}).
     *
     * @param face direction index in {@code [0, 5]}
     * @return opposite direction index
     */
    public static int oppositeFace(int face) {
        return face ^ 1;
    }

    /**
     * Returns whether a ray entering through {@code fromFace} can exit through {@code toFace}
     * according to the 15-bit symmetric {@code visibilityMask}.
     *
     * @param visibilityMask 15-bit section visibility mask
     * @param fromFace       entry face index in {@code [0, 5]}
     * @param toFace         exit face index in {@code [0, 5]}
     * @return {@code true} if {@code fromFace == toFace} or the pair bit is set
     */
    public static boolean canSeeThrough(short visibilityMask, int fromFace, int toFace) {
        if (fromFace == toFace) {
            return true;
        }
        return (visibilityMask & PAIR_BIT[fromFace][toFace]) != 0;
    }

    /**
     * Computes the 15-bit 6-face visibility mask from a padded {@code 18^3} {@code solidOpaque} array.
     *
     * @param solidOpaque18x18x18 padded solid-opaque voxel flags ({@code length >= 5,832})
     * @return 15-bit symmetric visibility mask
     */
    public static short build(boolean[] solidOpaque18x18x18) {
        Objects.requireNonNull(solidOpaque18x18x18, "solidOpaque18x18x18");
        int solidCount = 0;
        for (int y = 0; y < SIZE; y++) {
            int py = (y + 1) * VoxelCoords.PADDED_SIZE;
            for (int z = 0; z < SIZE; z++) {
                int row = (py + (z + 1)) * VoxelCoords.PADDED_SIZE + 1;
                for (int x = 0; x < SIZE; x++) {
                    if (solidOpaque18x18x18[row + x]) {
                        solidCount++;
                    }
                }
            }
        }
        return build(solidOpaque18x18x18, solidCount);
    }

    /**
     * Computes the 15-bit 6-face visibility mask from {@code solidOpaque18x18x18} using a pre-counted
     * {@code solidVoxelCount} to enable O(1) fast paths for empty/sparse and completely solid sections.
     *
     * @param solidOpaque18x18x18 padded solid-opaque voxel flags ({@code length >= 5,832})
     * @param solidVoxelCount     number of solid opaque voxels in the {@code 16^3} core
     * @return 15-bit symmetric visibility mask
     */
    public static short build(boolean[] solidOpaque18x18x18, int solidVoxelCount) {
        Objects.requireNonNull(solidOpaque18x18x18, "solidOpaque18x18x18");
        if (solidOpaque18x18x18.length < VoxelCoords.PADDED_VOLUME) {
            throw new IllegalArgumentException(
                    "solidOpaque length must be >= " + VoxelCoords.PADDED_VOLUME + ", got " + solidOpaque18x18x18.length);
        }
        if (solidVoxelCount < MIN_CUT_SOLID_VOXELS) {
            return ALL_VISIBLE;
        }
        if (solidVoxelCount >= CORE_VOLUME) {
            return NONE_VISIBLE;
        }

        FloodScratch scratch = SCRATCH.get();
        int stamp = scratch.nextStamp();
        int[] visited = scratch.visitedStamp;
        int[] queue = scratch.queue;

        // Pre-mark all solid core voxels with the current stamp in one cache-friendly linear pass.
        for (int y = 0; y < SIZE; y++) {
            int py = (y + 1) * VoxelCoords.PADDED_SIZE;
            int coreY = y << 8;
            for (int z = 0; z < SIZE; z++) {
                int row = (py + (z + 1)) * VoxelCoords.PADDED_SIZE + 1;
                int coreYZ = coreY | (z << 4);
                for (int x = 0; x < SIZE; x++) {
                    if (solidOpaque18x18x18[row + x]) {
                        visited[coreYZ | x] = stamp;
                    }
                }
            }
        }

        int resultMask = 0;
        for (int seed : BOUNDARY_INDICES) {
            if (visited[seed] == stamp) {
                continue;
            }
            int touchedFaces = floodComponent(seed, stamp, visited, queue);
            resultMask |= faceMaskToPairMask(touchedFaces);
            if (resultMask == ALL_VISIBLE) {
                return ALL_VISIBLE;
            }
        }
        return (short) resultMask;
    }

    private static int floodComponent(int seed, int stamp, int[] visited, int[] queue) {
        int head = 0;
        int tail = 0;
        visited[seed] = stamp;
        queue[tail++] = seed;
        int touchedFaces = 0;

        while (head < tail) {
            int idx = queue[head++];
            int x = idx & 15;
            int z = (idx >>> 4) & 15;
            int y = (idx >>> 8) & 15;

            if (x == 15) {
                touchedFaces |= (1 << 0); // EAST
            } else if (visited[idx + 1] != stamp) {
                visited[idx + 1] = stamp;
                queue[tail++] = idx + 1;
            }
            if (x == 0) {
                touchedFaces |= (1 << 1); // WEST
            } else if (visited[idx - 1] != stamp) {
                visited[idx - 1] = stamp;
                queue[tail++] = idx - 1;
            }

            if (y == 15) {
                touchedFaces |= (1 << 2); // UP
            } else if (visited[idx + 256] != stamp) {
                visited[idx + 256] = stamp;
                queue[tail++] = idx + 256;
            }
            if (y == 0) {
                touchedFaces |= (1 << 3); // DOWN
            } else if (visited[idx - 256] != stamp) {
                visited[idx - 256] = stamp;
                queue[tail++] = idx - 256;
            }

            if (z == 15) {
                touchedFaces |= (1 << 4); // SOUTH
            } else if (visited[idx + 16] != stamp) {
                visited[idx + 16] = stamp;
                queue[tail++] = idx + 16;
            }
            if (z == 0) {
                touchedFaces |= (1 << 5); // NORTH
            } else if (visited[idx - 16] != stamp) {
                visited[idx - 16] = stamp;
                queue[tail++] = idx - 16;
            }
        }
        return touchedFaces;
    }

    private static int faceMaskToPairMask(int touchedFaces) {
        if (Integer.bitCount(touchedFaces) < 2) {
            return 0;
        }
        int pairMask = 0;
        for (int a = 0; a < FACE_COUNT; a++) {
            if ((touchedFaces & (1 << a)) == 0) {
                continue;
            }
            for (int b = a + 1; b < FACE_COUNT; b++) {
                if ((touchedFaces & (1 << b)) != 0) {
                    pairMask |= PAIR_BIT[a][b];
                }
            }
        }
        return pairMask;
    }
}
