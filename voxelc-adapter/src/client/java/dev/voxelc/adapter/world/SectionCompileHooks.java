package dev.voxelc.adapter.world;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Non-Mixin bridge for {@link dev.voxelc.adapter.mixin.SectionCompilerMixin}, keeping all Mixin
 * classes free of non-private static methods and public nested types.
 */
public final class SectionCompileHooks {

    /**
     * Listener invoked when Minecraft compiles a 16x16x16 terrain section so {@link TerrainCoordinator}
     * can extract and mesh the section asynchronously.
     */
    @FunctionalInterface
    public interface SectionCompileListener {
        /**
         * Called when Minecraft compiles a 16x16x16 terrain section.
         *
         * @param sectionPos world section coordinates
         * @param region     read-only section region snapshot
         */
        void onSectionCompile(SectionPos sectionPos, RenderSectionRegion region);
    }

    private static volatile SectionCompileListener compileListener;
    private static volatile boolean vanillaCompileShortCircuited;
    private static final Set<Long> KNOWN_NON_EMPTY_SECTIONS = ConcurrentHashMap.newKeySet();
    private static final Set<Long> SHORT_CIRCUITED_SECTIONS = ConcurrentHashMap.newKeySet();
    private static volatile int minTrackedSecY = -4;
    private static volatile int maxTrackedSecY = 20;

    private SectionCompileHooks() {
    }

    /**
     * Registers the active {@link SectionCompileListener}.
     *
     * @param listener compile listener, or {@code null} to clear
     */
    public static void setCompileListener(SectionCompileListener listener) {
        compileListener = listener;
    }

    /**
     * Returns the currently registered {@link SectionCompileListener}, if any.
     *
     * @return active listener, or {@code null}
     */
    public static SectionCompileListener compileListener() {
        return compileListener;
    }

    /**
     * Dispatches a section compilation notification to the registered listener, if present.
     *
     * @param sectionPos world section coordinates
     * @param region     read-only section region snapshot
     */
    public static void onSectionCompile(SectionPos sectionPos, RenderSectionRegion region) {
        if (sectionPos != null && !vanillaCompileShortCircuited) {
            SHORT_CIRCUITED_SECTIONS.remove(sectionPos.asLong());
        }
        SectionCompileListener listener = compileListener;
        if (listener != null && sectionPos != null && region != null) {
            listener.onSectionCompile(sectionPos, region);
        }
    }

    /**
     * Pure predicate determining whether vanilla {@link SectionCompiler#compile} block/fluid meshing
     * should be short-circuited for the current frame state.
     *
     * @param viewModeEnabled   whether VoxelC is enabled and backend is active
     * @param takeoverReady     whether VoxelC has completed initial terrain takeover
     * @param diffCompareActive whether F10 Vanilla Diff comparison mode is active
     * @return {@code true} if vanilla block/fluid meshing should be skipped
     */
    public static boolean shouldShortCircuitVanillaCompile(
            boolean viewModeEnabled,
            boolean takeoverReady,
            boolean diffCompareActive
    ) {
        return viewModeEnabled && takeoverReady && !diffCompareActive;
    }

    /**
     * Updates the global vanilla compile short-circuit state used by {@code SectionCompilerMixin}.
     *
     * @param shortCircuited {@code true} to skip vanilla block/fluid meshing
     */
    public static void setVanillaCompileShortCircuited(boolean shortCircuited) {
        vanillaCompileShortCircuited = shortCircuited;
    }

    /**
     * Returns whether vanilla {@link SectionCompiler#compile} is currently short-circuited.
     *
     * @return {@code true} if vanilla block/fluid meshing is skipped
     */
    public static boolean isVanillaCompileShortCircuited() {
        return vanillaCompileShortCircuited;
    }

