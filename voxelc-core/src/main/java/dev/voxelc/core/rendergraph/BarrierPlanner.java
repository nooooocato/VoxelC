package dev.voxelc.core.rendergraph;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

/**
 * Plans dual Vulkan Synchronization2 barrier schedules ({@code initialPlan} for Frame 0 / post-resize
 * and {@code steadyStatePlan} for Frame 1+ preserving persistent resources such as {@code hiz_pyramid})
 * per Spec Sections 3.5 and 5.2.4.
 */
public final class BarrierPlanner {

    /**
     * Ordered list of per-pass {@link BarrierBatch}es for one frame execution.
     *
     * @param batches barrier batches aligned 1:1 with compiled live passes
     */
    public record BarrierPlan(List<BarrierBatch> batches) {
        public BarrierPlan {
            batches = List.copyOf(Objects.requireNonNull(batches, "batches"));
        }

        /**
         * Returns the barrier batch for a given pass ID, if present.
         *
         * @param passId pass identifier
         * @return matching barrier batch, or {@code null} if not found
         */
        public BarrierBatch batchForPass(String passId) {
            Objects.requireNonNull(passId, "passId");
            for (BarrierBatch batch : batches) {
                if (batch.passId().equals(passId)) {
                    return batch;
                }
            }
            return null;
        }

        /**
         * Returns total number of buffer + image barriers across all passes in this plan.
         *
         * @return total barrier count
         */
        public int totalBarrierCount() {
            int sum = 0;
            for (BarrierBatch batch : batches) {
                sum += batch.totalBarrierCount();
            }
            return sum;
        }
    }

    /**
     * Pair of barrier plans produced for a compiled RenderGraph.
     *
     * @param initialPlan     cold-start / post-resize plan transitioning images from {@code UNDEFINED}
     * @param steadyStatePlan Frame 1+ plan inheriting end-of-Frame-0 layouts and cross-frame sync
     */
    public record DualBarrierPlans(BarrierPlan initialPlan, BarrierPlan steadyStatePlan) {
        public DualBarrierPlans {
            Objects.requireNonNull(initialPlan, "initialPlan");
            Objects.requireNonNull(steadyStatePlan, "steadyStatePlan");
        }
    }

    private record ResourceState(
            long stageMask,
            long accessMask,
            int imageLayout,
            boolean wasWrite,
            ResourceAccessMode concurrentWriteMode
    ) {
    }

    private BarrierPlanner() {
    }

    /**
     * Coalesces duplicate resource usages within a single pass into a single access mode per resource.
     * Any read+write or distinct-mode combination promotes to {@link ResourceAccessMode#READ_WRITE_STORAGE}
     * (Spec Section 5.2.4).
     *
     * @param usages raw declared usages for one pass
     * @return ordered map of resource name to coalesced access mode
     */
    public static Map<String, ResourceAccessMode> coalescePassUsages(List<ResourceUsage> usages) {
        Objects.requireNonNull(usages, "usages");
        Map<String, ResourceAccessMode> coalesced = new LinkedHashMap<>();
        for (ResourceUsage usage : usages) {
            coalesced.merge(
                    usage.resourceName(),
                    usage.accessMode(),
                    ResourceAccessMode::coalesceIntraPass
            );
        }
        return Collections.unmodifiableMap(coalesced);
    }

    /**
     * Generates both {@code initialPlan} and {@code steadyStatePlan} for the given ordered live passes.
     *
     * @param livePasses    ordered live passes from RenderGraph compilation
     * @param resourceSpecs map of resource name to {@link ResourceSpec}
     * @return dual barrier plans
     */
    public static DualBarrierPlans plan(
            List<RenderPassSpec> livePasses,
            Map<String, ResourceSpec> resourceSpecs
    ) {
        Objects.requireNonNull(livePasses, "livePasses");
        Objects.requireNonNull(resourceSpecs, "resourceSpecs");

        Map<String, ResourceState> frame0State = new LinkedHashMap<>();
        BarrierPlan initialPlan = buildSingleFramePlan(livePasses, resourceSpecs, frame0State);

        Map<String, ResourceState> steadyState = new LinkedHashMap<>(frame0State);
        BarrierPlan steadyStatePlan = buildSingleFramePlan(livePasses, resourceSpecs, steadyState);

        return new DualBarrierPlans(initialPlan, steadyStatePlan);
    }

    private static BarrierPlan buildSingleFramePlan(
            List<RenderPassSpec> livePasses,
            Map<String, ResourceSpec> resourceSpecs,
            Map<String, ResourceState> stateMap
    ) {
        List<BarrierBatch> batches = new ArrayList<>(livePasses.size());

        for (RenderPassSpec pass : livePasses) {
            Map<String, ResourceAccessMode> coalesced = coalescePassUsages(pass.usages());
            List<BarrierBatch.BufferBarrier> bufferBarriers = new ArrayList<>();
            List<BarrierBatch.ImageBarrier> imageBarriers = new ArrayList<>();

            for (Map.Entry<String, ResourceAccessMode> entry : coalesced.entrySet()) {
                String resName = entry.getKey();
                ResourceAccessMode mode = entry.getValue();
                ResourceSpec spec = resolveSpec(resName, resourceSpecs);
                ResourceState prev = stateMap.get(resName);

                if (spec.kind() == CanonicalResource.ResourceKind.BUFFER) {
                    planBufferBarrier(resName, mode, prev, bufferBarriers);
                    stateMap.put(resName, nextBufferState(prev, mode));
                } else {
                    planImageBarrier(resName, spec, mode, prev, imageBarriers);
                    stateMap.put(resName, nextImageState(prev, mode));
                }
            }

            batches.add(new BarrierBatch(pass.id(), bufferBarriers, imageBarriers));
        }

        return new BarrierPlan(batches);
    }

