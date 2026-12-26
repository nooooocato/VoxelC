package dev.voxelc.core.rendergraph;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.core.rendergraph.resource.ResourceKind;
import java.util.Arrays;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

/**
 * Zero-allocation flat ordinal-indexed GPU resource state tracker driving runtime Synchronization2
 * barriers and image layout transitions in {@link RenderGraphExecutor}.
 *
 * <p>Unlike static {@link BarrierPlanner}, this tracker records only passes that actually execute,
 * preventing RAR-elision races and {@code VUID-VkImageMemoryBarrier2-oldLayout-01197} errors when
 * passes are conditionally skipped at runtime.
 */
public final class RuntimeResourceStateTracker {

    /** Zero-allocation handle lookup table keyed by {@link EngineGraphResource#ordinal()}. */
    public interface ResourceHandleTable {
        long handle(int resourceOrdinal);

        int mipLevels(int resourceOrdinal);

        int aspectMask(int resourceOrdinal);
    }

    private static final int VIS_ORD = EngineGraphResource.VIS_BUFFER.ordinal();
    private static final byte FLAG_BUFFER = 1 << 0;
    private static final byte FLAG_PERSISTENT_IMAGE = 1 << 1;
    private static final byte FLAG_INDIRECT_ARGS = 1 << 2;
    private static final byte FLAG_UNIFORM_BUFFER = 1 << 3;

    private static final byte[] ENGINE_SLOT_FLAGS = buildEngineSlotFlags();

    private static byte[] buildEngineSlotFlags() {
        EngineGraphResource[] resources = EngineGraphResource.values();
        byte[] flags = new byte[resources.length];
        for (int i = 0; i < resources.length; i++) {
            EngineGraphResource res = resources[i];
            byte f = 0;
            if (res.kind() == ResourceKind.BUFFER) {
                f |= FLAG_BUFFER;
            }
            if (res.storageClass() == EngineGraphResource.StorageClass.VIEWPORT_IMAGE) {
                f |= FLAG_PERSISTENT_IMAGE;
            }
            if (res == EngineGraphResource.INDIRECT_ARGS) {
                f |= FLAG_INDIRECT_ARGS;
            }
            if ((res.vkBufferUsageFlags() & VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT) != 0) {
                f |= FLAG_UNIFORM_BUFFER;
            }
            flags[i] = f;
        }
        return flags;
    }

    private final int slotCount;
    private final byte[] slotFlags;
    private final long[] stageMask;
    private final long[] accessMask;
    private final int[] imageLayout;
    private final boolean[] wasWrite;
    private final boolean[] known;
    private final ResourceAccessMode[] concurrentMode;

    // 2-slot handle-keyed shadow state for ping-ponged visBufferRing (0 B per-frame allocation)
    private final long[] visSlotHandle = new long[2];
    private final long[] visSlotStage = new long[2];
    private final long[] visSlotAccess = new long[2];
    private final boolean[] visSlotWasWrite = new boolean[2];
    private final boolean[] visSlotKnown = new boolean[2];
    private final ResourceAccessMode[] visSlotConcurrentMode = new ResourceAccessMode[2];
    private long activeVisHandle;
    private int nextVisEvictSlot;

    // Pre-allocated barrier scratch arrays (zero per-frame heap allocation)
    private final long[] bufHandles;
    private final long[] bufSrcStage;
    private final long[] bufSrcAccess;
    private final long[] bufDstStage;
    private final long[] bufDstAccess;

    private final long[] imgHandles;
    private final long[] imgSrcStage;
    private final long[] imgSrcAccess;
    private final long[] imgDstStage;
    private final long[] imgDstAccess;
    private final int[] imgOldLayout;
    private final int[] imgNewLayout;
    private final int[] imgMipLevels;
    private final int[] imgAspectMasks;

    /** Creates a state tracker sized for all built-in {@link EngineGraphResource} slots. */
    public RuntimeResourceStateTracker() {
        this(EngineGraphResource.COUNT);
    }

