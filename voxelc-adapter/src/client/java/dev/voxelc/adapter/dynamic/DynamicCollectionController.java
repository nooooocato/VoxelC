package dev.voxelc.adapter.dynamic;

import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import java.util.Objects;
import java.util.function.BiFunction;

/**
 * Controls 3D-only Stream 2 dynamic geometry collection and per-category A/B vanilla fallback
 * toggles (Spec Section 4.3).
 *
 * <p>Outside the {@link #beginWorld3D(long)} / {@link #endWorld3DAndUpload()} window, {@link
 * #interceptCollector(DynamicCategory, Object)} always returns the untouched delegate so 2D GUI/HUD
 * rendering is never intercepted.
 */
public final class DynamicCollectionController {

    private final DynamicQuadRingBuffer ringBuffer;
    private final BiFunction<DynamicCategory, Object, Object> collectorWrapper;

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
     * @param ringBuffer triple-buffered Stream 2 quad ring
     * @param collectorWrapper function wrapping a vanilla collector for a given category
     */
    public DynamicCollectionController(
            DynamicQuadRingBuffer ringBuffer,
            BiFunction<DynamicCategory, Object, Object> collectorWrapper) {
        this.ringBuffer = Objects.requireNonNull(ringBuffer, "ringBuffer");
        this.collectorWrapper = Objects.requireNonNull(collectorWrapper, "collectorWrapper");
    }

    /** Opens the 3D world collection window for {@code frameIndex}. */
    public void beginWorld3D(long frameIndex) {
        this.activeFrameIndex = frameIndex;
        this.inFirstPersonHand = false;
        this.ringBuffer.beginFrame(frameIndex);
        this.inWorld3D = true;
    }

    /**
     * Closes the 3D world collection window and uploads recorded dynamic quads to the active ring
     * slot.
     */
    public int endWorld3DAndUpload() {
        this.inWorld3D = false;
        return this.ringBuffer.flushAndUpload();
    }

    /**
     * Opens the post-world first-person hand collection sub-window without resetting {@code
     * ringBuffer}.
     */
    public int beginFirstPersonHand() {
        this.inFirstPersonHand = true;
        this.ringBuffer.beginSubRangeBounds();
        return this.ringBuffer.quadCount();
    }

    /**
     * Closes the first-person hand sub-window and uploads only {@code [startQuadIndex ..
     * quadCount)}.
     */
    public int endFirstPersonHandAndUpload(int startQuadIndex) {
        this.inFirstPersonHand = false;
        this.ringBuffer.endSubRangeBounds();
        return this.ringBuffer.flushSubRangeAndUpload(startQuadIndex);
    }

    /** Aborts any active world or hand collection window without uploading buffered quads. */
    public void abortActiveWindow() {
        this.inWorld3D = false;
        this.inFirstPersonHand = false;
        this.ringBuffer.endSubRangeBounds();
    }

    /** Returns whether interception is currently enabled for {@code category}. */
    public boolean shouldIntercept(DynamicCategory category) {
        Objects.requireNonNull(category, "category");
        if (!dynamicStreamEnabled) {
            return false;
        }
        if (inFirstPersonHand) {
            return category == DynamicCategory.FIRST_PERSON_HAND && firstPersonHandEnabled;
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

    /**
     * Wraps a submission collector delegate during 3D rendering, returning {@code delegate}
     * untouched otherwise.
     */
    @SuppressWarnings("unchecked")
    public <T> T interceptCollector(DynamicCategory category, T delegate) {
        Objects.requireNonNull(category, "category");
        if (delegate == null || !shouldIntercept(category)) {
            return delegate;
        }
        return (T) collectorWrapper.apply(category, delegate);
    }

    /**
     * @return {@code true} while inside the 3D world collection window.
     */
    public boolean isInWorld3D() {
        return inWorld3D;
    }

    /**
     * @return frame index passed to the most recent {@link #beginWorld3D(long)}.
     */
    public long activeFrameIndex() {
        return activeFrameIndex;
    }

    public boolean isDynamicStreamEnabled() {
        return dynamicStreamEnabled;
    }

    public void setDynamicStreamEnabled(boolean enabled) {
        this.dynamicStreamEnabled = enabled;
    }

    public boolean isEntitiesEnabled() {
        return entitiesEnabled;
    }

    public void setEntitiesEnabled(boolean enabled) {
        this.entitiesEnabled = enabled;
    }

    public boolean isBlockEntitiesEnabled() {
        return blockEntitiesEnabled;
    }

    public void setBlockEntitiesEnabled(boolean enabled) {
        this.blockEntitiesEnabled = enabled;
    }

    public boolean isFirstPersonHandEnabled() {
        return firstPersonHandEnabled;
    }

    public void setFirstPersonHandEnabled(boolean enabled) {
        this.firstPersonHandEnabled = enabled;
    }

    public boolean isParticlesEnabled() {
        return particlesEnabled;
    }

    public void setParticlesEnabled(boolean enabled) {
        this.particlesEnabled = enabled;
    }
}
