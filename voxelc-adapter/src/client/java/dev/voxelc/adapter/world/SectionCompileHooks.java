package dev.voxelc.adapter.world;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.StampedLock;
import java.util.function.LongConsumer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.VisibilitySet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Instance-scoped Vanilla {@link SectionCompiler} short-circuit controller for
 * {@link dev.voxelc.adapter.mixin.SectionCompilerMixin}, owned by {@code VoxelCClientRuntime}
 * ({@code FR-4}).
 *
 * <p>Parasitic {@link RenderSectionRegion} extraction into VoxelC's mesher is removed; world
 * streaming is driven strictly by {@link dev.voxelc.core.streaming.WorldStreamingScheduler} +
 * main-thread COW {@link CowSectionSnapshot}. This controller solely suppresses duplicate Vanilla
 * CPU/VBO meshing via {@code cir.setReturnValue(...)} during active VoxelC takeover and tracks
 * short-circuited sections for paced Vanilla rebuild upon {@code F8 -> OFF} or {@code F10} Diff View.
 */
public final class SectionCompileHooks {

    private volatile boolean vanillaCompileShortCircuited;
    private final StampedLock knownNonEmptyLock = new StampedLock();
    private final LongOpenHashSet knownNonEmptySections = new LongOpenHashSet(4096);
    private final Set<Long> shortCircuitedSections = ConcurrentHashMap.newKeySet();
    private final AtomicInteger minTrackedSecY = new AtomicInteger(-4);
    private final AtomicInteger maxTrackedSecY = new AtomicInteger(20);

    public SectionCompileHooks() {
    }

    /**
     * Records that Vanilla ran a full {@link SectionCompiler#compile} while short-circuiting was
     * disabled ({@code OFF} or {@code F10}), clearing any pending paced rebuild entry.
     */
    public void onVanillaSectionCompiled(SectionPos sectionPos) {
        if (sectionPos != null && !vanillaCompileShortCircuited) {
            shortCircuitedSections.remove(sectionPos.asLong());
        }
    }

    /**
     * Pure predicate determining whether vanilla {@link SectionCompiler#compile} block/fluid meshing
     * should be short-circuited for the current frame state.
     */
    public static boolean shouldShortCircuitVanillaCompile(
            boolean viewModeEnabled,
            boolean takeoverReady,
            boolean diffCompareActive
    ) {
        return viewModeEnabled && takeoverReady && !diffCompareActive;
    }

    /** Updates the vanilla compile short-circuit state used by {@code SectionCompilerMixin}. */
    public void setVanillaCompileShortCircuited(boolean shortCircuited) {
        this.vanillaCompileShortCircuited = shortCircuited;
    }

    /** Returns whether vanilla {@link SectionCompiler#compile} is currently short-circuited. */
    public boolean isVanillaCompileShortCircuited() {
        return vanillaCompileShortCircuited;
    }

    /** Atomically updates tracked Y bounds and records section non-empty presence. */
    public void markSectionNonEmpty(long sectionNode, boolean nonEmpty) {
        int sy = SectionPos.y(sectionNode);
        minTrackedSecY.accumulateAndGet(sy, Math::min);
        maxTrackedSecY.accumulateAndGet(sy, Math::max);
        if (isSectionKnownNonEmpty(sectionNode) == nonEmpty) {
            return;
        }
        long stamp = knownNonEmptyLock.writeLock();
        try {
            if (nonEmpty) {
                knownNonEmptySections.add(sectionNode);
            } else {
                knownNonEmptySections.remove(sectionNode);
            }
        } finally {
            knownNonEmptyLock.unlockWrite(stamp);
        }
    }

    /** Returns current minimum tracked section Y. */
    public int minTrackedSecY() {
        return minTrackedSecY.get();
    }

    /** Returns current maximum tracked section Y. */
    public int maxTrackedSecY() {
        return maxTrackedSecY.get();
    }

    /** Returns whether a section was observed to contain at least one non-air block. */
    public boolean isSectionKnownNonEmpty(long sectionNode) {
        long stamp = knownNonEmptyLock.tryOptimisticRead();
        if (stamp != 0L) {
            try {
                boolean present = knownNonEmptySections.contains(sectionNode);
                if (knownNonEmptyLock.validate(stamp)) {
                    return present;
                }
            } catch (ArrayIndexOutOfBoundsException _) {
                // Concurrent rehash in progress; fall back to read lock.
            }
        }
        stamp = knownNonEmptyLock.readLock();
        try {
            return knownNonEmptySections.contains(sectionNode);
        } finally {
            knownNonEmptyLock.unlockRead(stamp);
        }
    }

