package dev.voxelc.adapter.mixin;

import dev.voxelc.adapter.ClientFrameLifecycleBridge;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Forwards client lighting updates into VoxelC's authoritative {@code WorldStreamingScheduler}
 * ({@code FR-4}).
 */
@Mixin(ClientChunkCache.class)
public abstract class ClientChunkCacheMixin {

    @Inject(method = "onLightUpdate", at = @At("TAIL"))
    private void voxelc$onLightUpdate(LightLayer layer, SectionPos pos, CallbackInfo ci) {
        ClientFrameLifecycleBridge.onLightUpdate(pos);
    }
}
