package dev.voxelc.schema.layout;

/** Canonical 6-direction voxel face basis matching Spec Section 2.2. */
public enum QuadDirection {
    /** {@code dir = 0}: +X normal, MC EAST, blit stSign (-1, -1). */
    EAST(0, 1, 0, 0, 1, 0, 0, 0, 0, 1, 0, 1, 0, -1, -1),
    /** {@code dir = 1}: -X normal, MC WEST, blit stSign (+1, -1). */
    WEST(1, -1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 1, 0, 1, -1),
    /** {@code dir = 2}: +Y normal, MC UP, blit stSign (+1, +1). */
    UP(2, 0, 1, 0, 0, 1, 0, 1, 0, 0, 0, 0, 1, 1, 1),
    /** {@code dir = 3}: -Y normal, MC DOWN, blit stSign (+1, -1). */
    DOWN(3, 0, -1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 1, -1),
    /** {@code dir = 4}: +Z normal, MC SOUTH, blit stSign (+1, -1). */
    SOUTH(4, 0, 0, 1, 0, 0, 1, 1, 0, 0, 0, 1, 0, 1, -1),
    /** {@code dir = 5}: -Z normal, MC NORTH, blit stSign (-1, -1). */
    NORTH(5, 0, 0, -1, 0, 0, 0, 1, 0, 0, 0, 1, 0, -1, -1);

    private static final QuadDirection[] BY_DIR = values();

    private final int dir;
    private final int normalX;
    private final int normalY;
    private final int normalZ;
    private final int planeOriginOffsetX;
    private final int planeOriginOffsetY;
    private final int planeOriginOffsetZ;
    private final int tangentUX;
    private final int tangentUY;
    private final int tangentUZ;
    private final int tangentVX;
    private final int tangentVY;
    private final int tangentVZ;
    private final int blitStSignX;
    private final int blitStSignY;

    QuadDirection(
            int dir,
            int normalX,
            int normalY,
            int normalZ,
            int planeOriginOffsetX,
            int planeOriginOffsetY,
            int planeOriginOffsetZ,
            int tangentUX,
            int tangentUY,
            int tangentUZ,
            int tangentVX,
            int tangentVY,
            int tangentVZ,
            int blitStSignX,
            int blitStSignY) {
        this.dir = dir;
        this.normalX = normalX;
        this.normalY = normalY;
        this.normalZ = normalZ;
        this.planeOriginOffsetX = planeOriginOffsetX;
        this.planeOriginOffsetY = planeOriginOffsetY;
        this.planeOriginOffsetZ = planeOriginOffsetZ;
        this.tangentUX = tangentUX;
        this.tangentUY = tangentUY;
        this.tangentUZ = tangentUZ;
        this.tangentVX = tangentVX;
        this.tangentVY = tangentVY;
        this.tangentVZ = tangentVZ;
        this.blitStSignX = blitStSignX;
        this.blitStSignY = blitStSignY;
    }

    /**
     * Resolves a canonical direction from its 3-bit integer code ({@code 0..5}).
     *
     * @param dir direction code in {@code [0, 5]}
     * @return matching {@link QuadDirection}
     */
    public static QuadDirection fromDir(int dir) {
        LayoutBuffers.requireRange("dir", dir, 0, BY_DIR.length - 1);
        return BY_DIR[dir];
    }

    /**
     * @return canonical direction index {@code 0..5}.
     */
    public int dir() {
        return dir;
    }

    /**
     * @return face normal X component ({@code -1, 0, +1}).
     */
    public int normalX() {
        return normalX;
    }

    /**
     * @return face normal Y component ({@code -1, 0, +1}).
     */
    public int normalY() {
        return normalY;
    }

    /**
     * @return face normal Z component ({@code -1, 0, +1}).
     */
    public int normalZ() {
        return normalZ;
    }

    /**
     * @return plane origin offset X ({@code 0} or {@code 1}).
     */
    public int planeOriginOffsetX() {
        return planeOriginOffsetX;
    }

    /**
     * @return plane origin offset Y ({@code 0} or {@code 1}).
     */
    public int planeOriginOffsetY() {
        return planeOriginOffsetY;
    }

    /**
     * @return plane origin offset Z ({@code 0} or {@code 1}).
     */
    public int planeOriginOffsetZ() {
        return planeOriginOffsetZ;
    }

    /**
     * @return tangent {@code tU} X component.
     */
    public int tangentUX() {
        return tangentUX;
    }

    /**
     * @return tangent {@code tU} Y component.
     */
    public int tangentUY() {
        return tangentUY;
    }

    /**
     * @return tangent {@code tU} Z component.
     */
    public int tangentUZ() {
        return tangentUZ;
    }

    /**
     * @return tangent {@code tV} X component.
     */
    public int tangentVX() {
        return tangentVX;
    }

    /**
     * @return tangent {@code tV} Y component.
     */
    public int tangentVY() {
        return tangentVY;
    }

    /**
     * @return tangent {@code tV} Z component.
     */
    public int tangentVZ() {
        return tangentVZ;
    }

    /**
     * @return blit {@code s} derivative sign ({@code -1} or {@code +1}).
     */
    public int blitStSignX() {
        return blitStSignX;
    }

    /**
     * @return blit {@code t} derivative sign ({@code -1} or {@code +1}).
     */
    public int blitStSignY() {
        return blitStSignY;
    }

    /**
     * Maps fractional quad coordinate {@code uTile} in {@code [0, 1]} to sprite-local {@code s}.
     *
     * @param uTile fractional U coordinate
     * @return mapped {@code s} coordinate
     */
    public float mapBlitS(float uTile) {
        return blitStSignX < 0 ? 1.0f - uTile : uTile;
    }

    /**
     * Maps fractional quad coordinate {@code vTile} in {@code [0, 1]} to sprite-local {@code t}.
     *
     * @param vTile fractional V coordinate
     * @return mapped {@code t} coordinate
     */
    public float mapBlitT(float vTile) {
        return blitStSignY < 0 ? 1.0f - vTile : vTile;
    }
}
