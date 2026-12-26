package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.rendergraph.RuntimeResourceStateTracker;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import java.util.Arrays;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;

/**
 * Package-private, pre-allocated, {@code slotCount}-parameterized flat primitive-array table
 * holding all Vulkan buffer, image, sampler, layout, and subresource handles for a single frame or
 * sub-frame recording pass.
 *
 * <p>Implements {@link RuntimeResourceStateTracker.ResourceHandleTable} directly by {@code int
 * slot} with zero per-frame heap allocation and tracks explicit {@code populatedMask} / {@code
 * absentMask} bitsets (up to 64 slots) to fail fast on unpopulated or erroneously absent required
 * slots before GPU submission.
 */
final class FrameResourceTable implements RuntimeResourceStateTracker.ResourceHandleTable {

    static final long ALL_ENGINE_SLOTS_MASK =
            EngineGraphResource.COUNT == Long.SIZE ? -1L : (1L << EngineGraphResource.COUNT) - 1L;

    private static final EngineGraphResource[] RESOURCES = EngineGraphResource.values();

    private final int slotCount;
    private final long[] bufferHandles;
    private final long[] barrierHandles;
    private final long[] imageViews;
    private final long[] samplers;
    private final int[] imageLayouts;
    private final int[] mipLevels;
    private final int[] aspectMasks;
    private long[] hizMipViews;
    private long populatedMask;
    private long absentMask;

    FrameResourceTable(int slotCount) {
        if (slotCount < EngineGraphResource.COUNT || slotCount > Long.SIZE) {
            throw new IllegalArgumentException(
                    "slotCount must be in ["
                            + EngineGraphResource.COUNT
                            + ", "
                            + Long.SIZE
                            + "], got "
                            + slotCount);
        }
        this.slotCount = slotCount;
        this.bufferHandles = new long[slotCount];
        this.barrierHandles = new long[slotCount];
        this.imageViews = new long[slotCount];
        this.samplers = new long[slotCount];
        this.imageLayouts = new int[slotCount];
        this.mipLevels = new int[slotCount];
        this.aspectMasks = new int[slotCount];
        Arrays.fill(this.mipLevels, 1);
        Arrays.fill(this.aspectMasks, VK10.VK_IMAGE_ASPECT_COLOR_BIT);
    }

    int slotCount() {
        return slotCount;
    }

    long populatedMask() {
        return populatedMask;
    }

    long absentMask() {
        return absentMask;
    }

    boolean isPopulated(EngineGraphResource res) {
        return (populatedMask & (1L << res.ordinal())) != 0L;
    }

    boolean isAbsent(EngineGraphResource res) {
        return (absentMask & (1L << res.ordinal())) != 0L;
    }

    void resetMasks() {
        hizMipViews = null;
        populatedMask = 0L;
        absentMask = 0L;
    }

    void reset() {
        Arrays.fill(bufferHandles, 0L);
        Arrays.fill(barrierHandles, 0L);
        Arrays.fill(imageViews, 0L);
        Arrays.fill(samplers, 0L);
        Arrays.fill(imageLayouts, VK10.VK_IMAGE_LAYOUT_UNDEFINED);
        Arrays.fill(mipLevels, 1);
        Arrays.fill(aspectMasks, VK10.VK_IMAGE_ASPECT_COLOR_BIT);
        hizMipViews = null;
        populatedMask = 0L;
        absentMask = 0L;
    }

    void bindBuffer(EngineGraphResource res, long handle) {
        bindBuffer(res, handle, handle);
    }

    void bindBuffer(EngineGraphResource res, long descriptorHandle, long barrierHandle) {
        Objects.requireNonNull(res, "res");
        if (descriptorHandle == 0L) {
            throw new IllegalArgumentException(
                    "Silent 0L buffer binding forbidden for "
                            + res
                            + "; use absent(res) or fallback handle");
        }
        int ord = res.ordinal();
        long bit = 1L << ord;
        bufferHandles[ord] = descriptorHandle;
        barrierHandles[ord] = barrierHandle;
        if (imageViews[ord] != 0L) {
            imageViews[ord] = 0L;
            samplers[ord] = 0L;
            imageLayouts[ord] = VK10.VK_IMAGE_LAYOUT_UNDEFINED;
            mipLevels[ord] = 1;
            aspectMasks[ord] = VK10.VK_IMAGE_ASPECT_COLOR_BIT;
        }
        populatedMask |= bit;
        absentMask &= ~bit;
    }

