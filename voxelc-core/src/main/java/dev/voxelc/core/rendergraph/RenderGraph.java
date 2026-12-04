package dev.voxelc.core.rendergraph;

import dev.voxelc.api.RenderStageId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Declarative RenderGraph compiler implementing Spec Section 3.5:
 * <ul>
 *   <li>9 ordered {@link RenderStageId} stages</li>
 *   <li>Deterministic {@link HookPoint} resolution ({@code BEFORE}, {@code REPLACE}, {@code AFTER})</li>
 *   <li>Duplicate pass ID rejection ({@link IllegalArgumentException})</li>
 *   <li>Backward liveness pruning from {@code hasSideEffect()} passes while retaining all reads &amp; writes
 *       of live passes in {@code liveResources}</li>
 *   <li>Dual {@link BarrierPlanner} schedules ({@code initialPlan} &amp; {@code steadyStatePlan})</li>
 * </ul>
 */
public final class RenderGraph {

    private static final Comparator<RenderPassSpec> ASCENDING_PRIORITY_THEN_ID =
            Comparator.comparingInt(RenderPassSpec::priority)
                    .thenComparing(RenderPassSpec::id);

    private static final Comparator<RenderPassSpec> HIGHEST_PRIORITY_THEN_LEX_ID =
            Comparator.comparingInt(RenderPassSpec::priority).reversed()
                    .thenComparing(RenderPassSpec::id);

    /**
     * Compiled, pruned, and barrier-planned RenderGraph ready for resource sync and execution.
     *
     * @param livePasses      ordered live passes after stage resolution and backward pruning
     * @param prunedPassIds   IDs of resolved passes pruned because they do not feed any side-effect pass
     * @param liveResources   all resources read OR written by any live pass (prevents {@code VK_NULL_HANDLE})
     * @param resourceSpecs   resolved {@link ResourceSpec} definitions for all {@code liveResources}
     * @param initialPlan     Frame 0 / post-resize barrier plan
     * @param steadyStatePlan Frame 1+ steady-state barrier plan
     */
    public record CompiledRenderGraph(
            List<RenderPassSpec> livePasses,
            Set<String> prunedPassIds,
            Set<String> liveResources,
            Map<String, ResourceSpec> resourceSpecs,
            BarrierPlanner.BarrierPlan initialPlan,
            BarrierPlanner.BarrierPlan steadyStatePlan
    ) {
        public CompiledRenderGraph {
            livePasses = List.copyOf(Objects.requireNonNull(livePasses, "livePasses"));
            prunedPassIds = Set.copyOf(Objects.requireNonNull(prunedPassIds, "prunedPassIds"));
            liveResources = Collections.unmodifiableSet(
                    new LinkedHashSet<>(Objects.requireNonNull(liveResources, "liveResources"))
            );
            resourceSpecs = Collections.unmodifiableMap(
                    new LinkedHashMap<>(Objects.requireNonNull(resourceSpecs, "resourceSpecs"))
            );
            Objects.requireNonNull(initialPlan, "initialPlan");
            Objects.requireNonNull(steadyStatePlan, "steadyStatePlan");
        }
    }

    private final List<RenderPassSpec> passes = new ArrayList<>();
    private final Set<String> registeredIds = new HashSet<>();
    private final Map<String, ResourceSpec> customResourceSpecs = new LinkedHashMap<>();

    /**
     * Registers a pass into this RenderGraph.
     *
     * @param pass pass specification
     * @return this graph for chaining
     * @throws IllegalArgumentException if a pass with the same {@link RenderPassSpec#id()} is already registered
     */
    public RenderGraph addPass(RenderPassSpec pass) {
        Objects.requireNonNull(pass, "pass");
        if (!registeredIds.add(pass.id())) {
            throw new IllegalArgumentException("Duplicate RenderGraph pass id: " + pass.id());
        }
        passes.add(pass);
        return this;
    }

    /**
     * Registers or overrides a {@link ResourceSpec} (e.g. a Shader Pack format override for {@code custom_colortex0..7}).
     *
     * @param spec concrete resource specification
     * @return this graph for chaining
     */
    public RenderGraph registerResourceSpec(ResourceSpec spec) {
        Objects.requireNonNull(spec, "spec");
        customResourceSpecs.put(spec.name(), spec);
        return this;
    }

    /**
     * Compiles the graph using default 1x1 canonical specs (suitable for topology and barrier planning tests).
     *
     * @return compiled render graph
     */
    public CompiledRenderGraph compile() {
        return compile(1, 1);
    }

