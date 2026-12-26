package dev.voxelc.core.streaming;

import java.util.Arrays;
import java.util.Objects;

/**
 * Standalone thread-safe Finite State Machine governing Dev-Only World/LOD Streaming Freeze ({@code
 * FR-2}).
 *
 * <p>Hot-path checks ({@link #isFrozen()}, {@link #isReconcilePending()}) read a single {@code
 * volatile} {@link Mode} field with zero locking and zero heap allocation. Cold control transitions
 * ({@link #freeze}, {@link #unfreeze}, {@link #consumeReconcilePending}, {@link
 * #recordDeferredUnload}, {@link #drainDeferredUnloads}, {@link #reset}) synchronize cleanly
 * between HTTP/hotkey control threads and the Render Thread.
 */
public final class StreamingFreezeState {

    /**
     * Maximum individual chunk columns queued before falling back to full retention sweep on
     * unfreeze.
     */
    public static final int MAX_DEFERRED_UNLOADS = 4096;

    /** Authoritative lifecycle mode of the streaming freeze controller. */
    public enum Mode {
        LIVE,
        FROZEN,
        RECONCILING
    }

    /**
     * Callback receiving deferred unloaded chunk coordinates {@code (cx, cz)} during
     * reconciliation.
     */
    @FunctionalInterface
    public interface DeferredUnloadConsumer {
        void accept(int chunkX, int chunkZ);
    }

    private volatile Mode mode = Mode.LIVE;
    private double originX;
    private double originY;
    private double originZ;
    private long frozenAtFrame;
    private long unfrozenAtFrame;
    private long[] deferredUnloadKeys = new long[64];
    private int deferredUnloadCount;
    private boolean deferredUnloadOverflow;

    /** Returns the current FSM {@link Mode}. */
    public Mode mode() {
        return mode;
    }

    /** Returns {@code true} when streaming, uploads, quadtree, and arena evictions are frozen. */
    public boolean isFrozen() {
        return mode == Mode.FROZEN;
    }

    /**
     * Returns {@code true} when unfreeze was requested and ring/residency reconciliation is
     * pending.
     */
    public boolean isReconcilePending() {
        return mode == Mode.RECONCILING;
    }

    public synchronized double originX() {
        return originX;
    }

    public synchronized double originY() {
        return originY;
    }

    public synchronized double originZ() {
        return originZ;
    }

    public synchronized long frozenAtFrame() {
        return frozenAtFrame;
    }

    public synchronized long unfrozenAtFrame() {
        return unfrozenAtFrame;
    }

    public synchronized int deferredUnloadCount() {
        return deferredUnloadCount;
    }

    public synchronized boolean isDeferredUnloadOverflow() {
        return deferredUnloadOverflow;
    }

    /**
     * Transitions {@code LIVE/RECONCILING -> FROZEN} and locks the Clipmap/streaming origin.
     *
     * @return {@code true} if state transitioned into {@link Mode#FROZEN}; {@code false} if already
     *     frozen
     */
    public synchronized boolean freeze(double x, double y, double z, long frameIndex) {
        if (mode == Mode.FROZEN) {
            return false;
        }
        this.originX = Double.isFinite(x) ? x : 0.0;
        this.originY = Double.isFinite(y) ? y : 64.0;
        this.originZ = Double.isFinite(z) ? z : 0.0;
        this.frozenAtFrame = frameIndex;
        this.deferredUnloadCount = 0;
        this.deferredUnloadOverflow = false;
        this.mode = Mode.FROZEN;
        return true;
    }

    /**
     * Transitions {@code FROZEN -> RECONCILING} so the next Render-Thread frame reconciles Clipmap
     * rings, residency, retention, and deferred unloads back to the live player position.
     *
     * @return {@code true} if state transitioned from {@link Mode#FROZEN}; {@code false} otherwise
     */
    public synchronized boolean unfreeze(long frameIndex) {
        if (mode != Mode.FROZEN) {
            return false;
        }
        this.unfrozenAtFrame = frameIndex;
        this.mode = Mode.RECONCILING;
        return true;
    }

    /**
     * Atomically consumes the {@link Mode#RECONCILING} flag and transitions back to {@link
     * Mode#LIVE}.
     *
     * @return {@code true} once after {@link #unfreeze(long)}, then {@code false}
     */
    public synchronized boolean consumeReconcilePending() {
        if (mode != Mode.RECONCILING) {
            return false;
        }
        this.mode = Mode.LIVE;
        return true;
    }

    /**
     * Records a chunk column {@code (chunkX, chunkZ)} unloaded by Vanilla while frozen so arena
     * eviction/rescue is deferred cleanly until unfreeze reconciliation.
     *
     * @return {@code true} if queued; {@code false} if not frozen, duplicate, or overflowed
     */
    public synchronized boolean recordDeferredUnload(int chunkX, int chunkZ) {
        if (mode != Mode.FROZEN) {
            return false;
        }
        long key = (((long) chunkX) << 32) | (chunkZ & 0xFFFFFFFFL);
        for (int i = 0; i < deferredUnloadCount; i++) {
            if (deferredUnloadKeys[i] == key) {
                return false;
            }
        }
        if (deferredUnloadCount >= MAX_DEFERRED_UNLOADS) {
            deferredUnloadOverflow = true;
            return false;
        }
        if (deferredUnloadCount == deferredUnloadKeys.length) {
            deferredUnloadKeys = Arrays.copyOf(deferredUnloadKeys, deferredUnloadKeys.length * 2);
        }
        deferredUnloadKeys[deferredUnloadCount++] = key;
        return true;
    }

    /**
     * Drains all deferred chunk unloads recorded while frozen to {@code consumer}.
     *
     * @return number of chunk columns drained
     */
    public synchronized int drainDeferredUnloads(DeferredUnloadConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer");
        int count = deferredUnloadCount;
        for (int i = 0; i < count; i++) {
            long key = deferredUnloadKeys[i];
            int cx = (int) (key >> 32);
            int cz = (int) key;
            consumer.accept(cx, cz);
        }
        deferredUnloadCount = 0;
        deferredUnloadOverflow = false;
        return count;
    }

    /** Unconditionally resets state to {@link Mode#LIVE} (used on world unload / reset). */
    public synchronized void reset() {
        this.mode = Mode.LIVE;
        this.originX = 0.0;
        this.originY = 0.0;
        this.originZ = 0.0;
        this.frozenAtFrame = 0L;
        this.unfrozenAtFrame = 0L;
        this.deferredUnloadCount = 0;
        this.deferredUnloadOverflow = false;
    }
}