    private static void planBufferBarrier(
            String resName,
            ResourceAccessMode mode,
            ResourceState prev,
            List<BarrierBatch.BufferBarrier> out
    ) {
        if (prev == null) {
            return;
        }
        if (!prev.wasWrite() && !mode.isWrite()) {
            // RAR on buffer: zero barriers required.
            return;
        }
        if (prev.concurrentWriteMode() != null && prev.concurrentWriteMode() == mode) {
            // Intentional concurrent atomic / disjoint storage write chain: zero barriers required.
            return;
        }
        long srcAccess = prev.wasWrite() ? prev.accessMask() : 0L;
        out.add(new BarrierBatch.BufferBarrier(
                resName,
                prev.stageMask(),
                srcAccess,
                mode.stageMask(),
                mode.accessMask()
        ));
    }

    private static void planImageBarrier(
            String resName,
            ResourceSpec spec,
            ResourceAccessMode mode,
            ResourceState prev,
            List<BarrierBatch.ImageBarrier> out
    ) {
        int targetLayout = mode.imageLayout();
        if (prev == null) {
            out.add(new BarrierBatch.ImageBarrier(
                    resName,
                    VK13.VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT,
                    0L,
                    mode.stageMask(),
                    mode.accessMask(),
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                    targetLayout,
                    spec.mipmapped()
            ));
            return;
        }

        boolean layoutChanged = prev.imageLayout() != targetLayout;
        if (!layoutChanged && !prev.wasWrite() && !mode.isWrite()) {
            // Same-layout RAR on image: zero barriers required.
            return;
        }
        if (!layoutChanged && prev.concurrentWriteMode() != null && prev.concurrentWriteMode() == mode) {
            // Same-layout intentional disjoint image write chain (e.g. BLIT_VOXEL -> BLIT_GENERAL).
            return;
        }

        long srcAccess = prev.wasWrite() ? prev.accessMask() : 0L;
        out.add(new BarrierBatch.ImageBarrier(
                resName,
                prev.stageMask(),
                srcAccess,
                mode.stageMask(),
                mode.accessMask(),
                prev.imageLayout(),
                targetLayout,
                spec.mipmapped()
        ));
    }

    private static ResourceState nextBufferState(ResourceState prev, ResourceAccessMode mode) {
        if (prev != null && !prev.wasWrite() && !mode.isWrite()) {
            return new ResourceState(
                    prev.stageMask() | mode.stageMask(),
                    prev.accessMask() | mode.accessMask(),
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                    false,
                    null
            );
        }
        if (prev != null && prev.concurrentWriteMode() != null && prev.concurrentWriteMode() == mode) {
            return new ResourceState(
                    prev.stageMask() | mode.stageMask(),
                    prev.accessMask() | mode.accessMask(),
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                    true,
                    mode
            );
        }
        return new ResourceState(
                mode.stageMask(),
                mode.accessMask(),
                VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                mode.isWrite(),
                mode.isConcurrentWrite() ? mode : null
        );
    }

    private static ResourceState nextImageState(ResourceState prev, ResourceAccessMode mode) {
        if (prev != null && !prev.wasWrite() && !mode.isWrite() && prev.imageLayout() == mode.imageLayout()) {
            return new ResourceState(
                    prev.stageMask() | mode.stageMask(),
                    prev.accessMask() | mode.accessMask(),
                    mode.imageLayout(),
                    false,
                    null
            );
        }
        if (prev != null && prev.concurrentWriteMode() != null
                && prev.concurrentWriteMode() == mode && prev.imageLayout() == mode.imageLayout()) {
            return new ResourceState(
                    prev.stageMask() | mode.stageMask(),
                    prev.accessMask() | mode.accessMask(),
                    mode.imageLayout(),
                    true,
                    mode
            );
        }
        return new ResourceState(
                mode.stageMask(),
                mode.accessMask(),
                mode.imageLayout(),
                mode.isWrite(),
                mode.isConcurrentWrite() ? mode : null
        );
    }

    private static ResourceSpec resolveSpec(String name, Map<String, ResourceSpec> specs) {
        ResourceSpec spec = specs.get(name);
        if (spec != null) {
            return spec;
        }
        return CanonicalResource.fromName(name)
                .map(c -> c.toSpec(1, 1))
                .orElseGet(() -> {
                    EngineGraphResource engineRes = EngineGraphResource.fromBindingName(name);
                    if (engineRes != null) {
                        return engineRes.toSpec(1, 1);
                    }
                    throw new IllegalArgumentException("Unknown RenderGraph resource: " + name);
                });
    }
}