    /**
     * Creates a state tracker supporting {@code slotCount} flat ordinal slots ({@code [0,
     * EngineGraphResource.COUNT)} pre-baked from engine metadata; remaining dynamic slots
     * configurable via {@link #configureDynamicSlot(int, boolean, boolean)}).
     */
    public RuntimeResourceStateTracker(int slotCount) {
        if (slotCount < EngineGraphResource.COUNT) {
            throw new IllegalArgumentException(
                    "slotCount must be >= EngineGraphResource.COUNT ("
                            + EngineGraphResource.COUNT
                            + "), got "
                            + slotCount);
        }
        this.slotCount = slotCount;
        this.slotFlags = new byte[slotCount];
        System.arraycopy(ENGINE_SLOT_FLAGS, 0, this.slotFlags, 0, ENGINE_SLOT_FLAGS.length);

        this.stageMask = new long[slotCount];
        this.accessMask = new long[slotCount];
        this.imageLayout = new int[slotCount];
        this.wasWrite = new boolean[slotCount];
        this.known = new boolean[slotCount];
        this.concurrentMode = new ResourceAccessMode[slotCount];

        this.bufHandles = new long[slotCount];
        this.bufSrcStage = new long[slotCount];
        this.bufSrcAccess = new long[slotCount];
        this.bufDstStage = new long[slotCount];
        this.bufDstAccess = new long[slotCount];

        this.imgHandles = new long[slotCount];
        this.imgSrcStage = new long[slotCount];
        this.imgSrcAccess = new long[slotCount];
        this.imgDstStage = new long[slotCount];
        this.imgDstAccess = new long[slotCount];
        this.imgOldLayout = new int[slotCount];
        this.imgNewLayout = new int[slotCount];
        this.imgMipLevels = new int[slotCount];
        this.imgAspectMasks = new int[slotCount];
    }

    /**
     * @return total tracked slot count (built-in plus any dynamic slots).
     */
    public int slotCount() {
        return slotCount;
    }

    /** Configures metadata flags for a dynamic slot {@code >= EngineGraphResource.COUNT}. */
    public void configureDynamicSlot(int slot, boolean isBuffer, boolean isUniformBuffer) {
        if (slot < EngineGraphResource.COUNT || slot >= slotCount) {
            throw new IllegalArgumentException(
                    "Dynamic slot must be in ["
                            + EngineGraphResource.COUNT
                            + ", "
                            + slotCount
                            + "), got "
                            + slot);
        }
        byte f = 0;
        if (isBuffer) {
            f |= FLAG_BUFFER;
            if (isUniformBuffer) {
                f |= FLAG_UNIFORM_BUFFER;
            }
        }
        slotFlags[slot] = f;
    }

    /**
     * Resets transient per-frame image states while preserving persistent viewport images ({@code
     * hiz_pyramid}, {@code uCloudLayer}) and shared GPU buffer states when {@code
     * preservePersistentState} is {@code true} (Frame {@code N >= 1}), so Frame {@code N}'s {@code
     * world_pre_transfer} and {@code world_clear} emit exact inter-frame Sync2 WAR/WAW barriers
     * against Frame {@code N - 1}'s in-flight compute passes.
     */
    public void beginFrame(boolean preservePersistentState) {
        if (!preservePersistentState) {
            clearVisRingSlots();
        }
        for (int i = 0; i < slotCount; i++) {
            if (preservePersistentState && known[i]) {
                byte flags = slotFlags[i];
                boolean keepPersistentImg = (flags & FLAG_PERSISTENT_IMAGE) != 0;
                boolean keepBuffer = (flags & FLAG_BUFFER) != 0;
                if (keepPersistentImg || keepBuffer) {
                    continue;
                }
            }
            clearSlot(i);
        }
    }

    /**
     * Resets transient image states for a same-command-buffer sub-frame (such as First-Person Hand
     * recorded immediately after World) while preserving persistent viewport images ({@code
     * hiz_pyramid}, {@code uCloudLayer}) and all shared GPU buffer states. Call {@link
     * #selectVisBufferHandle(long)} immediately after to park/load the active {@code visBufferRing}
     * handle slot with zero false intra-frame World -&gt; Hand dependency.
     */
    public void beginSubFramePreservingBuffers() {
        for (int i = 0; i < slotCount; i++) {
            byte flags = slotFlags[i];
            boolean keepBuffer = (flags & FLAG_BUFFER) != 0;
            boolean keepPersistentImg = (flags & FLAG_PERSISTENT_IMAGE) != 0 && known[i];
            if (keepBuffer || keepPersistentImg) {
                continue;
            }
            clearSlot(i);
        }
    }

