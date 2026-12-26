package dev.voxelc.schema.layout;

/**
 * Pure zero-allocation {@code 2×2×2} and {@code 4×4×4} 64-tree super-node {@code nodeFullOpaque8}
 * folding, buried-solid / empty-air collapse, watertight boundary exposure, and Restricted Octree
 * {@code 2:1} shift-balance helpers (Track {@code U3} {@code FR-1}).
 *
 * <p>Lives in {@code dev.voxelc.core.layout} alongside {@link PackedNodeKey} so meshing, streaming,
 * and LOD packages share one cycle-free super-node opacity contract.
 */
public final class SuperNodeCollapse {

    /**
     * Bitmasks over octant index {@code oct = (oy << 2) | (oz << 1) | ox} selecting the 4 octants
     * on the abutting face of a cardinal neighbor in canonical {@code QuadDirection} order ({@code
     * 0=+X, 1=-X, 2=+Y, 3=-Y, 4=+Z, 5=-Z}).
     */
    private static final int[] OPPOSITE_FACE_OCTANT_MASK = {
        0x55, // +X neighbor's -X face (ox == 0): octants {0, 2, 4, 6}
        0xAA, // -X neighbor's +X face (ox == 1): octants {1, 3, 5, 7}
        0x0F, // +Y neighbor's -Y face (oy == 0): octants {0, 1, 2, 3}
        0xF0, // -Y neighbor's +Y face (oy == 1): octants {4, 5, 6, 7}
        0x33, // +Z neighbor's -Z face (oz == 0): octants {0, 1, 4, 5}
        0xCC // -Z neighbor's +Z face (oz == 1): octants {2, 3, 6, 7}
    };

    /** Collapse classification of a super-node after {@code 2×2×2} or {@code 4×4×4} rollup. */
    public enum CollapseKind {
        /** All children are empty air: collapses to {@code 0} GPU slots and {@code 0 B} disk. */
        EMPTY_AIR,
        /**
         * All children are {@code 0xFF} full-opaque AND all 6 abutting neighbor faces are fully
         * opaque: {@code 0} GPU slots &amp; {@code 0 B} disk while retaining {@code nodeFullOpaque8
         * = 0xFF}.
         */
        BURIED_SOLID,
        /**
         * Contains visible interior or exposed boundary surfaces: must emit watertight closed hull.
         */
        EXPOSED_SURFACE
    }

    private SuperNodeCollapse() {}

    /**
     * Folds 8 child {@code nodeFullOpaque8} masks ({@code oct = (oy << 2) | (oz << 1) | ox}) into
     * one parent {@code nodeFullOpaque8} byte: bit {@code q = 1} iff child {@code q} is {@code
     * 0xFF}.
     */
    public static byte fold2x2x2OpaqueMask(byte[] childNodeFullOpaque8) {
        if (childNodeFullOpaque8 == null || childNodeFullOpaque8.length < 8) {
            throw new IllegalArgumentException("Expected 8 child nodeFullOpaque8 masks");
        }
        int mask = 0;
        for (int q = 0; q < 8; q++) {
            if ((childNodeFullOpaque8[q] & 0xFF) == 0xFF) {
                mask |= (1 << q);
            }
        }
        return (byte) mask;
    }

    /**
     * Folds a {@code 4×4×4} ({@code 64}-brick or {@code 64}-child, e.g. {@code 16 m -> 64 m} or
     * {@code 64 m -> 256 m}) full-opaque occupancy bitmap into one {@code nodeFullOpaque8} byte in
     * 8 constant masks (branch-light, unrolled, zero array loads).
     */
    public static byte fold4x4x4OpaqueMask(long fullOpaqueChildren64) {
        int mask = 0;
        if ((fullOpaqueChildren64 & 0x0000_0000_0033_0033L) == 0x0000_0000_0033_0033L) mask |= 1;
        if ((fullOpaqueChildren64 & 0x0000_0000_00CC_00CCL) == 0x0000_0000_00CC_00CCL) mask |= 2;
        if ((fullOpaqueChildren64 & 0x0000_0000_3300_3300L) == 0x0000_0000_3300_3300L) mask |= 4;
        if ((fullOpaqueChildren64 & 0x0000_0000_CC00_CC00L) == 0x0000_0000_CC00_CC00L) mask |= 8;
        if ((fullOpaqueChildren64 & 0x0033_0033_0000_0000L) == 0x0033_0033_0000_0000L) mask |= 16;
        if ((fullOpaqueChildren64 & 0x00CC_00CC_0000_0000L) == 0x00CC_00CC_0000_0000L) mask |= 32;
        if ((fullOpaqueChildren64 & 0x3300_3300_0000_0000L) == 0x3300_3300_0000_0000L) mask |= 64;
        if ((fullOpaqueChildren64 & 0xCC00_CC00_0000_0000L) == 0xCC00_CC00_0000_0000L) mask |= 128;
        return (byte) mask;
    }

