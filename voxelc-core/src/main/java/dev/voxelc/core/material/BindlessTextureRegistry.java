package dev.voxelc.core.material;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;

/**
 * Vulkan 1.2 bindless texture array registry (4,096 slots, slot 0 pinned to {@code uBlockAtlas},
 * rejects {@code 0L} handles without cache poisoning, 3-frame deferred slot reclamation;
 * Spec Sections 4.3 and 5.3).
 */
public final class BindlessTextureRegistry {

    /** Total bindless descriptor array capacity. */
    public static final int MAX_SLOTS = 4_096;
    /** Permanently pinned block atlas slot. */
    public static final int BLOCK_ATLAS_SLOT = 0;
    /** Deferred reclamation delay in frames ({@code FRAMES_IN_FLIGHT = 3}). */
    public static final int FRAMES_IN_FLIGHT = 3;

    /** Backend descriptor-set update port. */
    public interface BindlessBackend {
        /**
         * Updates bindless descriptor {@code set=1, binding=0, arrayElement=slot}.
         *
         * @param slot            descriptor slot index {@code 0..4_095}
         * @param imageViewHandle Vulkan {@code VkImageView} handle
         * @param samplerHandle   Vulkan {@code VkSampler} handle
         */
        void updateDescriptorSlot(int slot, long imageViewHandle, long samplerHandle);
    }

    private record BindingEntry(int slot, long imageViewHandle, long samplerHandle) {
    }

    private record RetiredSlot(int slot, long reclaimAtFrame) {
    }

    private final BindlessBackend backend;
    private final Map<String, BindingEntry> activeByKey = new HashMap<>();
    private final Deque<Integer> freeDynamicSlots = new ArrayDeque<>();
    private final Deque<RetiredSlot> retiredSlots = new ArrayDeque<>();
    private int nextFreshSlot = 1;

    /**
     * Creates a bindless texture registry backed by {@code backend}.
     *
     * @param backend Vulkan descriptor update backend
     */
    public BindlessTextureRegistry(BindlessBackend backend) {
        this.backend = Objects.requireNonNull(backend, "backend");
    }

    /**
     * Pins {@code uBlockAtlas} to slot {@code 0}. Rejects {@code 0L} handles.
     *
     * @param imageViewHandle non-zero {@code VkImageView} handle
     * @param samplerHandle   non-zero {@code VkSampler} handle
     */
    public void pinBlockAtlas(long imageViewHandle, long samplerHandle) {
        if (imageViewHandle == 0L || samplerHandle == 0L) {
            throw new IllegalArgumentException("Block atlas imageView and sampler handles must be non-zero");
        }
        backend.updateDescriptorSlot(BLOCK_ATLAS_SLOT, imageViewHandle, samplerHandle);
    }

    /**
     * Registers or updates a dynamic texture key. Rejects {@code 0L} handles without poisoning the cache,
     * falling back to {@link #BLOCK_ATLAS_SLOT}.
     *
     * @param textureKey      texture key
     * @param imageViewHandle {@code VkImageView} handle
     * @param samplerHandle   {@code VkSampler} handle
     * @return assigned bindless slot index ({@code 0} on invalid handle or exhaustion)
     */
    public int registerOrUpdate(String textureKey, long imageViewHandle, long samplerHandle) {
        Objects.requireNonNull(textureKey, "textureKey");
        if (imageViewHandle == 0L || samplerHandle == 0L) {
            return BLOCK_ATLAS_SLOT;
        }
        BindingEntry existing = activeByKey.get(textureKey);
        if (existing != null) {
            if (existing.imageViewHandle() == imageViewHandle && existing.samplerHandle() == samplerHandle) {
                return existing.slot();
            }
            backend.updateDescriptorSlot(existing.slot(), imageViewHandle, samplerHandle);
            activeByKey.put(textureKey, new BindingEntry(existing.slot(), imageViewHandle, samplerHandle));
            return existing.slot();
        }

        int slot = allocateDynamicSlot();
        if (slot < 0) {
            return BLOCK_ATLAS_SLOT;
        }
        backend.updateDescriptorSlot(slot, imageViewHandle, samplerHandle);
        activeByKey.put(textureKey, new BindingEntry(slot, imageViewHandle, samplerHandle));
        return slot;
    }

    private int allocateDynamicSlot() {
        Integer reused = freeDynamicSlots.pollFirst();
        if (reused != null) {
            return reused;
        }
        if (nextFreshSlot >= MAX_SLOTS) {
            return -1;
        }
        return nextFreshSlot++;
    }

    /**
     * Retires all active dynamic slots ({@code 1..4_095}) for deferred reclamation after
     * {@link #FRAMES_IN_FLIGHT} frames on resource-pack reload.
     *
     * @param currentFrame current frame index
     */
    public void beginResourceReload(long currentFrame) {
        beginResourceReload(currentFrame, 0L, 0L);
    }

    /**
     * Retires all active dynamic slots ({@code 1..4_095}) for deferred reclamation after
     * {@link #FRAMES_IN_FLIGHT} frames on resource-pack reload, optionally overwriting retired
     * descriptors with a safe fallback atlas handle so no destroyed {@code VkImageView} remains bound.
     */
    public void beginResourceReload(long currentFrame, long fallbackAtlasView, long fallbackAtlasSampler) {
        long reclaimAt = currentFrame + FRAMES_IN_FLIGHT;
        boolean hasFallback = fallbackAtlasView != 0L && fallbackAtlasSampler != 0L;
        for (BindingEntry entry : activeByKey.values()) {
            if (hasFallback) {
                backend.updateDescriptorSlot(entry.slot(), fallbackAtlasView, fallbackAtlasSampler);
            }
            retiredSlots.addLast(new RetiredSlot(entry.slot(), reclaimAt));
        }
        activeByKey.clear();
    }

    /**
     * Reclaims retired dynamic slots whose in-flight fence window has elapsed.
     *
     * @param currentFrame current frame index
     * @return number of slots reclaimed
     */
    public int reclaimRetiredSlots(long currentFrame) {
        int reclaimed = 0;
        Iterator<RetiredSlot> it = retiredSlots.iterator();
        while (it.hasNext()) {
            RetiredSlot retired = it.next();
            if (currentFrame >= retired.reclaimAtFrame()) {
                freeDynamicSlots.addLast(retired.slot());
                it.remove();
                reclaimed++;
            }
        }
        return reclaimed;
    }

    /** @return number of retired slots awaiting deferred reclamation. */
    public int pendingReclamationCount() {
        return retiredSlots.size();
    }

    /** @return number of active dynamic texture bindings. */
    public int activeDynamicCount() {
        return activeByKey.size();
    }
}