    /**
     * Parks the previously active {@code VIS_BUFFER} handle's Sync2 state into its 2-slot shadow
     * entry and loads the tracked state for {@code nextVisHandle} (clearing {@code VIS_BUFFER} only
     * if {@code nextVisHandle} is unseen, such as first use of {@code Prev} or post-resize
     * handles).
     */
    public void selectVisBufferHandle(long nextVisHandle) {
        if (activeVisHandle != 0L && known[VIS_ORD]) {
            parkActiveVisSlot();
        }
        if (nextVisHandle != 0L && nextVisHandle == activeVisHandle) {
            return;
        }
        activeVisHandle = nextVisHandle;
        if (nextVisHandle != 0L) {
            for (int s = 0; s < 2; s++) {
                if (visSlotHandle[s] == nextVisHandle && visSlotKnown[s]) {
                    stageMask[VIS_ORD] = visSlotStage[s];
                    accessMask[VIS_ORD] = visSlotAccess[s];
                    wasWrite[VIS_ORD] = visSlotWasWrite[s];
                    known[VIS_ORD] = true;
                    concurrentMode[VIS_ORD] = visSlotConcurrentMode[s];
                    return;
                }
            }
        }
        clearSlot(VIS_ORD);
    }

    private void parkActiveVisSlot() {
        int dst = -1;
        for (int s = 0; s < 2; s++) {
            if (visSlotHandle[s] == activeVisHandle) {
                dst = s;
                break;
            }
            if (dst < 0 && visSlotHandle[s] == 0L) {
                dst = s;
            }
        }
        if (dst < 0) {
            dst = nextVisEvictSlot;
            nextVisEvictSlot ^= 1;
        }
        visSlotHandle[dst] = activeVisHandle;
        visSlotStage[dst] = stageMask[VIS_ORD];
        visSlotAccess[dst] = accessMask[VIS_ORD];
        visSlotWasWrite[dst] = wasWrite[VIS_ORD];
        visSlotKnown[dst] = known[VIS_ORD];
        visSlotConcurrentMode[dst] = concurrentMode[VIS_ORD];
    }

    private void clearSlot(int i) {
        stageMask[i] = 0L;
        accessMask[i] = 0L;
        imageLayout[i] = VK10.VK_IMAGE_LAYOUT_UNDEFINED;
        wasWrite[i] = false;
        known[i] = false;
        concurrentMode[i] = null;
    }

    private void clearVisRingSlots() {
        Arrays.fill(visSlotHandle, 0L);
        Arrays.fill(visSlotStage, 0L);
        Arrays.fill(visSlotAccess, 0L);
        Arrays.fill(visSlotWasWrite, false);
        Arrays.fill(visSlotKnown, false);
        Arrays.fill(visSlotConcurrentMode, null);
        activeVisHandle = 0L;
        nextVisEvictSlot = 0;
    }

    /**
     * Emits a consolidated Sync2 barrier synchronizing prior GPU accesses on buffer resources in
     * {@code resOrdinals} before a {@code TRANSFER_WRITE} pre-transfer pass (e.g. World -&gt; Hand
     * intra-command-buffer {@code vkCmdFillBuffer}/{@code vkCmdUpdateBuffer} hazard protection).
     */
    public boolean prepareBuffersForTransferWrite(
            RenderGraphCommandSink sink,
            ResourceHandleTable handles,
            int[] resOrdinals,
            int usageCount) {
        int bufCount = 0;
        for (int i = 0; i < usageCount; i++) {
            int ord = resOrdinals[i];
            if ((slotFlags[ord] & FLAG_BUFFER) == 0 || !known[ord]) {
                continue;
            }
            long handle = handles.handle(ord);
            if (handle != 0L) {
                bufHandles[bufCount] = handle;
                bufSrcStage[bufCount] =
                        stageMask[ord] != 0L
                                ? stageMask[ord]
                                : VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT;
                bufSrcAccess[bufCount] = wasWrite[ord] ? accessMask[ord] : 0L;
                bufDstStage[bufCount] = VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT;
                bufDstAccess[bufCount] = VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT;
                bufCount++;
            }
        }
        if (bufCount == 0) {
            return false;
        }
        sink.emitSync2Barriers(
                bufCount,
                bufHandles,
                bufSrcStage,
                bufSrcAccess,
                bufDstStage,
                bufDstAccess,
                0,
                imgHandles,
                imgSrcStage,
                imgSrcAccess,
                imgDstStage,
                imgDstAccess,
                imgOldLayout,
                imgNewLayout,
                imgMipLevels,
                imgAspectMasks);
        return true;
    }

