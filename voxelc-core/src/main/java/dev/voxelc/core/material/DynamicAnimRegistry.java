package dev.voxelc.core.material;

import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Registry of animated sprites mapped to 1-based {@code animSlot} indices ({@code 0} = static; GPU
 * SSBO index is {@code animSlot - 1}) backed by 32B {@link DynamicAnimFrameLayout.DynamicAnimFrame}
 * flat primitive arrays (Spec Section 2.6) for zero-allocation per-frame animation updates.
 */
public final class DynamicAnimRegistry {

    private final Map<String, Integer> keyToSlot = new HashMap<>();
    private int[] offsetBitsAX = new int[16];
    private int[] offsetBitsAY = new int[16];
    private int[] offsetBitsBX = new int[16];
    private int[] offsetBitsBY = new int[16];
    private float[] uvSizeU = new float[16];
    private float[] uvSizeV = new float[16];
    private float[] blendFactor = new float[16];
    private int[] flags = new int[16];
    private int count;
    private long version;

    /**
     * Registers or returns an existing 1-based {@code animSlot} for {@code spriteKey}.
     *
     * @param spriteKey animated sprite key
     * @param initialFrame initial animation frame state
     * @return 1-based {@code animSlot}
     */
    public int register(String spriteKey, DynamicAnimFrameLayout.DynamicAnimFrame initialFrame) {
        Objects.requireNonNull(spriteKey, "spriteKey");
        Objects.requireNonNull(initialFrame, "initialFrame");
        Integer existing = keyToSlot.get(spriteKey);
        if (existing != null) {
            int idx = DynamicAnimFrameLayout.ssboIndexForAnimSlot(existing);
            setSlotIfChanged(
                    idx,
                    initialFrame.offsetBitsAX(),
                    initialFrame.offsetBitsAY(),
                    initialFrame.offsetBitsBX(),
                    initialFrame.offsetBitsBY(),
                    initialFrame.uvSizeU(),
                    initialFrame.uvSizeV(),
                    initialFrame.blendFactor(),
                    initialFrame.flags());
            return existing;
        }
        int idx = count;
        ensureCapacity(idx + 1);
        offsetBitsAX[idx] = initialFrame.offsetBitsAX();
        offsetBitsAY[idx] = initialFrame.offsetBitsAY();
        offsetBitsBX[idx] = initialFrame.offsetBitsBX();
        offsetBitsBY[idx] = initialFrame.offsetBitsBY();
        uvSizeU[idx] = initialFrame.uvSizeU();
        uvSizeV[idx] = initialFrame.uvSizeV();
        blendFactor[idx] = initialFrame.blendFactor();
        flags[idx] = initialFrame.flags();
        count = idx + 1;
        int slot = count; // 1-based
        keyToSlot.put(spriteKey, slot);
        version++;
        return slot;
    }

    /**
     * Updates an existing 1-based {@code animSlot} with the latest per-frame UV interpolation
     * state.
     *
     * @param animSlot 1-based slot index
     * @param frame updated animation frame
     */
    public void updateFrame(int animSlot, DynamicAnimFrameLayout.DynamicAnimFrame frame) {
        Objects.requireNonNull(frame, "frame");
        int idx = DynamicAnimFrameLayout.ssboIndexForAnimSlot(animSlot);
        if (idx >= count) {
            throw new IllegalArgumentException("Unknown animSlot: " + animSlot);
        }
        setSlotIfChanged(
                idx,
                frame.offsetBitsAX(),
                frame.offsetBitsAY(),
                frame.offsetBitsBX(),
                frame.offsetBitsBY(),
                frame.uvSizeU(),
                frame.uvSizeV(),
                frame.blendFactor(),
                frame.flags());
    }

