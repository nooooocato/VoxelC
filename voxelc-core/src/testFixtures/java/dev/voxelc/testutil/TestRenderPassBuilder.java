package dev.voxelc.testutil;

import dev.voxelc.api.RenderStageId;
import dev.voxelc.core.rendergraph.DispatchRule;
import dev.voxelc.core.rendergraph.HookPoint;
import dev.voxelc.core.rendergraph.RenderPassSpec;
import dev.voxelc.core.rendergraph.ResourceUsage;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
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

    /** Starts a new test pass builder with the given unique pass ID. */
    public static TestRenderPassBuilder pass(String id) {
        return new TestRenderPassBuilder(id);
    }

    public TestRenderPassBuilder stage(RenderStageId stage) {
        this.stage = Objects.requireNonNull(stage, "stage");
        return this;
    }

    public TestRenderPassBuilder hook(HookPoint hookPoint) {
        this.hookPoint = Objects.requireNonNull(hookPoint, "hookPoint");
        return this;
    }

    public TestRenderPassBuilder priority(int priority) {
        this.priority = priority;
        return this;
    }

    public TestRenderPassBuilder shaderPackPass() {
        this.defaultPass = false;
        return this;
    }

    public TestRenderPassBuilder defaultPass(boolean defaultPass) {
        this.defaultPass = defaultPass;
        return this;
    }

    public TestRenderPassBuilder sideEffect(boolean hasSideEffect) {
        this.hasSideEffect = hasSideEffect;
        return this;
    }

    public TestRenderPassBuilder dispatch(DispatchRule rule) {
        this.dispatchRule = Objects.requireNonNull(rule, "rule");
        return this;
    }

    public TestRenderPassBuilder readsStorage(EngineGraphResource resource) {
        usages.add(ResourceUsage.of(resource, ResourceAccessMode.READ_STORAGE));
        return this;
    }

    public TestRenderPassBuilder readsStorage(String resourceName) {
        usages.add(new ResourceUsage(resourceName, ResourceAccessMode.READ_STORAGE));
        return this;
    }

    public TestRenderPassBuilder writesStorage(EngineGraphResource resource) {
        usages.add(ResourceUsage.of(resource, ResourceAccessMode.WRITE_STORAGE));
        return this;
    }

    public TestRenderPassBuilder writesStorage(String resourceName) {
        usages.add(new ResourceUsage(resourceName, ResourceAccessMode.WRITE_STORAGE));
        return this;
    }

    public TestRenderPassBuilder readWriteStorage(EngineGraphResource resource) {
        usages.add(ResourceUsage.of(resource, ResourceAccessMode.READ_WRITE_STORAGE));
        return this;
    }

    public TestRenderPassBuilder readsSampled(EngineGraphResource resource) {
        usages.add(ResourceUsage.of(resource, ResourceAccessMode.READ_SAMPLED));
        return this;
    }

    public TestRenderPassBuilder readsSampled(String resourceName) {
        usages.add(new ResourceUsage(resourceName, ResourceAccessMode.READ_SAMPLED));
        return this;
    }

    public TestRenderPassBuilder uses(String resourceName, ResourceAccessMode mode) {
        usages.add(new ResourceUsage(resourceName, mode));
        return this;
    }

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
