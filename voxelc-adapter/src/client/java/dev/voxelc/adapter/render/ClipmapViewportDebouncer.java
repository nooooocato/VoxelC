package dev.voxelc.adapter.render;

/**
 * Debounces continuous window-drag viewport-height jitter ({@code 300 ms}) strictly for
 * 360-degree Clipmap ring radii so dragging a window border does not trigger destructive
 * mid-drag LOD churn while rendering still resizes immediately on frame 0.
 */
final class ClipmapViewportDebouncer {

    private static final long RESIZE_DEBOUNCE_NANOS = 300_000_000L;

    private int stableHeight;
    private int pendingHeight;
    private long pendingSinceNanos;

    int stabilize(int rawViewportHeight, long nowNanos) {
        int clamped = Math.max(1, rawViewportHeight);
        if (stableHeight <= 0) {
            stableHeight = clamped;
            pendingHeight = clamped;
            pendingSinceNanos = nowNanos;
            return clamped;
        }
        if (clamped == stableHeight) {
            pendingHeight = clamped;
            return stableHeight;
        }
        if (clamped != pendingHeight) {
            pendingHeight = clamped;
            pendingSinceNanos = nowNanos;
            return stableHeight;
        }
        if ((nowNanos - pendingSinceNanos) >= RESIZE_DEBOUNCE_NANOS) {
            stableHeight = clamped;
        }
        return stableHeight;
    }
}
