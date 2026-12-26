package dev.voxelc.core.material;

import dev.voxelc.api.contract.PackedTextureHandle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Dynamic Tier A {@code Sampler2DArray} pool manager allocating pools on demand per {@code
 * (PoolKind, width, height, vkFormat)} tuple, contiguous {@code N}-layer spans for animated sprites
 * (Plan A: zero per-frame texture copies), geometric capacity growth, and 64-pool descriptor
 * binding guards ({@code set=1, binding=1} for color, {@code binding=2} for alpha).
 */
public final class TierATextureArrayPoolManager {

    /** Default initial layer capacity when creating a new Tier A texture array pool. */
    public static final int DEFAULT_INITIAL_LAYERS = 64;

    /**
     * Default maximum layer capacity per Vulkan 2D array image ({@code maxImageArrayLayers} safe
     * ceiling).
     */
    public static final int DEFAULT_MAX_LAYERS_PER_POOL = 2_048;

    /** Target descriptor array binding kind for Tier A pools. */
    public enum PoolKind {
        /** {@code set=1, binding=1}: {@code Sampler2DArray<float4> g_ColorArrays[64]}. */
        COLOR,
        /** {@code set=1, binding=2}: {@code Sampler2DArray<float> g_AlphaArrays[64]}. */
        ALPHA
    }

    /** Immutable identity key for a Tier A {@code Sampler2DArray} pool. */
    public record PoolKey(PoolKind kind, int width, int height, int vkFormat) {
        public PoolKey {
            Objects.requireNonNull(kind, "kind");
            if (width <= 0 || height <= 0) {
                throw new IllegalArgumentException(
                        "Pool dimensions must be positive: " + width + "x" + height);
            }
        }
    }

    /** Opaque GPU handles for one allocated 2D texture array pool. */
    public record PoolGpuHandle(
            long imageHandle,
            long imageViewHandle,
            long samplerHandle,
            int layerCapacity,
            int mipLevels) {}

    /** Contiguous layer span allocated inside a Tier A pool. */
    public record LayerAllocation(
            int poolId, int baseLayer, int layerCount, PackedTextureHandle textureHandle) {
        public LayerAllocation {
            Objects.requireNonNull(textureHandle, "textureHandle");
        }
    }

    /** GPU resource backend port decoupled from LWJGL/Vulkan for pure-Java unit testing. */
    public interface TierAArrayBackend {
        /**
         * Allocates a new 2D array texture with {@code mipLevels} and {@code layerCapacity} layers.
         */
        PoolGpuHandle createPool(PoolKey key, int mipLevels, int layerCapacity);

        /**
         * Allocates a larger array, copies {@code copyLayerCount} existing layers, and retires
         * {@code oldPool}.
         */
        PoolGpuHandle growAndCopyPool(
                PoolKey key,
                PoolGpuHandle oldPool,
                int newLayerCapacity,
                int copyLayerCount,
                long currentFrame);

        /** Retires a pool's GPU image for deferred destruction after the in-flight frame window. */
        void retirePool(PoolGpuHandle pool, long currentFrame);

        /**
         * Replaces {@code pool}'s {@code VkSampler} with updated LOD/anisotropy parameters,
         * retiring the old handle.
         */
        default long recreatePoolSampler(PoolGpuHandle pool, long currentFrame) {
            return pool != null ? pool.samplerHandle() : 0L;
        }

        /**
         * Schedules a {@code Set 2} descriptor update for {@code (kind, poolId, handle)}. Live
         * Vulkan backends defer publication until the active command buffer records the layout
         * transition and copy/upload barriers so no in-flight frame samples an {@code
         * VK_IMAGE_LAYOUT_UNDEFINED} view.
         */
        default void scheduleDescriptorPublish(
                PoolKind kind, int poolId, PoolGpuHandle handle, Runnable publishAction) {
            publishAction.run();
        }
    }

    private record FreeSpan(int start, int length) {}

    private static final class PoolState {
        final int poolId;
        final PoolKey key;
        final int mipLevels;
        PoolGpuHandle gpuHandle;
        int highWaterLayer;
        final List<FreeSpan> freeSpans = new ArrayList<>();

        PoolState(int poolId, PoolKey key, int mipLevels, PoolGpuHandle gpuHandle) {
            this.poolId = poolId;
            this.key = key;
            this.mipLevels = mipLevels;
            this.gpuHandle = gpuHandle;
        }
    }

    private final BindlessTextureRegistry bindlessRegistry;
    private final TierAArrayBackend backend;
    private final int initialLayers;
    private final boolean autoScaleInitialLayers;
    private final int maxLayersPerPool;
    private final Map<PoolKey, List<PoolState>> poolsByKey = new HashMap<>();
    private final EnumMap<PoolKind, List<PoolState>> poolsByKind = new EnumMap<>(PoolKind.class);
    private long currentFrameIndex;

