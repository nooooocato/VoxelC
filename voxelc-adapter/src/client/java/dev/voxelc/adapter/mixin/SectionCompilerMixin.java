package dev.voxelc.adapter.mixin;

import com.mojang.blaze3d.vertex.VertexSorting;
import dev.voxelc.adapter.world.SectionCompileHooks;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hooks Minecraft 26.3 {@link SectionCompiler#compile} to forward section extraction notifications
 * to VoxelC. Vanilla terrain drawing suppression is handled at draw time by
 * {@link ChunkSectionsToRenderMixin} so switching back to {@code OFF} is instantaneous with zero
 * hollow vanilla sections.
 */
@Mixin(SectionCompiler.class)
public abstract class SectionCompilerMixin {

    @Inject(method = "compile", at = @At("HEAD"), cancellable = true)
    private void voxelc$onSectionCompile(
            SectionPos sectionPos,
            RenderSectionRegion region,
            VertexSorting vertexSorting,
            SectionBufferBuilderPack pack,
            CallbackInfoReturnable<SectionCompiler.Results> cir
    ) {
        SectionCompileHooks.onSectionCompile(sectionPos, region);
        if (SectionCompileHooks.isVanillaCompileShortCircuited()) {
            cir.setReturnValue(SectionCompileHooks.compileLightweightResults(sectionPos, region));
        }
    }
}
