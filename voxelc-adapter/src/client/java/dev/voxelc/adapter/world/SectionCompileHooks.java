package dev.voxelc.adapter.world;

import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.RenderShape;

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
        SectionCompileListener listener = compileListener;
        if (listener != null && sectionPos != null && region != null) {
            listener.onSectionCompile(sectionPos, region);
        }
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
