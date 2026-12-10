package dev.voxelc.core.streaming;

import dev.voxelc.core.layout.PackedNodeKey;

/**
 * Typed 55-bit octree/clipmap node coordinate key:
 * {@code [54:52] nodeShift (0..4) | [51:30] signed nx (22b) | [29:8] signed nz (22b) | [7:0] signed ny (8b)}.
 *
 * <p>At {@code nodeShift = 0} (16 m sections), 22-bit signed {@code nx/nz} cover
 * {@code [-33,554,432 .. +33,554,416]} m (exceeding Minecraft's {@code ±30,000,000} m world border),
 * and 8-bit signed {@code ny} covers {@code [-2048 .. +2032]} m. Strictly distinct from
 * Minecraft's {@code SectionPos.asLong()} ({@code 22+22+20}).
 */
public final class NodeKey {

    /** Maximum supported octree shift ({@code 16 << 4 = 256 m} super-node). */
    public static final int MAX_NODE_SHIFT = PackedNodeKey.MAX_NODE_SHIFT;
    /** Minimum signed horizontal node coordinate ({@code -2^21}). */
    public static final int MIN_NXZ = PackedNodeKey.MIN_NXZ;
    /** Maximum signed horizontal node coordinate ({@code 2^21 - 1}). */
    public static final int MAX_NXZ = PackedNodeKey.MAX_NXZ;
    /** Minimum signed vertical node coordinate ({@code -128}). */
    public static final int MIN_NY = PackedNodeKey.MIN_NY;
    /** Maximum signed vertical node coordinate ({@code 127}). */
    public static final int MAX_NY = PackedNodeKey.MAX_NY;

    private NodeKey() {
    }

    /** Packs {@code (nodeShift, nx, nz, ny)} into a 55-bit key with bounds validation. */
    public static long pack(int nodeShift, int nx, int nz, int ny) {
        return PackedNodeKey.pack(nodeShift, nx, nz, ny);
    }

    /** Packs a {@code LOD 0} ({@code nodeShift = 0}) section coordinate key. */
    public static long packLod0(int sx, int sy, int sz) {
        return PackedNodeKey.packLod0(sx, sy, sz);
    }

    /** Converts a {@code LOD 0} section coordinate {@code (sx, sy, sz)} to {@code nodeShift}. */
    public static long fromSection(int nodeShift, int sx, int sy, int sz) {
        return PackedNodeKey.fromSection(nodeShift, sx, sy, sz);
    }

    /** Converts a world block coordinate {@code (bx, by, bz)} to {@code nodeShift}. */
    public static long fromBlock(int nodeShift, int bx, int by, int bz) {
        return PackedNodeKey.fromBlock(nodeShift, bx, by, bz);
    }

    /** Extracts {@code nodeShift ∈ [0..4]}. */
    public static int nodeShift(long key) {
        return PackedNodeKey.nodeShift(key);
    }

    /** Extracts sign-extended 22-bit {@code nx}. */
    public static int nx(long key) {
        return PackedNodeKey.nx(key);
    }

    /** Extracts sign-extended 22-bit {@code nz}. */
    public static int nz(long key) {
        return PackedNodeKey.nz(key);
    }

    /** Extracts sign-extended 8-bit {@code ny}. */
    public static int ny(long key) {
        return PackedNodeKey.ny(key);
    }

    /** Returns the origin section X coordinate ({@code nx << nodeShift}). */
    public static int originSectionX(long key) {
        return PackedNodeKey.originSectionX(key);
    }

    /** Returns the origin section Y coordinate ({@code ny << nodeShift}). */
    public static int originSectionY(long key) {
        return PackedNodeKey.originSectionY(key);
    }

    /** Returns the origin section Z coordinate ({@code nz << nodeShift}). */
    public static int originSectionZ(long key) {
        return PackedNodeKey.originSectionZ(key);
    }

    /** Returns node extent in 16 m sections ({@code 1 << nodeShift}). */
    public static int extentSections(long key) {
        return PackedNodeKey.extentSections(key);
    }

    /** Returns node extent in meters ({@code 16 << nodeShift}). */
    public static int extentMeters(long key) {
        return PackedNodeKey.extentMeters(key);
    }

    /** Returns the parent octree node at {@code nodeShift + 1}. */
    public static long parent(long key) {
        int shift = nodeShift(key);
        if (shift >= MAX_NODE_SHIFT) {
            throw new IllegalArgumentException("Cannot ascend above MAX_NODE_SHIFT=" + MAX_NODE_SHIFT);
        }
        return pack(shift + 1, nx(key) >> 1, nz(key) >> 1, ny(key) >> 1);
    }

    /** Returns octant child {@code oct ∈ [0..7]} ({@code x + 2*z + 4*y}) at {@code nodeShift - 1}. */
    public static long child(long key, int octant) {
        int shift = nodeShift(key);
        if (shift <= 0) {
            throw new IllegalArgumentException("Cannot descend below nodeShift=0");
        }
        if (octant < 0 || octant > 7) {
            throw new IllegalArgumentException("octant must be in [0..7], got " + octant);
        }
        return pack(shift - 1,
                (nx(key) << 1) | (octant & 1),
                (nz(key) << 1) | ((octant >>> 1) & 1),
                (ny(key) << 1) | ((octant >>> 2) & 1));
    }

    /** Returns the neighbor node shifted by {@code (dx, dy, dz)} at the same {@code nodeShift}. */
    public static long neighbor(long key, int dx, int dy, int dz) {
        return pack(nodeShift(key), nx(key) + dx, nz(key) + dz, ny(key) + dy);
    }

    /** Packs a horizontal column key ({@code ny = 0}) at {@code nodeShift}. */
    public static long columnKey(int nodeShift, int nx, int nz) {
        return pack(nodeShift, nx, nz, 0);
    }
}
