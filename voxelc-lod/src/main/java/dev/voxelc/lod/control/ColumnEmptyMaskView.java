package dev.voxelc.lod.control;

/**
 * Pure-JDK read-only view of live {@code L0} section residency and {@code 64b+} per-column {@code
 * l0CpuEmptyMask} state anchored at each column's {@code minSecY}.
 *
 * <p>Allows {@link CutSetMaskSolver} and {@link PyramidResidencyCache} to enforce unified {@code L0
 * > L1f(1m) > L1(2m)} precedence and immediately suppress underlying {@code L1}/super proxies
 * wherever live {@code L0} sections are mined/demolished empty ({@code 0} ghost buildings, {@code
 * 0} holes).
 */
public interface ColumnEmptyMaskView {

    /** Empty view reporting zero live {@code L0} columns. */
    ColumnEmptyMaskView EMPTY =
            new ColumnEmptyMaskView() {
                @Override
                public boolean isColumnLiveLoaded(int cx, int cz) {
                    return false;
                }

                @Override
                public boolean isL0Known(int sx, int sy, int sz) {
                    return false;
                }

                @Override
                public boolean isL0Empty(int sx, int sy, int sz) {
                    return false;
                }

                @Override
                public boolean isL0Occupied(int sx, int sy, int sz) {
                    return false;
                }

                @Override
                public int columnRangeKnownEmptyBits16(int cx, int cz, int y0, int count) {
                    return 0;
                }

                @Override
                public boolean mayIntersectL0Columns(
                        int minCx, int maxCxExcl, int minCz, int maxCzExcl) {
                    return false;
                }

                @Override
                public boolean hasLiveL0Bounds() {
                    return true;
                }

                @Override
                public int minL0Cx() {
                    return Integer.MAX_VALUE;
                }

                @Override
                public int maxL0Cx() {
                    return Integer.MIN_VALUE;
                }

                @Override
                public int minL0Cz() {
                    return Integer.MAX_VALUE;
                }

                @Override
                public int maxL0Cz() {
                    return Integer.MIN_VALUE;
                }
            };

    /** Returns {@code true} iff chunk column {@code (cx, cz)} has live {@code L0} data loaded. */
    boolean isColumnLiveLoaded(int cx, int cz);

    /**
     * Fast conservative AABB rejection check for whether any live {@code L0} column can intersect
     * the XZ box.
     */
    default boolean mayIntersectL0Columns(int minCx, int maxCxExcl, int minCz, int maxCzExcl) {
        return true;
    }

    /**
     * Returns {@code true} iff {@link #minL0Cx()}/{@link #maxL0Cx()}/{@link #minL0Cz()}/{@link
     * #maxL0Cz()} are tight exact live-L0 bounds.
     */
    default boolean hasLiveL0Bounds() {
        return false;
    }

    /** Minimum live-L0 chunk X coordinate (inclusive), or {@code Integer.MAX_VALUE} when empty. */
    default int minL0Cx() {
        return Integer.MIN_VALUE;
    }

    /** Maximum live-L0 chunk X coordinate (inclusive), or {@code Integer.MIN_VALUE} when empty. */
    default int maxL0Cx() {
        return Integer.MAX_VALUE;
    }

    /** Minimum live-L0 chunk Z coordinate (inclusive), or {@code Integer.MAX_VALUE} when empty. */
    default int minL0Cz() {
        return Integer.MIN_VALUE;
    }

    /** Maximum live-L0 chunk Z coordinate (inclusive), or {@code Integer.MIN_VALUE} when empty. */
    default int maxL0Cz() {
        return Integer.MAX_VALUE;
    }

    /**
     * Returns {@code true} iff live {@code L0} has authoritative state (occupied or empty) for
     * {@code (sx, sy, sz)}.
     */
    boolean isL0Known(int sx, int sy, int sz);

    /** Monotonic mutation version incremented on every live {@code L0} column mask update. */
    default long mutationVersion() {
        return 0L;
    }

    /**
     * Monotonic version incremented only when live {@code L0} sections/columns are removed or
     * replaced.
     */
    default long removalVersion() {
        return mutationVersion();
    }

    /**
     * Returns {@code true} iff {@code (sx, sy, sz)} is live-known {@code L0} and CPU-empty
     * (suppresses {@code L1}).
     */
    boolean isL0Empty(int sx, int sy, int sz);

    /**
     * Returns {@code true} iff {@code (sx, sy, sz)} is live-known {@code L0} with non-empty active
     * geometry.
     */
    boolean isL0Occupied(int sx, int sy, int sz);

    /**
     * Single-lookup bitmask query for {@code sy in [y0, y0 + count)} ({@code 1 <= count <= 16}) in
     * column {@code (cx, cz)}: low 16 bits are {@code isL0Known}, high 16 bits are {@code
     * isL0Empty}.
     */
    default int columnRangeKnownEmptyBits16(int cx, int cz, int y0, int count) {
        if (count <= 0 || !isColumnLiveLoaded(cx, cz)) {
            return 0;
        }
        int clamped = Math.min(16, count);
        int knownBits = 0;
        int emptyBits = 0;
        for (int i = 0; i < clamped; i++) {
            int sy = y0 + i;
            if (isL0Known(cx, sy, cz)) {
                int bit = 1 << i;
                knownBits |= bit;
                if (isL0Empty(cx, sy, cz)) {
                    emptyBits |= bit;
                }
            }
        }
        return (knownBits & 0xFFFF) | ((emptyBits & 0xFFFF) << 16);
    }

    /**
     * Returns {@code true} iff any section in {@code [minSx..maxSxExcl) x [minSy..maxSyExcl) x
     * [minSz..maxSzExcl)} is {@code L0}-known.
     */
    default boolean hasAnyL0InBounds(
            int minSx, int maxSxExcl, int minSy, int maxSyExcl, int minSz, int maxSzExcl) {
        for (int sx = minSx; sx < maxSxExcl; sx++) {
            for (int sz = minSz; sz < maxSzExcl; sz++) {
                if (!isColumnLiveLoaded(sx, sz)) {
                    continue;
                }
                for (int sy = minSy; sy < maxSyExcl; sy++) {
                    if (isL0Known(sx, sy, sz)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Returns {@code true} iff every section in the given bounds is {@code L0}-known. */
    default boolean isAllL0KnownInBounds(
            int minSx, int maxSxExcl, int minSy, int maxSyExcl, int minSz, int maxSzExcl) {
        for (int sx = minSx; sx < maxSxExcl; sx++) {
            for (int sz = minSz; sz < maxSzExcl; sz++) {
                if (!isColumnLiveLoaded(sx, sz)) {
                    return false;
                }
                for (int sy = minSy; sy < maxSyExcl; sy++) {
                    if (!isL0Known(sx, sy, sz)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }
}
