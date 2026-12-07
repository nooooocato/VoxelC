package dev.voxelc.adapter.world;

import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.material.CutoutAlphaMaskRegistry;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.StampedLock;
import java.util.function.LongConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.LoggerFactory;

/**
 * Instance-scoped bridge for {@link dev.voxelc.adapter.mixin.SectionCompilerMixin}, owned by
 * {@code VoxelCClientRuntime} with lock-free atomic tracked-Y bounds and optimistic read lookups.
 */
public final class SectionCompileHooks {

    /**
     * Listener invoked when Minecraft compiles a 16x16x16 terrain section so {@link TerrainCoordinator}
     * can extract and mesh the section asynchronously.
     */
    @FunctionalInterface
    public interface SectionCompileListener {
        void onSectionCompile(SectionPos sectionPos, RenderSectionRegion region);
    }

    private volatile SectionCompileListener compileListener;
    private volatile boolean vanillaCompileShortCircuited;
    private final StampedLock knownNonEmptyLock = new StampedLock();
    private final LongOpenHashSet knownNonEmptySections = new LongOpenHashSet(4096);
    private final Set<Long> shortCircuitedSections = ConcurrentHashMap.newKeySet();
    private final AtomicInteger minTrackedSecY = new AtomicInteger(-4);
    private final AtomicInteger maxTrackedSecY = new AtomicInteger(20);

    public SectionCompileHooks() {
    }

    /** Registers the active {@link SectionCompileListener}. */
    public void setCompileListener(SectionCompileListener listener) {
        this.compileListener = listener;
    }

    /** Returns the currently registered {@link SectionCompileListener}, if any. */
    public SectionCompileListener compileListener() {
        return compileListener;
    }

    /** Dispatches a section compilation notification to the registered listener, if present. */
    public void onSectionCompile(SectionPos sectionPos, RenderSectionRegion region) {
        if (sectionPos != null && !vanillaCompileShortCircuited) {
            shortCircuitedSections.remove(sectionPos.asLong());
        }
        SectionCompileListener listener = compileListener;
        if (listener != null && sectionPos != null && region != null) {
            listener.onSectionCompile(sectionPos, region);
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

    /**
     * Returns whether a section was observed to contain at least one non-air block, allowing
     * {@code VanillaVisibilityBridge} to recover it if evicted or missed.
     */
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

    /**
     * Produces a lightweight {@link SectionCompiler.Results} when vanilla block/fluid meshing is
     * short-circuited during VoxelC takeover.
     */
    public SectionCompiler.Results compileLightweightResults(
            SectionPos sectionPos,
            RenderSectionRegion region
    ) {
        SectionCompiler.Results results = new SectionCompiler.Results();
        VisGraph visGraph = new VisGraph();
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
                if (state.isSolidRender()) {
                    visGraph.setOpaque(pos);
                }
                if (state.hasBlockEntity()) {
                    BlockEntity be = region.getBlockEntity(pos);
                    if (be != null) {
                        results.blockEntities.add(be);
                    }
                }
            }
            markSectionNonEmpty(sectionPos.asLong(), hasNonAir);
        }
        results.visibilitySet = visGraph.resolve();
        return results;
    }

    /** Installs the live {@link SectionCompiler} compile listener routing into {@link TerrainCoordinator}. */
    public static void installCompileHook(
            TerrainCoordinator terrainCoordinator,
            SectionCompileHooks compileHooks,
            CutoutAlphaMaskRegistry cutoutAlphaMaskRegistry,
            ResourcePackAssetContext assetContext) {
        java.util.Objects.requireNonNull(assetContext, "assetContext");
        final AtomicBoolean loggedFirst = new AtomicBoolean(false);
        compileHooks.setCompileListener((sectionPos, region) -> {
            if (loggedFirst.compareAndSet(false, true)) {
                LoggerFactory.getLogger(VoxelCCore.modId())
                        .info("VoxelC received first section compile hook at ({}, {}, {}).",
                                sectionPos.x(), sectionPos.y(), sectionPos.z());
            }
            int sx = sectionPos.x();
            int sy = sectionPos.y();
            int sz = sectionPos.z();
            long compileStartNanos = net.minecraft.util.Util.getNanos();
            boolean onRenderThread = false;
            try {
                Minecraft mc = Minecraft.getInstance();
                onRenderThread = mc != null && mc.isSameThread();
            } catch (Throwable _) {
            }
            java.util.function.Supplier<SubchunkExtractor.ExtractedSection> extractor = () -> {
                BlockModelLighter.enableCaching();
                try {
                    MinecraftSubchunkSource source =
                            new MinecraftSubchunkSource(sectionPos, region, assetContext, cutoutAlphaMaskRegistry);
                    return SubchunkExtractor.extract(source, source.biomePalette());
                } finally {
                    BlockModelLighter.clearCache();
                }
            };
            if (onRenderThread) {
                terrainCoordinator.enqueueSectionSync(sx, sy, sz, compileStartNanos, extractor);
            } else {
                boolean highPriority = terrainCoordinator.isWithinCameraRadius(sx, sy, sz, 2);
                terrainCoordinator.enqueueSection(sx, sy, sz, highPriority, compileStartNanos, extractor);
            }
        });
    }
}
