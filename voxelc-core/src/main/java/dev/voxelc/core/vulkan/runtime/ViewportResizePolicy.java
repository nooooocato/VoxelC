package dev.voxelc.core.vulkan.runtime;

/**
 * 64px-aligned high-water SSBO allocation and debounced shrink policy for viewport resizes (FR-2).
 *
 * <p>Growing past the current high-water capacity (or increasing per-bin quad budgets) triggers
 * immediate reallocation on the 64px-aligned grid. Shrinking or dragging within the high-water
 * capacity reuses the existing 17 viewport SSBOs with zero reallocation, only shrinking once the
 * smaller 64px-aligned bucket remains stable for {@code debounceFrames} consecutive frames.
 */
public final class ViewportResizePolicy {

    /** Default number of stable frames before shrinking oversized viewport SSBOs. */
    public static final int DEFAULT_DEBOUNCE_FRAMES = 30;

    /** Pixel grid alignment for SSBO capacity buckets. */
    public static final int ALIGNMENT_PX = 64;

    /** Resulting SSBO allocation decision for a frame's viewport dimensions. */
    public enum Action {
        REUSE_SSBOS,
        REALLOCATE_SSBOS
    }

    /** Policy evaluation outcome. */
    public record Decision(Action action, int ssboWidth, int ssboHeight) {}

    private final int debounceFrames;
    private int capWidth;
    private int capHeight;
    private int capMaxSetupQuads;
    private int capMaxIndicesPerBin;
    private int capMaxResidentSections;
    private int pendingShrinkWidth;
    private int pendingShrinkHeight;
    private int stableShrinkFrames;

    /** Creates a policy with {@link #DEFAULT_DEBOUNCE_FRAMES}. */
    public ViewportResizePolicy() {
        this(DEFAULT_DEBOUNCE_FRAMES);
    }

    /**
     * Creates a policy with an explicit shrink debounce window.
     *
     * @param debounceFrames consecutive stable frames required before shrinking ({@code >= 1})
     */
    public ViewportResizePolicy(int debounceFrames) {
        if (debounceFrames < 1) {
            throw new IllegalArgumentException(
                    "debounceFrames must be >= 1, got " + debounceFrames);
        }
        this.debounceFrames = debounceFrames;
    }

    /**
     * Rounds {@code pixels} up to the nearest multiple of {@value #ALIGNMENT_PX}.
     *
     * @param pixels positive dimension in pixels
     * @return 64px-aligned dimension
     */
    public static int align64(int pixels) {
        if (pixels <= 0) {
            throw new IllegalArgumentException("pixels must be > 0, got " + pixels);
        }
        return ((pixels + ALIGNMENT_PX - 1) / ALIGNMENT_PX) * ALIGNMENT_PX;
    }

    /**
     * Evaluates whether the 17 viewport SSBOs should be reused or reallocated for the requested
     * viewport size and quad budgets.
     */
    public Decision evaluate(int width, int height, int maxSetupQuads, int maxIndicesPerBin) {
        return evaluate(width, height, maxSetupQuads, maxIndicesPerBin, capMaxResidentSections);
    }

    /**
     * Evaluates whether the viewport SSBOs should be reused or reallocated for the requested
     * viewport size, quad budgets, and resident-section capacity.
     */
    public Decision evaluate(
            int width,
            int height,
            int maxSetupQuads,
            int maxIndicesPerBin,
            int maxResidentSections) {
        int alignedW = align64(width);
        int alignedH = align64(height);

        if (capWidth == 0
                || capHeight == 0
                || alignedW > capWidth
                || alignedH > capHeight
                || maxSetupQuads > capMaxSetupQuads
                || maxIndicesPerBin > capMaxIndicesPerBin
                || maxResidentSections > capMaxResidentSections) {
            capWidth = Math.max(capWidth, alignedW);
            capHeight = Math.max(capHeight, alignedH);
            capMaxSetupQuads = Math.max(capMaxSetupQuads, maxSetupQuads);
            capMaxIndicesPerBin = Math.max(capMaxIndicesPerBin, maxIndicesPerBin);
            capMaxResidentSections = Math.max(capMaxResidentSections, maxResidentSections);
            resetShrinkDebounce();
            return new Decision(Action.REALLOCATE_SSBOS, capWidth, capHeight);
        }

        if (alignedW < capWidth || alignedH < capHeight) {
            if (alignedW == pendingShrinkWidth && alignedH == pendingShrinkHeight) {
                stableShrinkFrames++;
                if (stableShrinkFrames >= debounceFrames) {
                    capWidth = alignedW;
                    capHeight = alignedH;
                    capMaxSetupQuads = maxSetupQuads;
                    capMaxIndicesPerBin = maxIndicesPerBin;
                    capMaxResidentSections = Math.max(capMaxResidentSections, maxResidentSections);
                    resetShrinkDebounce();
                    return new Decision(Action.REALLOCATE_SSBOS, capWidth, capHeight);
                }
            } else {
                pendingShrinkWidth = alignedW;
                pendingShrinkHeight = alignedH;
                stableShrinkFrames = 1;
            }
        } else {
            resetShrinkDebounce();
        }

        return new Decision(Action.REUSE_SSBOS, capWidth, capHeight);
    }

    /**
     * Zero-allocation fast path checking whether {@code (width, height, budgets)} matches the
     * active steady-state 64px high-water bucket without growing or advancing shrink debounce.
     */
    boolean isStableReuse(
            int width,
            int height,
            int maxSetupQuads,
            int maxIndicesPerBin,
            int maxResidentSections) {
        if (width <= 0 || height <= 0 || capWidth == 0 || capHeight == 0) {
            return false;
        }
        int alignedW = (width + (ALIGNMENT_PX - 1)) & ~(ALIGNMENT_PX - 1);
        int alignedH = (height + (ALIGNMENT_PX - 1)) & ~(ALIGNMENT_PX - 1);
        if (alignedW == capWidth
                && alignedH == capHeight
                && maxSetupQuads <= capMaxSetupQuads
                && maxIndicesPerBin <= capMaxIndicesPerBin
                && maxResidentSections <= capMaxResidentSections) {
            resetShrinkDebounce();
            return true;
        }
        return false;
    }

    /**
     * Resets all tracked capacity state (e.g., when viewport resources are explicitly destroyed).
     */
    public void reset() {
        capWidth = 0;
        capHeight = 0;
        capMaxSetupQuads = 0;
        capMaxIndicesPerBin = 0;
        capMaxResidentSections = 0;
        resetShrinkDebounce();
    }

    private void resetShrinkDebounce() {
        pendingShrinkWidth = 0;
        pendingShrinkHeight = 0;
        stableShrinkFrames = 0;
    }
}
