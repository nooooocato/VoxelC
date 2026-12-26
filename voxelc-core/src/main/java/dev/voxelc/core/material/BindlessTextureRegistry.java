package dev.voxelc.core.material;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;

/**
 * Vulkan 1.2 bindless texture array registry (4,096 slots, slot 0 pinned to {@code uBlockAtlas},
 * rejects {@code 0L} handles without cache poisoning, 3-frame deferred slot reclamation; Spec
 * Sections 4.3 and 5.3).
 */
public final class BindlessTextureRegistry {

    /** Total bindless Tier B {@code Sampler2D} descriptor array capacity ({@code binding = 0}). */
    public static final int MAX_SLOTS = 4_096;

    /**
     * Total bindless Tier A {@code Sampler2DArray} pool capacity per binding ({@code binding = 1,
     * 2}).
     */
    public static final int MAX_TIER_A_POOLS = 64;

    /** Descriptor binding index for Tier B {@code Sampler2D<float4> g_Tex2D[4096]}. */
    public static final int BINDING_TEX_2D = 0;

    /** Descriptor binding index for Tier A {@code Sampler2DArray<float4> g_ColorArrays[64]}. */
    public static final int BINDING_COLOR_ARRAYS = 1;

    /** Descriptor binding index for Tier A {@code Sampler2DArray<float> g_AlphaArrays[64]}. */
    public static final int BINDING_ALPHA_ARRAYS = 2;

    /** Permanently pinned block atlas slot. */
    public static final int BLOCK_ATLAS_SLOT = 0;

    /**
     * Explicit sentinel returned when a handle is invalid ({@code 0L}) or dynamic slots are
     * exhausted.
     */
    public static final int INVALID_SLOT = -1;

    /** Deferred reclamation delay in frames ({@code FRAMES_IN_FLIGHT = 3}). */
    public static final int FRAMES_IN_FLIGHT = 3;

    /** Backend descriptor-set update port for {@code set=1} bindings 0/1/2. */
    public interface BindlessBackend {
        /**
         * Updates bindless descriptor {@code set=1, binding=0, arrayElement=slot} ({@code
         * g_Tex2D}).
         *
         * @param slot descriptor slot index {@code 0..4_095}
         * @param imageViewHandle Vulkan {@code VkImageView} handle
         * @param samplerHandle Vulkan {@code VkSampler} handle
         */
        void updateDescriptorSlot(int slot, long imageViewHandle, long samplerHandle);

        /**
         * Updates bindless descriptor {@code set=1, binding=1, arrayElement=poolId} ({@code
         * g_ColorArrays}).
         *
         * @param poolId Tier A color pool index {@code 0..63}
         * @param imageViewHandle Vulkan {@code VkImageView} ({@code 2D_ARRAY}) handle
         * @param samplerHandle Vulkan {@code VkSampler} handle
         */
        default void updateColorArrayPool(int poolId, long imageViewHandle, long samplerHandle) {}

        /**
         * Updates bindless descriptor {@code set=1, binding=2, arrayElement=poolId} ({@code
         * g_AlphaArrays}).
         *
         * @param poolId Tier A alpha pool index {@code 0..63}
         * @param imageViewHandle Vulkan {@code VkImageView} ({@code 2D_ARRAY}) handle
         * @param samplerHandle Vulkan {@code VkSampler} handle
         */
        default void updateAlphaArrayPool(int poolId, long imageViewHandle, long samplerHandle) {}

        /** Clears cached Tier A array pool handles and pending dirty masks on resource reload. */
        default void clearTierAPools() {}
    }

    private record BindingEntry(int slot, long imageViewHandle, long samplerHandle) {}

    private record RetiredSlot(int slot, long reclaimAtFrame) {}

    private final BindlessBackend backend;
    private final Map<String, BindingEntry> activeByKey = new HashMap<>();
    private final Map<Integer, BindingEntry> activeColorPools = new HashMap<>();
    private final Map<Integer, BindingEntry> activeAlphaPools = new HashMap<>();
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
     * @param samplerHandle non-zero {@code VkSampler} handle
     */
    public void pinBlockAtlas(long imageViewHandle, long samplerHandle) {
        if (imageViewHandle == 0L || samplerHandle == 0L) {
            throw new IllegalArgumentException(
                    "Block atlas imageView and sampler handles must be non-zero");
        }
        backend.updateDescriptorSlot(BLOCK_ATLAS_SLOT, imageViewHandle, samplerHandle);
    }

