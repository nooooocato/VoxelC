package dev.voxelc.adapter.mixin;

import com.mojang.blaze3d.vertex.VertexSorting;
import dev.voxelc.adapter.VoxelCClientMod;
import dev.voxelc.adapter.control.VoxelCControlController;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hooks Minecraft 26.3 {@link SectionCompiler#compile} to forward section extraction notifications
 * and suppress vanilla full-block meshing when VoxelC vanilla suppression is effective (Spec 3.7).
 */
@Mixin(SectionCompiler.class)
public abstract class SectionCompilerMixin {

    /**
     * Listener invoked at {@link SectionCompiler#compile} HEAD so {@code TerrainCoordinator}
     * can extract and mesh the compiled section asynchronously.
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

    @Unique
    private static volatile SectionCompileListener voxelc$compileListener;

    /**
     * Registers the active {@link SectionCompileListener} (typically wired by {@code VoxelCLiveRenderer}).
     *
     * @param listener compile listener, or {@code null} to clear
     */
    public static void setCompileListener(SectionCompileListener listener) {
        voxelc$compileListener = listener;
    }

    /**
     * Pure suppression predicate exposed for headless unit testing.
     *
     * @param suppressionEffective whether VoxelC vanilla suppression is active
     * @param originalShape        vanilla {@link BlockState#getRenderShape()}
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

    @Inject(method = "compile", at = @At("HEAD"))
    private void voxelc$onSectionCompile(
            SectionPos sectionPos,
            RenderSectionRegion region,
            VertexSorting vertexSorting,
            SectionBufferBuilderPack pack,
            CallbackInfoReturnable<SectionCompiler.Results> cir
    ) {
        SectionCompileListener listener = voxelc$compileListener;
        if (listener != null && sectionPos != null && region != null) {
            listener.onSectionCompile(sectionPos, region);
        }
    }

    @Redirect(
            method = "compile",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/state/BlockState;getRenderShape()Lnet/minecraft/world/level/block/RenderShape;"
            )
    )
    private RenderShape voxelc$redirectGetRenderShape(BlockState state) {
        VoxelCControlController ctrl = VoxelCClientMod.controller();
        boolean effective = ctrl != null && ctrl.isVanillaSuppressionEffective();
        return resolveSuppressedRenderShape(effective, state.getRenderShape(), state.hasBlockEntity());
    }
}
