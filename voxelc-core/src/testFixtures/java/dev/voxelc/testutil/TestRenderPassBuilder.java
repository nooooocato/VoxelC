package dev.voxelc.testutil;

import dev.voxelc.api.RenderStageId;
import dev.voxelc.core.rendergraph.CanonicalResource;
import dev.voxelc.core.rendergraph.DispatchRule;
import dev.voxelc.core.rendergraph.HookPoint;
import dev.voxelc.core.rendergraph.RenderPassSpec;
import dev.voxelc.core.rendergraph.ResourceAccessMode;
import dev.voxelc.core.rendergraph.ResourceUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Shared fluent builder for constructing {@link RenderPassSpec} instances cleanly in unit tests.
 */
public final class TestRenderPassBuilder {

    private final String id;
    private RenderStageId stage = RenderStageId.LARRABEE_VBUFFER;
    private HookPoint hookPoint = HookPoint.REPLACE;
    private int priority;
    private boolean defaultPass = true;
    private boolean hasSideEffect;
    private DispatchRule dispatchRule = DispatchRule.FullScreen8x8.INSTANCE;
    private final List<ResourceUsage> usages = new ArrayList<>();

    private TestRenderPassBuilder(String id) {
        this.id = Objects.requireNonNull(id, "id");
    }

    /**
     * Starts a new test pass builder with the given unique pass ID.
     *
     * @param id pass identifier
     * @return builder instance
     */
    public static TestRenderPassBuilder pass(String id) {
        return new TestRenderPassBuilder(id);
    }

    /** Sets the target {@link RenderStageId}. */
    public TestRenderPassBuilder stage(RenderStageId stage) {
        this.stage = Objects.requireNonNull(stage, "stage");
        return this;
    }

    /** Sets the {@link HookPoint}. */
    public TestRenderPassBuilder hook(HookPoint hookPoint) {
        this.hookPoint = Objects.requireNonNull(hookPoint, "hookPoint");
        return this;
    }

    /** Sets the ordering priority. */
    public TestRenderPassBuilder priority(int priority) {
        this.priority = priority;
        return this;
    }

    /** Marks this pass as a Shader Pack (non-default) pass. */
    public TestRenderPassBuilder shaderPackPass() {
        this.defaultPass = false;
        return this;
    }

    /** Marks this pass as an engine-default pass. */
    public TestRenderPassBuilder defaultPass(boolean defaultPass) {
        this.defaultPass = defaultPass;
        return this;
    }

    /** Marks whether this pass anchors backward liveness pruning. */
    public TestRenderPassBuilder sideEffect(boolean hasSideEffect) {
        this.hasSideEffect = hasSideEffect;
        return this;
    }

    /** Sets the {@link DispatchRule}. */
    public TestRenderPassBuilder dispatch(DispatchRule rule) {
        this.dispatchRule = Objects.requireNonNull(rule, "rule");
        return this;
    }

    /** Adds a {@link ResourceAccessMode#READ_STORAGE} usage. */
    public TestRenderPassBuilder readsStorage(CanonicalResource resource) {
        usages.add(ResourceUsage.of(resource, ResourceAccessMode.READ_STORAGE));
        return this;
    }

    /** Adds a {@link ResourceAccessMode#WRITE_STORAGE} usage. */
    public TestRenderPassBuilder writesStorage(CanonicalResource resource) {
        usages.add(ResourceUsage.of(resource, ResourceAccessMode.WRITE_STORAGE));
        return this;
    }

    /** Adds a {@link ResourceAccessMode#READ_WRITE_STORAGE} usage. */
    public TestRenderPassBuilder readWriteStorage(CanonicalResource resource) {
        usages.add(ResourceUsage.of(resource, ResourceAccessMode.READ_WRITE_STORAGE));
        return this;
    }

    /** Adds a {@link ResourceAccessMode#READ_SAMPLED} usage. */
    public TestRenderPassBuilder readsSampled(CanonicalResource resource) {
        usages.add(ResourceUsage.of(resource, ResourceAccessMode.READ_SAMPLED));
        return this;
    }

    /** Adds an explicit {@link ResourceUsage}. */
    public TestRenderPassBuilder uses(String resourceName, ResourceAccessMode mode) {
        usages.add(new ResourceUsage(resourceName, mode));
        return this;
    }

    /** Builds the immutable {@link RenderPassSpec}. */
    public RenderPassSpec build() {
        return new RenderPassSpec(
                id,
                stage,
                hookPoint,
                priority,
                defaultPass,
                hasSideEffect,
                dispatchRule,
                usages
        );
    }
}