    /**
     * Registers or updates a dynamic texture key. Rejects {@code 0L} handles without poisoning the
     * cache, returning {@link #INVALID_SLOT} ({@code -1}) on invalid handles or slot exhaustion.
     *
     * @param textureKey texture key
     * @param imageViewHandle {@code VkImageView} handle
     * @param samplerHandle {@code VkSampler} handle
     * @return assigned bindless slot index, or {@link #INVALID_SLOT} ({@code -1}) on invalid handle
     *     or exhaustion
     */
    public int registerOrUpdate(String textureKey, long imageViewHandle, long samplerHandle) {
        Objects.requireNonNull(textureKey, "textureKey");
        if (imageViewHandle == 0L || samplerHandle == 0L) {
            return INVALID_SLOT;
        }
        BindingEntry existing = activeByKey.get(textureKey);
        if (existing != null) {
            if (existing.imageViewHandle() == imageViewHandle
                    && existing.samplerHandle() == samplerHandle) {
                return existing.slot();
            }
            backend.updateDescriptorSlot(existing.slot(), imageViewHandle, samplerHandle);
            activeByKey.put(
                    textureKey, new BindingEntry(existing.slot(), imageViewHandle, samplerHandle));
            return existing.slot();
        }

        int slot = allocateDynamicSlot();
        if (slot < 0) {
            return INVALID_SLOT;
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
     * Retires all active world-scoped dynamic slots ({@code 1..4_095}) on world unload / dimension
     * switch while preserving resource-pack-scoped Tier A {@code Sampler2DArray} pool bindings.
     *
     * @param currentFrame current frame index
     */
    public void beginWorldUnload(long currentFrame) {
        beginWorldUnload(currentFrame, 0L, 0L);
    }

    /**
     * Retires all active world-scoped dynamic slots ({@code 1..4_095}) on world unload / dimension
     * switch, optionally overwriting retired descriptors with a safe fallback atlas handle, while
     * preserving resource-pack-scoped Tier A {@code Sampler2DArray} pool bindings.
     */
    public void beginWorldUnload(
            long currentFrame, long fallbackAtlasView, long fallbackAtlasSampler) {
        retireDynamicSlots(currentFrame, fallbackAtlasView, fallbackAtlasSampler);
    }

    /**
     * Retires all active dynamic slots ({@code 1..4_095}) for deferred reclamation after {@link
     * #FRAMES_IN_FLIGHT} frames on resource-pack reload.
     *
     * @param currentFrame current frame index
     */
    public void beginResourceReload(long currentFrame) {
        beginResourceReload(currentFrame, 0L, 0L);
    }

    /**
     * Retires all active dynamic slots ({@code 1..4_095}) for deferred reclamation after {@link
     * #FRAMES_IN_FLIGHT} frames on resource-pack reload, optionally overwriting retired descriptors
     * with a safe fallback atlas handle so no destroyed {@code VkImageView} remains bound.
     */
    public void beginResourceReload(
            long currentFrame, long fallbackAtlasView, long fallbackAtlasSampler) {
        retireDynamicSlots(currentFrame, fallbackAtlasView, fallbackAtlasSampler);
        activeColorPools.clear();
        activeAlphaPools.clear();
        backend.clearTierAPools();
    }

    private void retireDynamicSlots(
            long currentFrame, long fallbackAtlasView, long fallbackAtlasSampler) {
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
     * Registers or updates a Tier A color {@code Sampler2DArray} pool at {@code set=1, binding=1}.
     * Rejects {@code 0L} handles without poisoning cached entries.
     *
     * @param poolId pool index in {@code [0, 63]}
     * @param imageViewHandle {@code VkImageView} handle
     * @param samplerHandle {@code VkSampler} handle
     * @return {@code true} if handles were valid and registered/deduplicated
     */
    public boolean registerOrUpdateColorArrayPool(
            int poolId, long imageViewHandle, long samplerHandle) {
        return registerOrUpdateTierAPool(
                poolId, imageViewHandle, samplerHandle, activeColorPools, true);
    }

    /**
     * Registers or updates a Tier A cutout alpha {@code Sampler2DArray} pool at {@code set=1,
     * binding=2}. Rejects {@code 0L} handles without poisoning cached entries.
     *
     * @param poolId pool index in {@code [0, 63]}
     * @param imageViewHandle {@code VkImageView} handle
     * @param samplerHandle {@code VkSampler} handle
     * @return {@code true} if handles were valid and registered/deduplicated
     */
    public boolean registerOrUpdateAlphaArrayPool(
            int poolId, long imageViewHandle, long samplerHandle) {
        return registerOrUpdateTierAPool(
                poolId, imageViewHandle, samplerHandle, activeAlphaPools, false);
    }

    private boolean registerOrUpdateTierAPool(
            int poolId,
            long imageViewHandle,
            long samplerHandle,
            Map<Integer, BindingEntry> cache,
            boolean isColorPool) {
        if (poolId < 0 || poolId >= MAX_TIER_A_POOLS) {
            throw new IllegalArgumentException(
                    "poolId must be in [0, " + (MAX_TIER_A_POOLS - 1) + "], got " + poolId);
        }
        if (imageViewHandle == 0L || samplerHandle == 0L) {
            return false;
        }
        BindingEntry existing = cache.get(poolId);
        if (existing != null
                && existing.imageViewHandle() == imageViewHandle
                && existing.samplerHandle() == samplerHandle) {
            return true;
        }
        if (isColorPool) {
            backend.updateColorArrayPool(poolId, imageViewHandle, samplerHandle);
        } else {
            backend.updateAlphaArrayPool(poolId, imageViewHandle, samplerHandle);
        }
        cache.put(poolId, new BindingEntry(poolId, imageViewHandle, samplerHandle));
        return true;
    }

    /**
     * @return number of active Tier A color array pools ({@code binding = 1}).
     */
    public int activeColorPoolCount() {
        return activeColorPools.size();
    }

    /**
     * @return number of active Tier A alpha array pools ({@code binding = 2}).
     */
    public int activeAlphaPoolCount() {
        return activeAlphaPools.size();
    }

    /**
     * Reclaims retired dynamic slots whose in-flight fence window has elapsed.
     *
     * @param currentFrame current frame index
     * @return number of slots reclaimed
     */
    public int reclaimRetiredSlots(long currentFrame) {
        if (retiredSlots.isEmpty()) {
            return 0;
        }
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

    /**
     * @return number of retired slots awaiting deferred reclamation.
     */
    public int pendingReclamationCount() {
        return retiredSlots.size();
    }

    /**
     * @return number of active dynamic texture bindings.
     */
    public int activeDynamicCount() {
        return activeByKey.size();
    }
}
