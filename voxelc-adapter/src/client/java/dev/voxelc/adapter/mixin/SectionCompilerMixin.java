package dev.voxelc.adapter.mixin;

import com.mojang.blaze3d.vertex.VertexSorting;
import dev.voxelc.adapter.ClientFrameLifecycleBridge;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Short-circuits Vanilla {@link SectionCompiler#compile} via {@code cir.setReturnValue(...)}
 * during active VoxelC takeover to prevent duplicate background CPU/VBO meshing, releasing cleanly
 * on {@code F8 -> OFF} and {@code F10} Diff View ({@code FR-4}). Parasitic {@code region}
 * extraction into VoxelC is removed; VoxelC streams sections directly via COW snapshots.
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
        ClientFrameLifecycleBridge.onSectionCompile(sectionPos, region, cir);
    }
}