    /** Clears all tracked state across every resource (e.g. after viewport reallocation). */
    public void resetAll() {
        Arrays.fill(stageMask, 0L);
        Arrays.fill(accessMask, 0L);
        Arrays.fill(imageLayout, VK10.VK_IMAGE_LAYOUT_UNDEFINED);
        Arrays.fill(wasWrite, false);
        Arrays.fill(known, false);
        Arrays.fill(concurrentMode, null);
        clearVisRingSlots();
    }

    /** Primes the current known GPU state of an external/imported or persistent image. */
    public void primeImage(
            EngineGraphResource res,
            long initialStage,
            long initialAccess,
            int initialLayout,
            boolean initialWasWrite) {
        int ord = res.ordinal();
        stageMask[ord] = initialStage;
        accessMask[ord] = initialAccess;
        imageLayout[ord] = initialLayout;
        wasWrite[ord] = initialWasWrite;
        known[ord] = initialLayout != VK10.VK_IMAGE_LAYOUT_UNDEFINED;
        concurrentMode[ord] = null;
    }

    /** Returns the current tracked {@code VkImageLayout} of {@code res}. */
    public int currentImageLayout(EngineGraphResource res) {
        return imageLayout[res.ordinal()];
    }

    /** Returns {@code true} if {@code res} has a known tracked GPU state in the current frame. */
    public boolean isKnown(EngineGraphResource res) {
        return known[res.ordinal()];
    }

    /** Returns the current tracked Sync2 pipeline stage mask of {@code res}. */
    public long currentStageMask(EngineGraphResource res) {
        return stageMask[res.ordinal()];
    }

    /** Returns the current tracked Sync2 access mask of {@code res}. */
    public long currentAccessMask(EngineGraphResource res) {
        return accessMask[res.ordinal()];
    }

    /** Returns {@code true} if the last tracked operation on {@code res} was a write. */
    public boolean wasWrite(EngineGraphResource res) {
        return wasWrite[res.ordinal()];
    }

    /**
     * Emits a cold-path Sync2 buffer barrier via {@code sink} making prior writes visible to {@code
     * TRANSFER_READ} while preserving write-visibility tracking for subsequent compute readers and
     * recording {@code TRANSFER_BIT} in {@code stageMask} so future writers synchronize WAR.
     */
    public boolean emitBufferReadbackPreBarrier(
            RenderGraphCommandSink sink, ResourceHandleTable handles, EngineGraphResource res) {
        int ord = res.ordinal();
        long handle = handles.handle(ord);
        if (handle == 0L) {
            return false;
        }
        if (known[ord]) {
            bufHandles[0] = handle;
            long priorStage =
                    stageMask[ord] != 0L
                            ? stageMask[ord]
                            : VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT;
            bufSrcStage[0] =
                    priorStage
                            | VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT
                            | VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT;
            bufSrcAccess[0] =
                    wasWrite[ord]
                            ? accessMask[ord]
                            : (VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT
                                    | VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT);
            bufDstStage[0] = VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT;
            bufDstAccess[0] = VK13.VK_ACCESS_2_TRANSFER_READ_BIT;
            sink.emitSync2Barriers(
                    1,
                    bufHandles,
                    bufSrcStage,
                    bufSrcAccess,
                    bufDstStage,
                    bufDstAccess,
                    0,
                    imgHandles,
                    imgSrcStage,
                    imgSrcAccess,
                    imgDstStage,
                    imgDstAccess,
                    imgOldLayout,
                    imgNewLayout,
                    imgMipLevels,
                    imgAspectMasks);
            stageMask[ord] |= VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT;
            concurrentMode[ord] = null;
            return true;
        }
        stageMask[ord] |= VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT;
        accessMask[ord] |= VK13.VK_ACCESS_2_TRANSFER_READ_BIT;
        known[ord] = true;
        concurrentMode[ord] = null;
        return false;
    }

