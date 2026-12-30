package dev.voxelc.lod.control;

import java.util.Arrays;

/**
 * Zero-allocation primitive scratch buffers for sorting fallback {@code L1_2M} column candidates.
 */
final class FallbackCandBuffer {
    static final int FLAG_ROOT_RESIDENT = 1;
    static final int FLAG_PRIORITY_HANDOFF = 2;

    int[] sx = new int[64];
    int[] sz = new int[64];
    int[] y0 = new int[64];
    int[] y1 = new int[64];
    byte[] flags = new byte[64];
    long[] sortKeys = new long[64];
    int size;

    void clear() {
        size = 0;
    }

    void add(
            int colSx,
            int colSz,
            int colY0,
            int colY1,
            double distSq,
            boolean rootIsResident,
            boolean priorityHandoff) {
        int idx = size;
        if (idx == sx.length) {
            int nextCap = sx.length << 1;
            sx = Arrays.copyOf(sx, nextCap);
            sz = Arrays.copyOf(sz, nextCap);
            y0 = Arrays.copyOf(y0, nextCap);
            y1 = Arrays.copyOf(y1, nextCap);
            flags = Arrays.copyOf(flags, nextCap);
            sortKeys = Arrays.copyOf(sortKeys, nextCap);
        }
        sx[idx] = colSx;
        sz[idx] = colSz;
        y0[idx] = colY0;
        y1[idx] = colY1;
        flags[idx] =
                (byte)
                        ((rootIsResident ? FLAG_ROOT_RESIDENT : 0)
                                | (priorityHandoff ? FLAG_PRIORITY_HANDOFF : 0));
        // Non-negative IEEE-754 float bits preserve strict ascending order; bit 62 puts
        // priorityHandoff first.
        long distBits = Float.floatToRawIntBits((float) Math.max(0.0, distSq)) & 0x7FFF_FFFFL;
        sortKeys[idx] =
                (priorityHandoff ? 0L : (1L << 62)) | (distBits << 31) | (idx & 0x7FFF_FFFFL);
        size = idx + 1;
    }
}