    /**
     * Computes resolution-scaled initial layer capacity so HD resource packs never spike hundreds
     * of MiB per pool on 8 GB GPUs: {@code <= 64² -> 64}, {@code 128²..256² -> 16}, {@code 512² ->
     * 8}, {@code >= 1024² -> 4}.
     */
    public static int recommendedInitialLayers(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Texture dimensions must be positive: " + width + "x" + height);
        }
        int maxDim = Math.max(width, height);
        if (maxDim <= 64) {
            return 64;
        }
        if (maxDim <= 256) {
            return 16;
        }
        if (maxDim <= 512) {
            return 8;
        }
        return 4;
    }

    /** Creates a Tier A pool manager with resolution-scaled initial layers and 2048 max layers. */
    public TierATextureArrayPoolManager(
            BindlessTextureRegistry bindlessRegistry, TierAArrayBackend backend) {
        this(bindlessRegistry, backend, DEFAULT_INITIAL_LAYERS, DEFAULT_MAX_LAYERS_PER_POOL, true);
    }

    /** Creates a Tier A pool manager with explicit fixed initial and maximum layer capacities. */
    public TierATextureArrayPoolManager(
            BindlessTextureRegistry bindlessRegistry,
            TierAArrayBackend backend,
            int initialLayers,
            int maxLayersPerPool) {
        this(bindlessRegistry, backend, initialLayers, maxLayersPerPool, false);
    }

    private TierATextureArrayPoolManager(
            BindlessTextureRegistry bindlessRegistry,
            TierAArrayBackend backend,
            int initialLayers,
            int maxLayersPerPool,
            boolean autoScaleInitialLayers) {
        this.bindlessRegistry = Objects.requireNonNull(bindlessRegistry, "bindlessRegistry");
        this.backend = Objects.requireNonNull(backend, "backend");
        if (initialLayers < 1 || maxLayersPerPool < initialLayers) {
            throw new IllegalArgumentException(
                    "Invalid layer capacities: initial="
                            + initialLayers
                            + ", max="
                            + maxLayersPerPool);
        }
        this.initialLayers = initialLayers;
        this.autoScaleInitialLayers = autoScaleInitialLayers;
        this.maxLayersPerPool = maxLayersPerPool;
        poolsByKind.put(PoolKind.COLOR, new ArrayList<>());
        poolsByKind.put(PoolKind.ALPHA, new ArrayList<>());
    }

    /** Updates the monotonic frame counter used when deferring retired pool destruction. */
    public synchronized void setCurrentFrame(long frameIndex) {
        this.currentFrameIndex = Math.max(0L, frameIndex);
    }

    /**
     * Allocates {@code layerCount} contiguous layers in the pool matching {@code (kind, width,
     * height, vkFormat)}, creating or growing the pool as needed.
     *
     * @throws IllegalStateException if the 64-pool limit or {@code maxLayersPerPool} limit is
     *     exceeded
     */
    public LayerAllocation allocateLayers(
            PoolKind kind, int width, int height, int vkFormat, int layerCount) {
        return tryAllocateLayers(kind, width, height, vkFormat, layerCount)
                .orElseThrow(() ->
                        new IllegalStateException(
                                "Tier A pool capacity exhausted for "
                                        + kind
                                        + " "
                                        + width
                                        + "x"
                                        + height
                                        + " fmt="
                                        + vkFormat
                                        + " layers="
                                        + layerCount));
    }

    /**
     * Attempts to allocate {@code layerCount} contiguous layers in Tier A, returning {@link
     * Optional#empty()} when the 64-pool cap or layer ceiling is reached so callers can cleanly
     * fall back to Tier B.
     */
    public synchronized Optional<LayerAllocation> tryAllocateLayers(
            PoolKind kind, int width, int height, int vkFormat, int layerCount) {
        Objects.requireNonNull(kind, "kind");
        if (layerCount < 1 || layerCount > maxLayersPerPool) {
            throw new IllegalArgumentException(
                    "layerCount must be in [1, " + maxLayersPerPool + "], got " + layerCount);
        }
        PoolKey key = new PoolKey(kind, width, height, vkFormat);
        List<PoolState> keyPools = poolsByKey.computeIfAbsent(key, _ -> new ArrayList<>());

        // 1. Prefer reusing an existing contiguous free span inside any pool sharing this PoolKey.
        for (PoolState candidate : keyPools) {
            int reusedBase = tryAllocateFromFreeSpans(candidate, layerCount);
            if (reusedBase >= 0) {
                return Optional.of(
                        new LayerAllocation(
                                candidate.poolId,
                                reusedBase,
                                layerCount,
                                PackedTextureHandle.tierA(candidate.poolId, reusedBase)));
            }
        }

        // 2. Otherwise append to the first pool sharing this PoolKey that has headroom <=
        // maxLayersPerPool.
        PoolState pool = null;
        for (PoolState candidate : keyPools) {
            if (candidate.highWaterLayer + layerCount <= maxLayersPerPool) {
                pool = candidate;
                break;
            }
        }

        // 3. Spill to a fresh poolId (0..63) when no existing pool exists or all reached
        // maxLayersPerPool.
        if (pool == null) {
            List<PoolState> kindPools = poolsByKind.get(kind);
            if (kindPools.size() >= BindlessTextureRegistry.MAX_TIER_A_POOLS) {
                return Optional.empty();
            }
            int poolId = kindPools.size();
            int mipLevels = GpuTextureFormatNegotiator.mipLevelsFor(width, height);
            int baseInitial =
                    autoScaleInitialLayers
                            ? recommendedInitialLayers(width, height)
                            : initialLayers;
            int targetCap =
                    Math.min(maxLayersPerPool, Math.max(baseInitial, nextPowerOfTwo(layerCount)));
            PoolGpuHandle handle = backend.createPool(key, mipLevels, targetCap);
            pool = new PoolState(poolId, key, mipLevels, handle);
            kindPools.add(pool);
            keyPools.add(pool);
            schedulePublishDescriptor(kind, poolId, handle);
        }

        int required = pool.highWaterLayer + layerCount;
        if (required > pool.gpuHandle.layerCapacity()) {
            int newCap = pool.gpuHandle.layerCapacity();
            while (newCap < required) {
                newCap = Math.min(maxLayersPerPool, Math.max(newCap * 2, required));
            }
            PoolGpuHandle grown =
                    backend.growAndCopyPool(
                            pool.key,
                            pool.gpuHandle,
                            newCap,
                            pool.highWaterLayer,
                            currentFrameIndex);
            pool.gpuHandle = grown;
            schedulePublishDescriptor(kind, pool.poolId, grown);
        }
        int baseLayer = pool.highWaterLayer;
        pool.highWaterLayer += layerCount;
        PackedTextureHandle handle = PackedTextureHandle.tierA(pool.poolId, baseLayer);
        return Optional.of(new LayerAllocation(pool.poolId, baseLayer, layerCount, handle));
    }

    /**
     * Releases a previously allocated contiguous layer span back into its pool's free list,
     * shrinking {@code highWaterLayer} whenever a released span sits at the top of the pool so
     * rolled-back unuploaded allocations never leave {@code UNDEFINED} holes below {@code
     * highWaterLayer}.
     */
    public synchronized void releaseLayers(PoolKind kind, LayerAllocation allocation) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(allocation, "allocation");
        List<PoolState> kindPools = poolsByKind.get(kind);
        if (allocation.poolId() < 0 || allocation.poolId() >= kindPools.size()) {
            return;
        }
        PoolState pool = kindPools.get(allocation.poolId());
        pool.freeSpans.add(new FreeSpan(allocation.baseLayer(), allocation.layerCount()));
        coalesceFreeSpans(pool.freeSpans);
        while (!pool.freeSpans.isEmpty()) {
            FreeSpan tail = pool.freeSpans.getLast();
            if (tail.start() + tail.length() == pool.highWaterLayer) {
                pool.highWaterLayer = tail.start();
                pool.freeSpans.removeLast();
            } else {
                break;
            }
        }
    }

    /** Returns the active GPU handle for {@code (kind, poolId)}, or {@code null} if invalid. */
    public synchronized PoolGpuHandle poolHandle(PoolKind kind, int poolId) {
        List<PoolState> kindPools = poolsByKind.get(Objects.requireNonNull(kind, "kind"));
        return (poolId >= 0 && poolId < kindPools.size()) ? kindPools.get(poolId).gpuHandle : null;
    }

    /**
     * Returns immutable {@code [width, height, mipLevels]} metadata for {@code (kind, poolId)}, or
     * {@code null}.
     */
    public synchronized int[] poolDimensions(PoolKind kind, int poolId) {
        List<PoolState> kindPools = poolsByKind.get(Objects.requireNonNull(kind, "kind"));
        if (poolId < 0 || poolId >= kindPools.size()) {
            return null;
        }
        PoolState state = kindPools.get(poolId);
        return new int[] {state.key.width(), state.key.height(), state.mipLevels};
    }

    /**
     * Returns a point-in-time map of {@code poolId -> [width, height, mipLevels]} for all active
     * pools of {@code kind}.
     */
    public synchronized Map<Integer, int[]> snapshotPoolDimensions(PoolKind kind) {
        List<PoolState> kindPools = poolsByKind.get(Objects.requireNonNull(kind, "kind"));
        Map<Integer, int[]> out = new HashMap<>(kindPools.size());
        for (PoolState state : kindPools) {
            out.put(
                    state.poolId,
                    new int[] {state.key.width(), state.key.height(), state.mipLevels});
        }
        return out;
    }

    /** Returns the number of dynamically created pools for {@code kind}. */
    public synchronized int poolCount(PoolKind kind) {
        return poolsByKind.get(Objects.requireNonNull(kind, "kind")).size();
    }

    /**
     * Replaces {@code VkSampler} handles on all active pools (zero image/KTX2 re-upload) and
     * updates Set 2.
     */
    public synchronized int refreshAllPoolSamplers(long currentFrame) {
        this.currentFrameIndex = Math.max(this.currentFrameIndex, currentFrame);
        int updated = 0;
        for (PoolKind kind : PoolKind.values()) {
            for (PoolState state : poolsByKind.get(kind)) {
                PoolGpuHandle oldHandle = state.gpuHandle;
                long newSampler = backend.recreatePoolSampler(oldHandle, this.currentFrameIndex);
                if (newSampler != 0L && newSampler != oldHandle.samplerHandle()) {
                    PoolGpuHandle nextHandle =
                            new PoolGpuHandle(
                                    oldHandle.imageHandle(),
                                    oldHandle.imageViewHandle(),
                                    newSampler,
                                    oldHandle.layerCapacity(),
                                    oldHandle.mipLevels());
                    state.gpuHandle = nextHandle;
                    schedulePublishDescriptor(kind, state.poolId, nextHandle);
                    updated++;
                }
            }
        }
        return updated;
    }

    /** Retires all active Tier A pools for deferred cleanup on resource-pack reload. */
    public synchronized void resetOnResourceReload(long frameIndex) {
        this.currentFrameIndex = Math.max(0L, frameIndex);
        for (PoolState pool : poolsByKind.get(PoolKind.COLOR)) {
            backend.retirePool(pool.gpuHandle, this.currentFrameIndex);
        }
        for (PoolState pool : poolsByKind.get(PoolKind.ALPHA)) {
            backend.retirePool(pool.gpuHandle, this.currentFrameIndex);
        }
        poolsByKey.clear();
        poolsByKind.get(PoolKind.COLOR).clear();
        poolsByKind.get(PoolKind.ALPHA).clear();
    }

    private void schedulePublishDescriptor(PoolKind kind, int poolId, PoolGpuHandle handle) {
        backend.scheduleDescriptorPublish(
                kind, poolId, handle, () -> publishDescriptor(kind, poolId, handle));
    }

    private void publishDescriptor(PoolKind kind, int poolId, PoolGpuHandle handle) {
        if (kind == PoolKind.COLOR) {
            bindlessRegistry.registerOrUpdateColorArrayPool(
                    poolId, handle.imageViewHandle(), handle.samplerHandle());
        } else {
            bindlessRegistry.registerOrUpdateAlphaArrayPool(
                    poolId, handle.imageViewHandle(), handle.samplerHandle());
        }
    }

    private static int tryAllocateFromFreeSpans(PoolState pool, int layerCount) {
        for (int i = 0; i < pool.freeSpans.size(); i++) {
            FreeSpan span = pool.freeSpans.get(i);
            if (span.length() >= layerCount) {
                int start = span.start();
                if (span.length() == layerCount) {
                    pool.freeSpans.remove(i);
                } else {
                    pool.freeSpans.set(
                            i, new FreeSpan(start + layerCount, span.length() - layerCount));
                }
                return start;
            }
        }
        return -1;
    }

    private static void coalesceFreeSpans(List<FreeSpan> spans) {
        if (spans.size() <= 1) {
            return;
        }
        spans.sort(Comparator.comparingInt(FreeSpan::start));
        int write = 0;
        for (int read = 1; read < spans.size(); read++) {
            FreeSpan prev = spans.get(write);
            FreeSpan cur = spans.get(read);
            if (prev.start() + prev.length() == cur.start()) {
                spans.set(write, new FreeSpan(prev.start(), prev.length() + cur.length()));
            } else {
                write++;
                spans.set(write, cur);
            }
        }
        while (spans.size() > write + 1) {
            spans.removeLast();
        }
    }

    private static int nextPowerOfTwo(int value) {
        int n = Integer.highestOneBit(Math.max(1, value) - 1) << 1;
        return Math.max(1, n);
    }
}