    /**
     * Transitions a known image from its live tracked layout to {@code
     * VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL} via {@code sink} for cold-path readback. Returns the
     * original layout (or {@code VK_IMAGE_LAYOUT_UNDEFINED} if the image is not yet initialized and
     * must be skipped).
     */
    public int emitImageReadbackPreBarrier(
            RenderGraphCommandSink sink, ResourceHandleTable handles, EngineGraphResource res) {
        int ord = res.ordinal();
        long handle = handles.handle(ord);
        int prevLayout = known[ord] ? imageLayout[ord] : VK10.VK_IMAGE_LAYOUT_UNDEFINED;
        if (handle == 0L || prevLayout == VK10.VK_IMAGE_LAYOUT_UNDEFINED) {
            return VK10.VK_IMAGE_LAYOUT_UNDEFINED;
        }
        imgHandles[0] = handle;
        imgSrcStage[0] =
                stageMask[ord] != 0L ? stageMask[ord] : VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT;
        imgSrcAccess[0] = wasWrite[ord] ? accessMask[ord] : 0L;
        imgDstStage[0] = VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT;
        imgDstAccess[0] = VK13.VK_ACCESS_2_TRANSFER_READ_BIT;
        imgOldLayout[0] = prevLayout;
        imgNewLayout[0] = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        imgMipLevels[0] = handles.mipLevels(ord);
        imgAspectMasks[0] = handles.aspectMask(ord);
        sink.emitSync2Barriers(
                0,
                bufHandles,
                bufSrcStage,
                bufSrcAccess,
                bufDstStage,
                bufDstAccess,
                1,
                imgHandles,
                imgSrcStage,
                imgSrcAccess,
                imgDstStage,
                imgDstAccess,
                imgOldLayout,
                imgNewLayout,
                imgMipLevels,
                imgAspectMasks);
        imageLayout[ord] = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        return prevLayout;
    }

    /**
     * Restores an image from {@code VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL} back to {@code
     * prevLayout} strictly via {@code sink} and restores its tracked stage/access/write state.
     */
    public void restoreImageAfterReadback(
            RenderGraphCommandSink sink,
            ResourceHandleTable handles,
            EngineGraphResource res,
            int prevLayout,
            long prevStage,
            long prevAccess,
            boolean prevWasWrite) {
        restoreImageAfterReadback(
                sink, handles, res, prevLayout, prevStage, prevAccess, prevWasWrite, false);
    }

    /**
     * Restores an image from {@code VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL}; when {@code
     * tailFragmentOnly} is {@code true} (frame-tail burst readback), narrows {@code
     * SHADER_READ_ONLY_OPTIMAL} restores to {@code FRAGMENT_SHADER_BIT} and {@code GENERAL}
     * restores to {@code COMPUTE_SHADER_BIT} to avoid {@code ALL_COMMANDS_BIT} stalls.
     */
    public void restoreImageAfterReadback(
            RenderGraphCommandSink sink,
            ResourceHandleTable handles,
            EngineGraphResource res,
            int prevLayout,
            long prevStage,
            long prevAccess,
            boolean prevWasWrite,
            boolean tailFragmentOnly) {
        int ord = res.ordinal();
        long handle = handles.handle(ord);
        if (handle == 0L || prevLayout == VK10.VK_IMAGE_LAYOUT_UNDEFINED) {
            return;
        }
        boolean invalidDstStage =
                prevStage == 0L
                        || prevStage == VK13.VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT
                        || prevStage == VK13.VK_PIPELINE_STAGE_2_BOTTOM_OF_PIPE_BIT;
        long safeDstStage;
        long safeDstAccess;
        if (tailFragmentOnly && prevLayout == VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
            safeDstStage = VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT;
            safeDstAccess = VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT;
        } else if (tailFragmentOnly) {
            safeDstStage = VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT;
            safeDstAccess =
                    VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT
                            | VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
                            | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT;
        } else {
            safeDstStage =
                    invalidDstStage
                            ? VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT
                            : (prevStage | VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT);
            safeDstAccess = VK13.VK_ACCESS_2_MEMORY_READ_BIT | VK13.VK_ACCESS_2_MEMORY_WRITE_BIT;
        }
        imgHandles[0] = handle;
        imgSrcStage[0] = VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT;
        imgSrcAccess[0] = 0L;
        imgDstStage[0] = safeDstStage;
        imgDstAccess[0] = safeDstAccess;
        imgOldLayout[0] = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        imgNewLayout[0] = prevLayout;
        imgMipLevels[0] = handles.mipLevels(ord);
        imgAspectMasks[0] = handles.aspectMask(ord);
        sink.emitSync2Barriers(
                0,
                bufHandles,
                bufSrcStage,
                bufSrcAccess,
                bufDstStage,
                bufDstAccess,
                1,
                imgHandles,
                imgSrcStage,
                imgSrcAccess,
                imgDstStage,
                imgDstAccess,
                imgOldLayout,
                imgNewLayout,
                imgMipLevels,
                imgAspectMasks);
        imageLayout[ord] = prevLayout;
        stageMask[ord] =
                tailFragmentOnly
                        ? safeDstStage
                        : (invalidDstStage ? VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT : prevStage);
        accessMask[ord] = tailFragmentOnly ? safeDstAccess : prevAccess;
        wasWrite[ord] = prevWasWrite;
        known[ord] = true;
        concurrentMode[ord] = null;
    }

