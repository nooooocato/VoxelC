package dev.voxelc.adapter.mixin;

import com.mojang.blaze3d.vertex.VertexSorting;
import dev.voxelc.adapter.VoxelCClientMod;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.world.SectionCompileHooks;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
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

    @Inject(method = "compile", at = @At("HEAD"))
    private void voxelc$onSectionCompile(
            SectionPos sectionPos,
            RenderSectionRegion region,
            VertexSorting vertexSorting,
            SectionBufferBuilderPack pack,
            CallbackInfoReturnable<SectionCompiler.Results> cir
    ) {
        SectionCompileHooks.onSectionCompile(sectionPos, region);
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
        return SectionCompileHooks.resolveSuppressedRenderShape(
                effective, state.getRenderShape(), state.hasBlockEntity());
    }
}