    void bindImage(
            EngineGraphResource res,
            long vkImage,
            long imageView,
            long sampler,
            int layout,
            int mips,
            int aspectMask) {
        Objects.requireNonNull(res, "res");
        if (imageView == 0L) {
            throw new IllegalArgumentException(
                    "Silent 0L imageView binding forbidden for "
                            + res
                            + "; use absent(res) or bindFallbackImage");
        }
        int ord = res.ordinal();
        long bit = 1L << ord;
        bufferHandles[ord] = 0L;
        barrierHandles[ord] = vkImage;
        imageViews[ord] = imageView;
        samplers[ord] = sampler;
        imageLayouts[ord] = layout;
        mipLevels[ord] = Math.max(1, mips);
        aspectMasks[ord] = aspectMask;
        populatedMask |= bit;
        absentMask &= ~bit;
    }

    void bindFallbackImage(EngineGraphResource res, long imageView, long sampler, int layout) {
        bindImage(res, 0L, imageView, sampler, layout, 1, VK10.VK_IMAGE_ASPECT_COLOR_BIT);
    }

    void bindHiZPyramid(long vkImage, long fullView, long[] mipViews, long sampler, int mips) {
        bindImage(
                EngineGraphResource.HIZ_PYRAMID,
                vkImage,
                fullView,
                sampler,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                mips,
                VK10.VK_IMAGE_ASPECT_COLOR_BIT);
        this.hizMipViews = mipViews;
    }

    void absent(EngineGraphResource res) {
        Objects.requireNonNull(res, "res");
        int ord = res.ordinal();
        long bit = 1L << ord;
        bufferHandles[ord] = 0L;
        barrierHandles[ord] = 0L;
        imageViews[ord] = 0L;
        samplers[ord] = 0L;
        imageLayouts[ord] = VK10.VK_IMAGE_LAYOUT_UNDEFINED;
        mipLevels[ord] = 1;
        aspectMasks[ord] = VK10.VK_IMAGE_ASPECT_COLOR_BIT;
        if (res == EngineGraphResource.HIZ_PYRAMID) {
            hizMipViews = null;
        }
        populatedMask |= bit;
        absentMask |= bit;
    }

    void validateAllEngineSlotsPopulated() {
        long missing = ALL_ENGINE_SLOTS_MASK & ~populatedMask;
        if (missing != 0L) {
            throw new IllegalStateException(
                    "Unpopulated EngineGraphResource slot(s): " + formatMaskNames(missing));
        }
    }

    void validateRequired(long requiredMask) {
        long missing = requiredMask & ~populatedMask;
        if (missing != 0L) {
            throw new IllegalStateException(
                    "Unpopulated required EngineGraphResource slot(s): "
                            + formatMaskNames(missing));
        }
        long requiredAbsent = requiredMask & absentMask;
        if (requiredAbsent != 0L) {
            throw new IllegalStateException(
                    "Required EngineGraphResource slot(s) marked absent: "
                            + formatMaskNames(requiredAbsent));
        }
    }

    long bufferHandle(int slot) {
        return bufferHandles[slot];
    }

    long imageView(int slot) {
        return imageViews[slot];
    }

    long sampler(int slot) {
        return samplers[slot];
    }

    int imageLayout(int slot) {
        return imageLayouts[slot];
    }

    long hiZMipView(int mip) {
        if (hizMipViews == null || hizMipViews.length == 0) {
            throw new IllegalStateException("HIZ_PYRAMID mipViews are not populated");
        }
        int clamped = Math.clamp(mip, 0, hizMipViews.length - 1);
        return hizMipViews[clamped];
    }

    @Override
    public long handle(int resourceOrdinal) {
        return barrierHandles[resourceOrdinal];
    }

    @Override
    public int mipLevels(int resourceOrdinal) {
        return mipLevels[resourceOrdinal];
    }

    @Override
    public int aspectMask(int resourceOrdinal) {
        return aspectMasks[resourceOrdinal];
    }

    private static String formatMaskNames(long mask) {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        long rem = mask;
        while (rem != 0L) {
            int bit = Long.numberOfTrailingZeros(rem);
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append(bit < RESOURCES.length ? RESOURCES[bit].name() : ("SLOT_" + bit));
            rem &= rem - 1L;
        }
        sb.append(']');
        return sb.toString();
    }
}