    /**
     * Evaluates barriers required before a pass with flat pre-coalesced usages and emits them via
     * {@code sink} using zero heap allocations.
     */
    public boolean prepareAndEmit(
            RenderGraphCommandSink sink,
            ResourceHandleTable handles,
            int[] resOrdinals,
            ResourceAccessMode[] modes,
            int usageCount) {
        int bufCount = 0;
        int imgCount = 0;

        for (int i = 0; i < usageCount; i++) {
            int ord = resOrdinals[i];
            ResourceAccessMode mode = modes[i];
            long handle = handles.handle(ord);

            if ((slotFlags[ord] & FLAG_BUFFER) != 0) {
                if (ord == VIS_ORD && handle != 0L && activeVisHandle == 0L) {
                    activeVisHandle = handle;
                }
                if (known[ord] && handle != 0L) {
                    boolean rar = !wasWrite[ord] && !mode.isWrite();
                    boolean sameConcurrent =
                            concurrentMode[ord] != null && concurrentMode[ord] == mode;
                    if (!rar && !sameConcurrent) {
                        bufHandles[bufCount] = handle;
                        bufSrcStage[bufCount] = stageMask[ord];
                        bufSrcAccess[bufCount] = wasWrite[ord] ? accessMask[ord] : 0L;
                        bufDstStage[bufCount] = mode.stageMask();
                        bufDstAccess[bufCount] = mode.accessMask();
                        bufCount++;
                    }
                }
                updateBufferState(ord, mode);
            } else {
                int targetLayout = mode.imageLayout();
                int prevLayout = known[ord] ? imageLayout[ord] : VK10.VK_IMAGE_LAYOUT_UNDEFINED;
                boolean layoutChanged = prevLayout != targetLayout;
                boolean rar = known[ord] && !layoutChanged && !wasWrite[ord] && !mode.isWrite();
                boolean sameConcurrent =
                        known[ord]
                                && !layoutChanged
                                && concurrentMode[ord] != null
                                && concurrentMode[ord] == mode;

                if ((!known[ord] || layoutChanged || (!rar && !sameConcurrent)) && handle != 0L) {
                    imgHandles[imgCount] = handle;
                    imgSrcStage[imgCount] =
                            known[ord] ? stageMask[ord] : VK13.VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT;
                    imgSrcAccess[imgCount] = (known[ord] && wasWrite[ord]) ? accessMask[ord] : 0L;
                    imgDstStage[imgCount] = mode.stageMask();
                    imgDstAccess[imgCount] = mode.accessMask();
                    imgOldLayout[imgCount] = prevLayout;
                    imgNewLayout[imgCount] = targetLayout;
                    imgMipLevels[imgCount] = handles.mipLevels(ord);
                    imgAspectMasks[imgCount] = handles.aspectMask(ord);
                    imgCount++;
                }
                updateImageState(ord, mode, targetLayout);
            }
        }

        if (bufCount == 0 && imgCount == 0) {
            return false;
        }
        sink.emitSync2Barriers(
                bufCount,
                bufHandles,
                bufSrcStage,
                bufSrcAccess,
                bufDstStage,
                bufDstAccess,
                imgCount,
                imgHandles,
                imgSrcStage,
                imgSrcAccess,
                imgDstStage,
                imgDstAccess,
                imgOldLayout,
                imgNewLayout,
                imgMipLevels,
                imgAspectMasks);
        return true;
    }

