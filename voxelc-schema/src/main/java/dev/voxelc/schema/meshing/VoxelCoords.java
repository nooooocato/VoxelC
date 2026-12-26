package dev.voxelc.schema.meshing;

/**
 * Authoritative section-local ({@code 16^3}) and padded skirt ({@code 18^3}, {@code [-1..16]^3})
 * voxel indexing helpers matching Spec Sections 2.8 and 6.2.
 */
public final class VoxelCoords {

    /** Core section dimension along each axis (16). */
    public static final int SECTION_SIZE = 16;

    /** Padded section dimension including 1-block skirt on each side (18). */
    public static final int PADDED_SIZE = 18;

    /** Core section voxel count ({@code 16^3 = 4,096}). */
    public static final int CORE_VOLUME = SECTION_SIZE * SECTION_SIZE * SECTION_SIZE;

    /** Padded section voxel count ({@code 18^3 = 5,832}). */
    public static final int PADDED_VOLUME = PADDED_SIZE * PADDED_SIZE * PADDED_SIZE;

    /** Number of {@code uint64} words in one section {@code OccupancyBitmap} (64). */
    public static final int OCCUPANCY_WORDS = 64;

    private VoxelCoords() {}

    /**
     * Computes core Y-Z-X bit index {@code (y << 8) | (z << 4) | x} for {@code x, y, z in [0, 15]}.
     *
     * @param x local X in {@code [0, 15]}
     * @param y local Y in {@code [0, 15]}
     * @param z local Z in {@code [0, 15]}
     * @return linear index in {@code [0, 4_095]}
     */
    public static int coreIndex(int x, int y, int z) {
        if ((x | y | z) < 0 || x >= SECTION_SIZE || y >= SECTION_SIZE || z >= SECTION_SIZE) {
            throw new IllegalArgumentException(
                    "Core coords out of [0,15]: (" + x + "," + y + "," + z + ")");
        }
        return (y << 8) | (z << 4) | x;
    }

    /**
     * Computes padded 18x18x18 index {@code ((y + 1) * 18 + (z + 1)) * 18 + (x + 1)} for {@code
     * [-1, 16]}.
     *
     * @param x padded X in {@code [-1, 16]}
     * @param y padded Y in {@code [-1, 16]}
     * @param z padded Z in {@code [-1, 16]}
     * @return linear index in {@code [0, 5_831]}
     */
    public static int paddedIndex(int x, int y, int z) {
        int px = x + 1;
        int py = y + 1;
        int pz = z + 1;
        if ((px | py | pz) < 0 || px >= PADDED_SIZE || py >= PADDED_SIZE || pz >= PADDED_SIZE) {
            throw new IllegalArgumentException(
                    "Padded coords out of [-1,16]: (" + x + "," + y + "," + z + ")");
        }
        return (py * PADDED_SIZE + pz) * PADDED_SIZE + px;
    }

    /**
     * @return {@code uint64} word index ({@code 0..63}) in {@code OccupancyBitmap}.
     */
    public static int occupancyWord(int x, int y, int z) {
        return coreIndex(x, y, z) >>> 6;
    }

    /**
     * @return bit mask within {@code OccupancyBitmap[occupancyWord(x, y, z)]}.
     */
    public static long occupancyBitMask(int x, int y, int z) {
        return 1L << (coreIndex(x, y, z) & 63);
    }
}
