package dev.voxelc.adapter.dynamic;

import dev.voxelc.adapter.port.DynamicSubmissionPort;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;

import java.util.Objects;
import java.util.function.BiFunction;

/**
 * Controls 3D-only Stream 2 dynamic geometry collection and per-category A/B vanilla fallback
 * toggles (Spec Section 4.3).
 *
 * <p>Outside the {@link #beginWorld3D(long)} / {@link #endWorld3DAndUpload()} window,
 * {@link #interceptCollector(Category, Object)} always returns the untouched delegate so 2D
 * GUI/HUD rendering is never intercepted.
 */
public final class DynamicCollectionController implements DynamicSubmissionPort {

    private final DynamicQuadRingBuffer ringBuffer;
    private final BiFunction<Category, Object, Object> collectorWrapper;

    private volatile boolean dynamicStreamEnabled = true;
    private volatile boolean entitiesEnabled = true;
    private volatile boolean blockEntitiesEnabled = true;
    private volatile boolean firstPersonHandEnabled = true;
    private volatile boolean particlesEnabled = true;

    private volatile boolean inWorld3D;
    private volatile boolean inFirstPersonHand;
    private long activeFrameIndex = -1L;

    /**
     * Creates a controller with a custom collector wrapper factory.
     *
     * @param ringBuffer       triple-buffered Stream 2 quad ring
     * @param collectorWrapper function wrapping a vanilla collector for a given category
     */
    public DynamicCollectionController(
            DynamicQuadRingBuffer ringBuffer,
            BiFunction<Category, Object, Object> collectorWrapper) {
        this.ringBuffer = Objects.requireNonNull(ringBuffer, "ringBuffer");
        this.collectorWrapper = Objects.requireNonNull(collectorWrapper, "collectorWrapper");
    }

    /**
     * Opens the 3D world collection window for {@code frameIndex}.
     *
     * @param frameIndex monotonic frame index
     */
    public void beginWorld3D(long frameIndex) {
        this.activeFrameIndex = frameIndex;
        this.inFirstPersonHand = false;
        this.ringBuffer.beginFrame(frameIndex);
        this.inWorld3D = true;
    }

    /**
     * Closes the 3D world collection window and uploads recorded dynamic quads to the active ring slot.
     *
     * @return number of bytes uploaded ({@code 0} when no dynamic quads were recorded)
     */
    public int endWorld3DAndUpload() {
        this.inWorld3D = false;
        return this.ringBuffer.flushAndUpload();
    }

    /**
     * Opens the post-world first-person hand collection sub-window without resetting {@code ringBuffer}.
     *
     * @return starting quad index in the active ring slot where hand quads begin
     */
    public int beginFirstPersonHand() {
        this.inFirstPersonHand = true;
        return this.ringBuffer.quadCount();
    }

    /**
     * Closes the first-person hand sub-window and uploads only {@code [startQuadIndex .. quadCount)}.
     *
     * @return number of hand bytes uploaded
     */
    public int endFirstPersonHandAndUpload(int startQuadIndex) {
        this.inFirstPersonHand = false;
        return this.ringBuffer.flushSubRangeAndUpload(startQuadIndex);
    }

    @Override
    public boolean shouldIntercept(Category category) {
        Objects.requireNonNull(category, "category");
        if (!dynamicStreamEnabled) {
            return false;
        }
        if (inFirstPersonHand) {
            return category == Category.FIRST_PERSON_HAND && firstPersonHandEnabled;
        }
        if (!inWorld3D) {
            return false;
        }
        return switch (category) {
            case ENTITY -> entitiesEnabled;
            case BLOCK_ENTITY -> blockEntitiesEnabled;
            case FIRST_PERSON_HAND -> firstPersonHandEnabled;
            case PARTICLE -> particlesEnabled;
        };
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T interceptCollector(Category category, T delegate) {
        Objects.requireNonNull(category, "category");
        if (delegate == null || !shouldIntercept(category)) {
            return delegate;
        }
        return (T) collectorWrapper.apply(category, delegate);
    }

    /** @return {@code true} while inside the 3D world collection window. */
    public boolean isInWorld3D() {
        return inWorld3D;
    }

    /** @return frame index passed to the most recent {@link #beginWorld3D(long)}. */
    public long activeFrameIndex() {
        return activeFrameIndex;
    }

    /** @return master Stream 2 dynamic collection toggle. */
    public boolean isDynamicStreamEnabled() {
        return dynamicStreamEnabled;
    }

    /** @param enabled master Stream 2 toggle. */
    public void setDynamicStreamEnabled(boolean enabled) {
        this.dynamicStreamEnabled = enabled;
    }

    /** @return entities category toggle. */
    public boolean isEntitiesEnabled() {
        return entitiesEnabled;
    }

    /** @param enabled entities category toggle. */
    public void setEntitiesEnabled(boolean enabled) {
        this.entitiesEnabled = enabled;
    }

    /** @return block entities category toggle. */
    public boolean isBlockEntitiesEnabled() {
        return blockEntitiesEnabled;
    }

    /** @param enabled block entities category toggle. */
    public void setBlockEntitiesEnabled(boolean enabled) {
        this.blockEntitiesEnabled = enabled;
    }

    /** @return first-person hand category toggle. */
    public boolean isFirstPersonHandEnabled() {
        return firstPersonHandEnabled;
    }

    /** @param enabled first-person hand category toggle. */
    public void setFirstPersonHandEnabled(boolean enabled) {
        this.firstPersonHandEnabled = enabled;
    }

    /** @return particles category toggle. */
    public boolean isParticlesEnabled() {
        return particlesEnabled;
    }

    /** @param enabled particles category toggle. */
    public void setParticlesEnabled(boolean enabled) {
        this.particlesEnabled = enabled;
    }
}