    /**
     * Records a host/transfer buffer write for consolidated {@link
     * #publishTransferBuffersToCompute} sync.
     */
    public void recordTransferBufferWrite(int ord) {
        if ((slotFlags[ord] & FLAG_BUFFER) != 0) {
            stageMask[ord] = VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT;
            accessMask[ord] = VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT;
            wasWrite[ord] = true;
            known[ord] = true;
            concurrentMode[ord] = null;
        }
    }

    /**
     * Emits a single consolidated {@code TRANSFER -> COMPUTE} barrier for all buffers written
     * during a pre-frame {@code TRANSFER} pass so downstream concurrent setup passes need zero
     * transfer barriers.
     */
    public boolean publishTransferBuffersToCompute(
            RenderGraphCommandSink sink, ResourceHandleTable handles) {
        int bufCount = 0;
        for (int ord = 0; ord < slotCount; ord++) {
            byte flags = slotFlags[ord];
            if ((flags & FLAG_BUFFER) != 0
                    && known[ord]
                    && wasWrite[ord]
                    && (stageMask[ord] & VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT) != 0L) {
                boolean isIndirect = (flags & FLAG_INDIRECT_ARGS) != 0;
                boolean isUniformCapable = (flags & FLAG_UNIFORM_BUFFER) != 0;
                long uniformReadBit = isUniformCapable ? VK13.VK_ACCESS_2_UNIFORM_READ_BIT : 0L;
                long dstStage =
                        isIndirect
                                ? VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT
                                        | VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT
                                : VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT;
                long dstAccess =
                        (isIndirect
                                        ? VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT
                                                | VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
                                                | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT
                                        : VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
                                                | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT)
                                | uniformReadBit;
                long handle = handles.handle(ord);
                if (handle != 0L) {
                    bufHandles[bufCount] = handle;
                    bufSrcStage[bufCount] = stageMask[ord];
                    bufSrcAccess[bufCount] = accessMask[ord];
                    bufDstStage[bufCount] = dstStage;
                    bufDstAccess[bufCount] = dstAccess;
                    bufCount++;
                }
                stageMask[ord] = dstStage;
                accessMask[ord] =
                        (isIndirect
                                        ? VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT
                                                | VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
                                        : VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT)
                                | uniformReadBit;
                wasWrite[ord] = false;
                concurrentMode[ord] = null;
            }
        }
        if (bufCount == 0) {
            return false;
        }
        sink.emitSync2Barriers(
                bufCount,
                bufHandles,
                bufSrcStage,
                bufSrcAccess,
                bufDstStage,
                bufDstAccess,
                0,
                imgHandles,
                imgSrcStage,
                imgSrcAccess,
                imgDstStage,
                imgDstAccess,
                imgOldLayout,
                imgNewLayout,
                imgMipLevels,
                imgAspectMasks);
        return true;
    }

    /**
     * Explicitly transitions an image resource from its currently tracked layout to {@code
     * dstLayout}.
     */
    public boolean transitionImage(
            RenderGraphCommandSink sink,
            ResourceHandleTable handles,
            EngineGraphResource res,
            long dstStage,
            long dstAccess,
            int dstLayout,
            boolean dstWrites) {
        int imgCount =
                appendImageTransition(handles, res, dstStage, dstAccess, dstLayout, dstWrites, 0);
        if (imgCount == 0) {
            return false;
        }
        sink.emitSync2Barriers(
                0,
                bufHandles,
                bufSrcStage,
                bufSrcAccess,
                bufDstStage,
                bufDstAccess,
                imgCount,
                imgHandles,
                imgSrcStage,
                imgSrcAccess,
                imgDstStage,
                imgDstAccess,
                imgOldLayout,
                imgNewLayout,
                imgMipLevels,
                imgAspectMasks);
        return true;
    }

