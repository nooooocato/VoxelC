package dev.voxelc.adapter.mixin.accessor;

import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link RenderType}'s underlying {@link RenderSetup} so VoxelC Stream 2 can resolve
 * {@code Sampler0} texture bindings without allocating per-draw uniform buffers.
 */
@Mixin(RenderType.class)
public interface RenderTypeAccessor {

    @Accessor("state")
    RenderSetup voxelc$getState();
}