    /**
     * Returns the 4-bit octant mask on a neighbor's abutting face for canonical {@code dir ∈
     * [0..5]}.
     */
    public static int oppositeFaceOctantMask(int dir) {
        if (dir < 0 || dir >= 6) {
            throw new IllegalArgumentException("dir must be in [0..5], got " + dir);
        }
        return OPPOSITE_FACE_OCTANT_MASK[dir];
    }

    /**
     * Returns {@code true} iff cardinal neighbor {@code dir} has all 4 abutting octants marked
     * {@code 100%} opaque in {@code neighborNodeFullOpaque8}.
     */
    public static boolean isFaceFullyOccludedByNeighbor(int dir, byte neighborNodeFullOpaque8) {
        int required = oppositeFaceOctantMask(dir);
        return (neighborNodeFullOpaque8 & required) == required;
    }

    /**
     * Computes a 6-bit mask (bit {@code d = 1} means boundary face {@code d} is exposed and MUST
     * remain watertight because neighbor {@code d} is missing or not fully opaque on the shared
     * face).
     */
    public static int computeExposedBoundaryFaceMask6(byte[] neighborNodeFullOpaque8) {
        int exposed = 0x3F;
        if (neighborNodeFullOpaque8 == null) {
            return exposed;
        }
        int len = Math.min(6, neighborNodeFullOpaque8.length);
        for (int d = 0; d < len; d++) {
            if (isFaceFullyOccludedByNeighbor(d, neighborNodeFullOpaque8[d])) {
                exposed &= ~(1 << d);
            }
        }
        return exposed;
    }

    /**
     * Classifies a {@code 4×4×4} ({@code 64}-child) super-node for empty-sky or buried-solid
     * collapse ({@code 0} GPU slots, {@code 0 B} disk) while preserving watertightness on any
     * exposed boundary face.
     */
    public static CollapseKind classify4x4x4Collapse(
            long nonEmptyChildren64, long fullOpaqueChildren64, byte[] neighborNodeFullOpaque8) {
        if (nonEmptyChildren64 == 0L) {
            return CollapseKind.EMPTY_AIR;
        }
        if (fullOpaqueChildren64 == -1L
                && computeExposedBoundaryFaceMask6(neighborNodeFullOpaque8) == 0) {
            return CollapseKind.BURIED_SOLID;
        }
        return CollapseKind.EXPOSED_SURFACE;
    }

    /**
     * Classifies a {@code 2×2×2} ({@code 8}-child) super-node for empty-sky or buried-solid
     * collapse ({@code 0} GPU slots, {@code 0 B} disk) while preserving watertightness on any
     * exposed boundary face.
     */
    public static CollapseKind classify2x2x2Collapse(
            int nonEmptyChildMask8, byte[] childNodeFullOpaque8, byte[] neighborNodeFullOpaque8) {
        if ((nonEmptyChildMask8 & 0xFF) == 0) {
            return CollapseKind.EMPTY_AIR;
        }
        byte selfOpaque8 = fold2x2x2OpaqueMask(childNodeFullOpaque8);
        if ((selfOpaque8 & 0xFF) == 0xFF
                && computeExposedBoundaryFaceMask6(neighborNodeFullOpaque8) == 0) {
            return CollapseKind.BURIED_SOLID;
        }
        return CollapseKind.EXPOSED_SURFACE;
    }

    /**
     * Returns {@code true} iff two face-adjacent octree nodes satisfy Restricted Octree {@code 2:1}
     * balance.
     */
    public static boolean isRestrictedOctreeShiftDeltaValid(int shiftA, int shiftB) {
        return Math.abs(shiftA - shiftB) <= 1;
    }
}