    /**
     * Explicitly transitions two image resources in a single batched {@code vkCmdPipelineBarrier2}
     * call.
     */
    public boolean transitionImages2(
            RenderGraphCommandSink sink,
            ResourceHandleTable handles,
            EngineGraphResource resA,
            int dstLayoutA,
            EngineGraphResource resB,
            int dstLayoutB,
            long dstStage,
            long dstAccess,
            boolean dstWrites) {
        int imgCount =
                appendImageTransition(handles, resA, dstStage, dstAccess, dstLayoutA, dstWrites, 0);
        imgCount =
                appendImageTransition(
                        handles, resB, dstStage, dstAccess, dstLayoutB, dstWrites, imgCount);
        if (imgCount == 0) {
            return false;
        }
        sink.emitSync2Barriers(
                0,
                bufHandles,
                bufSrcStage,
                bufSrcAccess,
                bufDstStage,
                bufDstAccess,
                imgCount,
                imgHandles,
                imgSrcStage,
                imgSrcAccess,
                imgDstStage,
                imgDstAccess,
                imgOldLayout,
                imgNewLayout,
                imgMipLevels,
                imgAspectMasks);
        return true;
    }

    private int appendImageTransition(
            ResourceHandleTable handles,
            EngineGraphResource res,
            long dstStage,
            long dstAccess,
            int dstLayout,
            boolean dstWrites,
            int imgCount) {
        int ord = res.ordinal();
        long handle = handles.handle(ord);
        int oldLayout = known[ord] ? imageLayout[ord] : VK10.VK_IMAGE_LAYOUT_UNDEFINED;
        if (known[ord] && oldLayout == dstLayout && !wasWrite[ord] && !dstWrites) {
            stageMask[ord] |= dstStage;
            accessMask[ord] |= dstAccess;
            return imgCount;
        }
        if (handle != 0L) {
            imgHandles[imgCount] = handle;
            imgSrcStage[imgCount] =
                    known[ord] ? stageMask[ord] : VK13.VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT;
            imgSrcAccess[imgCount] = (known[ord] && wasWrite[ord]) ? accessMask[ord] : 0L;
            imgDstStage[imgCount] = dstStage;
            imgDstAccess[imgCount] = dstAccess;
            imgOldLayout[imgCount] = oldLayout;
            imgNewLayout[imgCount] = dstLayout;
            imgMipLevels[imgCount] = handles.mipLevels(ord);
            imgAspectMasks[imgCount] = handles.aspectMask(ord);
            imgCount++;
        }
        stageMask[ord] = dstStage;
        accessMask[ord] = dstAccess;
        imageLayout[ord] = dstLayout;
        wasWrite[ord] = dstWrites;
        known[ord] = true;
        concurrentMode[ord] = null;
        return imgCount;
    }

    private void updateBufferState(int ord, ResourceAccessMode mode) {
        if (known[ord] && !wasWrite[ord] && !mode.isWrite()) {
            stageMask[ord] |= mode.stageMask();
            accessMask[ord] |= mode.accessMask();
            return;
        }
        if (known[ord] && concurrentMode[ord] != null && concurrentMode[ord] == mode) {
            stageMask[ord] |= mode.stageMask();
            accessMask[ord] |= mode.accessMask();
            wasWrite[ord] = true;
            return;
        }
        stageMask[ord] = mode.stageMask();
        accessMask[ord] = mode.accessMask();
        wasWrite[ord] = mode.isWrite();
        known[ord] = true;
        concurrentMode[ord] = mode.isConcurrentWrite() ? mode : null;
    }

    private void updateImageState(int ord, ResourceAccessMode mode, int targetLayout) {
        if (known[ord] && imageLayout[ord] == targetLayout && !wasWrite[ord] && !mode.isWrite()) {
            stageMask[ord] |= mode.stageMask();
            accessMask[ord] |= mode.accessMask();
            return;
        }
        if (known[ord]
                && imageLayout[ord] == targetLayout
                && concurrentMode[ord] != null
                && concurrentMode[ord] == mode) {
            stageMask[ord] |= mode.stageMask();
            accessMask[ord] |= mode.accessMask();
            wasWrite[ord] = true;
            return;
        }
        stageMask[ord] = mode.stageMask();
        accessMask[ord] = mode.accessMask();
        imageLayout[ord] = targetLayout;
        wasWrite[ord] = mode.isWrite();
        known[ord] = true;
        concurrentMode[ord] = mode.isConcurrentWrite() ? mode : null;
    }
}