    public static void markSectionNonEmpty(long sectionNode, boolean nonEmpty) {
        int sy = SectionPos.y(sectionNode);
        if (sy < minTrackedSecY) {
            minTrackedSecY = sy;
        }
        if (sy > maxTrackedSecY) {
            maxTrackedSecY = sy;
        }
        if (nonEmpty) {
            KNOWN_NON_EMPTY_SECTIONS.add(sectionNode);
        } else {
            KNOWN_NON_EMPTY_SECTIONS.remove(sectionNode);
        }
    }

    /**
     * Returns whether a short-circuited section was observed to contain at least one non-air block,
     * allowing {@code VanillaVisibilityBridge} to recover it if evicted or missed.
     */
    public static boolean isSectionKnownNonEmpty(long sectionNode) {
        return KNOWN_NON_EMPTY_SECTIONS.contains(sectionNode);
    }

    /** Clears recorded non-empty and short-circuited section flags on world unload or renderer close. */
    public static void clearKnownNonEmptySections() {
        KNOWN_NON_EMPTY_SECTIONS.clear();
        SHORT_CIRCUITED_SECTIONS.clear();
        minTrackedSecY = -4;
        maxTrackedSecY = 20;
    }

    /** Removes unloaded chunk-column sections in O(Y) direct lookups instead of O(N) table scans. */
    public static void onChunkColumnUnload(int chunkX, int chunkZ) {
        if (KNOWN_NON_EMPTY_SECTIONS.isEmpty() && SHORT_CIRCUITED_SECTIONS.isEmpty()) {
            return;
        }
        int minY = minTrackedSecY;
        int maxY = maxTrackedSecY;
        for (int sy = minY; sy <= maxY; sy++) {
            long node = SectionPos.asLong(chunkX, sy, chunkZ);
            KNOWN_NON_EMPTY_SECTIONS.remove(node);
            SHORT_CIRCUITED_SECTIONS.remove(node);
        }
    }

    /** Drains all section nodes that were short-circuited while vanilla compile suppression was active. */
    public static long[] drainShortCircuitedSections() {
        if (SHORT_CIRCUITED_SECTIONS.isEmpty()) {
            return new long[0];
        }
        Long[] boxed = SHORT_CIRCUITED_SECTIONS.toArray(Long[]::new);
        long[] out = new long[boxed.length];
        int count = 0;
        for (Long node : boxed) {
            if (node != null && SHORT_CIRCUITED_SECTIONS.remove(node)) {
                out[count++] = node;
            }
        }
        return count == out.length ? out : java.util.Arrays.copyOf(out, count);
    }

    /**
     * Produces a lightweight {@link SectionCompiler.Results} when vanilla block/fluid meshing is
     * short-circuited during VoxelC takeover, preserving {@code VisibilitySet} and
     * {@link BlockEntity} collection with zero {@code BufferBuilder}/{@code MeshData} allocation.
     *
     * @param sectionPos world section coordinates
     * @param region     read-only section region snapshot
     * @return lightweight compile results with empty rendered layers
     */
    public static SectionCompiler.Results compileLightweightResults(
            SectionPos sectionPos,
            RenderSectionRegion region
    ) {
        SectionCompiler.Results results = new SectionCompiler.Results();
        VisGraph visGraph = new VisGraph();
        if (sectionPos != null && region != null) {
            SHORT_CIRCUITED_SECTIONS.add(sectionPos.asLong());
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

    /**
     * Pure suppression predicate exposed for Mixin redirection and headless unit testing.
     *
     * @param suppressionEffective whether VoxelC vanilla suppression is active
     * @param originalShape        vanilla {@code BlockState.getRenderShape()}
     * @param hasBlockEntity       whether the block owns a BlockEntity
     * @return resulting {@link RenderShape}
     */
    public static RenderShape resolveSuppressedRenderShape(
            boolean suppressionEffective,
            RenderShape originalShape,
            boolean hasBlockEntity
    ) {
        if (suppressionEffective && originalShape == RenderShape.MODEL && !hasBlockEntity) {
            return RenderShape.INVISIBLE;
        }
        return originalShape;
    }
}
