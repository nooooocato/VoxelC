package dev.voxelc.core.material;

import dev.voxelc.core.layout.DynamicAnimFrameLayout;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Registry of animated sprites mapped to 1-based {@code animSlot} indices ({@code 0} = static;
 * GPU SSBO index is {@code animSlot - 1}) backed by 32B {@link DynamicAnimFrameLayout.DynamicAnimFrame}
 * records (Spec Section 2.6).
 */
public final class DynamicAnimRegistry {

    private final Map<String, Integer> keyToSlot = new HashMap<>();
    private final List<DynamicAnimFrameLayout.DynamicAnimFrame> frames = new ArrayList<>();

    /**
     * Registers or returns an existing 1-based {@code animSlot} for {@code spriteKey}.
     *
     * @param spriteKey    animated sprite key
     * @param initialFrame initial animation frame state
     * @return 1-based {@code animSlot}
     */
    public int register(String spriteKey, DynamicAnimFrameLayout.DynamicAnimFrame initialFrame) {
        Objects.requireNonNull(spriteKey, "spriteKey");
        Objects.requireNonNull(initialFrame, "initialFrame");
        Integer existing = keyToSlot.get(spriteKey);
        if (existing != null) {
            frames.set(DynamicAnimFrameLayout.ssboIndexForAnimSlot(existing), initialFrame);
            return existing;
        }
        frames.add(initialFrame);
        int slot = frames.size(); // 1-based
        keyToSlot.put(spriteKey, slot);
        return slot;
    }

    /**
     * Updates an existing 1-based {@code animSlot} with the latest per-frame UV interpolation state.
     *
     * @param animSlot 1-based slot index
     * @param frame    updated animation frame
     */
    public void updateFrame(int animSlot, DynamicAnimFrameLayout.DynamicAnimFrame frame) {
        Objects.requireNonNull(frame, "frame");
        int idx = DynamicAnimFrameLayout.ssboIndexForAnimSlot(animSlot);
        if (idx >= frames.size()) {
            throw new IllegalArgumentException("Unknown animSlot: " + animSlot);
        }
        frames.set(idx, frame);
    }

    /**
     * Writes all active animation frames contiguously into {@code buf} starting at {@code byteOffset}.
     *
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     * @return total bytes written
     */
    public int writeAllTo(ByteBuffer buf, int byteOffset) {
        for (int i = 0; i < frames.size(); i++) {
            DynamicAnimFrameLayout.writeTo(frames.get(i), buf, byteOffset + i * DynamicAnimFrameLayout.BYTE_SIZE);
        }
        return frames.size() * DynamicAnimFrameLayout.BYTE_SIZE;
    }

    /** @return count of registered animated sprites. */
    public int activeCount() {
        return frames.size();
    }

    /** Clears all animation slots on resource-pack reload. */
    public void clear() {
        keyToSlot.clear();
        frames.clear();
    }
}