    /**
     * Zero-allocation Tier A layer-mode animation update matching {@link
     * DynamicAnimFrameLayout.DynamicAnimFrame#ofLayerMode}.
     */
    public void updateLayerFrame(
            int animSlot,
            int layerOffsetA,
            int layerOffsetB,
            float blend,
            boolean interpolateEnabled,
            boolean labPbrSync) {
        int idx = DynamicAnimFrameLayout.ssboIndexForAnimSlot(animSlot);
        if (idx >= count) {
            throw new IllegalArgumentException("Unknown animSlot: " + animSlot);
        }
        int packedFlags =
                DynamicAnimFrameLayout.FLAG_LAYER_MODE
                        | (interpolateEnabled ? DynamicAnimFrameLayout.FLAG_INTERPOLATE_ENABLED : 0)
                        | (labPbrSync ? DynamicAnimFrameLayout.FLAG_LAB_PBR_SYNC : 0);
        setSlotIfChanged(
                idx,
                layerOffsetA,
                0,
                layerOffsetB,
                0,
                1.0f,
                1.0f,
                Math.clamp(blend, 0.0f, 1.0f),
                packedFlags);
    }

    private void setSlotIfChanged(
            int idx, int ax, int ay, int bx, int by, float su, float sv, float blend, int flg) {
        if (offsetBitsAX[idx] == ax
                && offsetBitsAY[idx] == ay
                && offsetBitsBX[idx] == bx
                && offsetBitsBY[idx] == by
                && Float.floatToRawIntBits(uvSizeU[idx]) == Float.floatToRawIntBits(su)
                && Float.floatToRawIntBits(uvSizeV[idx]) == Float.floatToRawIntBits(sv)
                && Float.floatToRawIntBits(blendFactor[idx]) == Float.floatToRawIntBits(blend)
                && flags[idx] == flg) {
            return;
        }
        offsetBitsAX[idx] = ax;
        offsetBitsAY[idx] = ay;
        offsetBitsBX[idx] = bx;
        offsetBitsBY[idx] = by;
        uvSizeU[idx] = su;
        uvSizeV[idx] = sv;
        blendFactor[idx] = blend;
        flags[idx] = flg;
        version++;
    }

    private void ensureCapacity(int minCap) {
        if (minCap <= offsetBitsAX.length) {
            return;
        }
        int next = Math.max(minCap, offsetBitsAX.length << 1);
        offsetBitsAX = Arrays.copyOf(offsetBitsAX, next);
        offsetBitsAY = Arrays.copyOf(offsetBitsAY, next);
        offsetBitsBX = Arrays.copyOf(offsetBitsBX, next);
        offsetBitsBY = Arrays.copyOf(offsetBitsBY, next);
        uvSizeU = Arrays.copyOf(uvSizeU, next);
        uvSizeV = Arrays.copyOf(uvSizeV, next);
        blendFactor = Arrays.copyOf(blendFactor, next);
        flags = Arrays.copyOf(flags, next);
    }

    /**
     * Writes all active animation frames contiguously into {@code buf} starting at {@code
     * byteOffset}.
     *
     * @param buf target little-endian buffer
     * @param byteOffset starting byte offset
     * @return total bytes written
     */
    public int writeAllTo(ByteBuffer buf, int byteOffset) {
        for (int i = 0; i < count; i++) {
            DynamicAnimFrameLayout.writeRaw(
                    buf,
                    byteOffset + i * DynamicAnimFrameLayout.BYTE_SIZE,
                    offsetBitsAX[i],
                    offsetBitsAY[i],
                    offsetBitsBX[i],
                    offsetBitsBY[i],
                    uvSizeU[i],
                    uvSizeV[i],
                    blendFactor[i],
                    flags[i]);
        }
        return count * DynamicAnimFrameLayout.BYTE_SIZE;
    }

    /**
     * @return count of registered animated sprites.
     */
    public int activeCount() {
        return count;
    }

    /**
     * @return monotonic change counter incremented only when registered frames actually change.
     */
    public long version() {
        return version;
    }

    /** Clears all animation slots on resource-pack reload. */
    public void clear() {
        if (count > 0 || !keyToSlot.isEmpty()) {
            keyToSlot.clear();
            count = 0;
            version++;
        }
    }
}
