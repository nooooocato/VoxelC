package dev.voxelc.lod.control;

import java.util.Arrays;

/**
 * Growable primitive {@code long} scratch list avoiding {@link Long} boxing in {@link
 * CutSetMaskSolver}.
 */
final class PrimitiveLongList {

    private long[] data = new long[16];
    private int size;

    void clear() {
        size = 0;
    }

    boolean isEmpty() {
        return size == 0;
    }

    int size() {
        return size;
    }

    long get(int i) {
        return data[i];
    }

    void add(long value) {
        if (size == data.length) {
            data = Arrays.copyOf(data, data.length << 1);
        }
        data[size++] = value;
    }

    void addAll(PrimitiveLongList other) {
        for (int i = 0; i < other.size; i++) {
            add(other.data[i]);
        }
    }
}
