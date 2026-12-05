package dev.voxelc.adapter.mixin.accessor;

import net.minecraft.client.renderer.rendertype.LayeringTransform;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link RenderSetup#layeringTransform} so VoxelC Stream 2 can apply matching Reversed-Z
 * depth bias tiers for {@code VIEW_OFFSET_Z_LAYERING} decals and entity shadows.
 */
@Mixin(RenderSetup.class)
public interface RenderSetupAccessor {

    @Accessor("layeringTransform")
    LayeringTransform voxelc$getLayeringTransform();
}
