package dev.voxelc.adapter.mixin;

import dev.voxelc.adapter.ClientFrameLifecycleBridge;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Authoritative event-driven world streaming hooks on {@link ClientLevel}: chunk load/unload,
 * block/section dirty notifications, and world disconnect ({@code FR-4}).
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {

    @Inject(method = "onChunkLoaded", at = @At("TAIL"))
    private void voxelc$onChunkLoaded(ChunkPos chunkPos, CallbackInfo ci) {
        ClientFrameLifecycleBridge.onChunkLoaded((ClientLevel) (Object) this, chunkPos);
    }

    @Inject(method = "unload", at = @At("HEAD"))
    private void voxelc$onChunkUnload(LevelChunk chunk, CallbackInfo ci) {
        ClientFrameLifecycleBridge.onChunkUnload((ClientLevel) (Object) this, chunk);
    }

    @Inject(method = "setBlocksDirty", at = @At("HEAD"))
    private void voxelc$onSetBlocksDirty(
            BlockPos pos, BlockState oldState, BlockState newState, CallbackInfo ci) {
        ClientFrameLifecycleBridge.onBlockDirty(pos);
    }

    @Inject(method = "setSectionDirtyWithNeighbors", at = @At("HEAD"))
    private void voxelc$onSetSectionDirtyWithNeighbors(int sx, int sy, int sz, CallbackInfo ci) {
        ClientFrameLifecycleBridge.onSectionDirtyWithNeighbors(sx, sy, sz);
    }

    @Inject(method = "setSectionRangeDirty", at = @At("HEAD"))
    private void voxelc$onSetSectionRangeDirty(
            int minX, int minY, int minZ, int maxX, int maxY, int maxZ, CallbackInfo ci) {
        ClientFrameLifecycleBridge.onSectionRangeDirty(minX, minY, minZ, maxX, maxY, maxZ);
    }

    @Inject(method = "disconnect", at = @At("HEAD"))
    private void voxelc$onDisconnect(Component reason, CallbackInfo ci) {
        ClientFrameLifecycleBridge.onWorldUnload();
    }
}