    /**
     * Compiles the graph for the specified viewport dimensions: resolves stage hooks, prunes dead passes,
     * collects all reads and writes of live passes, and plans dual Synchronization2 barriers.
     *
     * @param viewportWidth  viewport width in pixels ({@code > 0})
     * @param viewportHeight viewport height in pixels ({@code > 0})
     * @return compiled render graph
     */
    public CompiledRenderGraph compile(int viewportWidth, int viewportHeight) {
        if (viewportWidth <= 0 || viewportHeight <= 0) {
            throw new IllegalArgumentException(
                    "Viewport must be positive, got " + viewportWidth + "x" + viewportHeight
            );
        }

        List<RenderPassSpec> resolvedOrder = resolveStageOrder();
        LivenessResult liveness = pruneBackward(resolvedOrder);

        Map<String, ResourceSpec> resolvedSpecs = new LinkedHashMap<>();
        for (String resName : liveness.liveResources()) {
            resolvedSpecs.put(resName, resolveResourceSpec(resName, viewportWidth, viewportHeight));
        }

        BarrierPlanner.DualBarrierPlans plans = BarrierPlanner.plan(liveness.livePasses(), resolvedSpecs);
        return new CompiledRenderGraph(
                liveness.livePasses(),
                liveness.prunedPassIds(),
                liveness.liveResources(),
                resolvedSpecs,
                plans.initialPlan(),
                plans.steadyStatePlan()
        );
    }

    private List<RenderPassSpec> resolveStageOrder() {
        Map<RenderStageId, List<RenderPassSpec>> byStage = new EnumMap<>(RenderStageId.class);
        for (RenderStageId stage : RenderStageId.values()) {
            byStage.put(stage, new ArrayList<>());
        }
        for (RenderPassSpec pass : passes) {
            byStage.get(pass.stage()).add(pass);
        }

        List<RenderPassSpec> ordered = new ArrayList<>(passes.size());
        for (RenderStageId stage : RenderStageId.values()) {
            List<RenderPassSpec> stagePasses = byStage.get(stage);
            if (stagePasses.isEmpty()) {
                continue;
            }

            List<RenderPassSpec> before = new ArrayList<>();
            List<RenderPassSpec> defaultBody = new ArrayList<>();
            List<RenderPassSpec> packReplacements = new ArrayList<>();
            List<RenderPassSpec> after = new ArrayList<>();

            for (RenderPassSpec pass : stagePasses) {
                switch (pass.hookPoint()) {
                    case BEFORE -> before.add(pass);
                    case AFTER -> after.add(pass);
                    case REPLACE -> {
                        if (pass.defaultPass()) {
                            defaultBody.add(pass);
                        } else {
                            packReplacements.add(pass);
                        }
                    }
                }
            }

            before.sort(ASCENDING_PRIORITY_THEN_ID);
            after.sort(ASCENDING_PRIORITY_THEN_ID);

            ordered.addAll(before);
            if (!packReplacements.isEmpty()) {
                packReplacements.sort(HIGHEST_PRIORITY_THEN_LEX_ID);
                ordered.add(packReplacements.getFirst());
            } else {
                defaultBody.sort(ASCENDING_PRIORITY_THEN_ID);
                ordered.addAll(defaultBody);
            }
            ordered.addAll(after);
        }

        return ordered;
    }

    private record LivenessResult(
            List<RenderPassSpec> livePasses,
            Set<String> prunedPassIds,
            Set<String> liveResources
    ) {
    }

    private static LivenessResult pruneBackward(List<RenderPassSpec> resolvedOrder) {
        int n = resolvedOrder.size();
        boolean[] live = new boolean[n];
        Set<String> neededResources = new HashSet<>();

        for (int i = n - 1; i >= 0; i--) {
            RenderPassSpec pass = resolvedOrder.get(i);
            boolean isLive = pass.hasSideEffect();
            if (!isLive) {
                for (ResourceUsage usage : pass.usages()) {
                    if (usage.accessMode().isWrite() && neededResources.contains(usage.resourceName())) {
                        isLive = true;
                        break;
                    }
                }
            }

            if (isLive) {
                live[i] = true;
                for (ResourceUsage usage : pass.usages()) {
                    if (usage.accessMode().isRead()) {
                        neededResources.add(usage.resourceName());
                    }
                }
            }
        }

        List<RenderPassSpec> livePasses = new ArrayList<>();
        Set<String> prunedPassIds = new LinkedHashSet<>();
        Set<String> liveResources = new LinkedHashSet<>();

        for (int i = 0; i < n; i++) {
            RenderPassSpec pass = resolvedOrder.get(i);
            if (live[i]) {
                livePasses.add(pass);
                // Allocation invariant (Spec 3.5): include ALL reads AND writes of every live pass.
                for (ResourceUsage usage : pass.usages()) {
                    liveResources.add(usage.resourceName());
                }
            } else {
                prunedPassIds.add(pass.id());
            }
        }

        return new LivenessResult(livePasses, prunedPassIds, liveResources);
    }

    private ResourceSpec resolveResourceSpec(String name, int width, int height) {
        ResourceSpec custom = customResourceSpecs.get(name);
        if (custom != null) {
            return custom;
        }
        return CanonicalResource.fromName(name)
                .map(c -> c.toSpec(width, height))
                .orElseGet(() -> {
                    EngineGraphResource engineRes = EngineGraphResource.fromBindingName(name);
                    if (engineRes != null) {
                        return engineRes.toSpec(width, height);
                    }
                    throw new IllegalArgumentException("Unregistered RenderGraph resource: " + name);
                });
    }
}
