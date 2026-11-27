package dev.voxelc.adapter.mixin;

import dev.voxelc.adapter.VoxelCClientMod;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Notifies VoxelC of chunk unloads and world disconnects so arena residency stays coherent.
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {

    @Inject(method = "unload", at = @At("HEAD"))
    private void voxelc$onChunkUnload(LevelChunk chunk, CallbackInfo ci) {
        if (chunk != null) {
            VoxelCClientMod.onChunkUnload(chunk.getPos().x(), chunk.getPos().z());
        }
    }

    @Inject(method = "disconnect", at = @At("HEAD"))
    private void voxelc$onDisconnect(Component reason, CallbackInfo ci) {
        VoxelCClientMod.onWorldUnload();
    }
}