    /** Visits every known-non-empty packed section coordinate without boxing under a shared read lock. */
    public void forEachKnownNonEmpty(LongConsumer consumer) {
        long stamp = knownNonEmptyLock.readLock();
        try {
            LongIterator it = knownNonEmptySections.iterator();
            while (it.hasNext()) {
                consumer.accept(it.nextLong());
            }
        } finally {
            knownNonEmptyLock.unlockRead(stamp);
        }
    }

    /** Clears recorded non-empty and short-circuited section flags on world unload or renderer close. */
    public void clearKnownNonEmptySections() {
        long stamp = knownNonEmptyLock.writeLock();
        try {
            knownNonEmptySections.clear();
        } finally {
            knownNonEmptyLock.unlockWrite(stamp);
        }
        shortCircuitedSections.clear();
        minTrackedSecY.set(-4);
        maxTrackedSecY.set(20);
    }

    /** Removes unloaded chunk-column sections in O(Y) direct lookups instead of O(N) table scans. */
    public void onChunkColumnUnload(int chunkX, int chunkZ) {
        int minY = minTrackedSecY.get();
        int maxY = maxTrackedSecY.get();
        long stamp = knownNonEmptyLock.writeLock();
        try {
            if (!knownNonEmptySections.isEmpty()) {
                for (int sy = minY; sy <= maxY; sy++) {
                    knownNonEmptySections.remove(SectionPos.asLong(chunkX, sy, chunkZ));
                }
            }
        } finally {
            knownNonEmptyLock.unlockWrite(stamp);
        }
        if (!shortCircuitedSections.isEmpty()) {
            for (int sy = minY; sy <= maxY; sy++) {
                shortCircuitedSections.remove(SectionPos.asLong(chunkX, sy, chunkZ));
            }
        }
    }

    /** Returns whether any sections remain queued for vanilla rebuild after short-circuiting ends. */
    public boolean hasShortCircuitedSections() {
        return !shortCircuitedSections.isEmpty();
    }

    /** Returns the number of short-circuited sections still awaiting paced vanilla rebuild. */
    public int shortCircuitedSectionCount() {
        return shortCircuitedSections.size();
    }

    /** Drains all section nodes that were short-circuited while vanilla compile suppression was active. */
    public long[] drainShortCircuitedSections() {
        return drainShortCircuitedSections(Integer.MAX_VALUE);
    }

    /** Drains up to {@code maxCount} short-circuited section nodes for paced vanilla rebuilds. */
    public long[] drainShortCircuitedSections(int maxCount) {
        if (maxCount <= 0 || shortCircuitedSections.isEmpty()) {
            return new long[0];
        }
        int limit = Math.min(maxCount, shortCircuitedSections.size());
        long[] out = new long[limit];
        int count = 0;
        var it = shortCircuitedSections.iterator();
        while (count < limit && it.hasNext()) {
            Long node = it.next();
            if (node != null && shortCircuitedSections.remove(node)) {
                out[count++] = node;
            }
        }
        return count == out.length ? out : java.util.Arrays.copyOf(out, count);
    }

    private static final VisibilitySet ALL_VISIBLE_SET = createAllVisibleSet();

    private static VisibilitySet createAllVisibleSet() {
        VisibilitySet set = new VisibilitySet();
        set.setAll(true);
        return set;
    }

    /**
     * Produces a lightweight {@link SectionCompiler.Results} when vanilla block/fluid meshing is
     * short-circuited during VoxelC takeover, retaining only {@link BlockEntity} references with a
     * shared {@code ALL_VISIBLE} {@link VisibilitySet} (zero {@code VisGraph} flood-fill churn).
     */
    public SectionCompiler.Results compileLightweightResults(
            SectionPos sectionPos,
            RenderSectionRegion region
    ) {
        SectionCompiler.Results results = new SectionCompiler.Results();
        if (sectionPos != null && region != null) {
            shortCircuitedSections.add(sectionPos.asLong());
            boolean hasNonAir = false;
            BlockPos minPos = sectionPos.origin();
            BlockPos maxPos = minPos.offset(15, 15, 15);
            for (BlockPos pos : BlockPos.betweenClosed(minPos, maxPos)) {
                BlockState state = region.getBlockState(pos);
                if (state.isAir()) {
                    continue;
                }
                hasNonAir = true;
                if (state.hasBlockEntity()) {
                    BlockEntity be = region.getBlockEntity(pos);
                    if (be != null) {
                        results.blockEntities.add(be);
                    }
                }
            }
            markSectionNonEmpty(sectionPos.asLong(), hasNonAir);
        }
        results.visibilitySet = ALL_VISIBLE_SET;
        return results;
    }
}
