package dev.voxelc.adapter.mixin;

import dev.voxelc.adapter.ClientFrameLifecycleBridge;
import dev.voxelc.adapter.world.LiveColumnArchivePolicy;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Forwards client lighting, biome replacement, and pre-teleport chunk-cache center shifts into
 * VoxelC's authoritative streaming and column-atomic {@code .vclod5} archive pipeline ({@code
 * FR-4}).
 */
@Mixin(ClientChunkCache.class)
public abstract class ClientChunkCacheMixin {

    @Shadow @Final private ClientLevel level;

    @Unique private boolean voxelc$hasViewCenter;

    @Unique private int voxelc$lastViewCenterX;

    @Unique private int voxelc$lastViewCenterZ;

    @Unique
    private int voxelc$storageRadius = LiveColumnArchivePolicy.calculateClientStorageRadius(12);

    @Inject(method = "<init>", at = @At("TAIL"))
    private void voxelc$onInit(ClientLevel level, int chunkDistance, CallbackInfo ci) {
        this.voxelc$storageRadius =
                LiveColumnArchivePolicy.calculateClientStorageRadius(chunkDistance);
    }

    @Inject(method = "updateViewRadius", at = @At("TAIL"))
    private void voxelc$onUpdateViewRadius(int chunkDistance, CallbackInfo ci) {
        this.voxelc$storageRadius =
                LiveColumnArchivePolicy.calculateClientStorageRadius(chunkDistance);
    }

    /**
     * Archives an unloading chunk column BEFORE {@code ClientChunkCache$Storage.drop} clears its
     * slot via {@code chunks.compareAndSet(idx, chunk, null)} (after which ScalableLux {@code
     * StarLightInterface.getAnyChunkNow} returns {@code null} and poisons underground sky light).
     */
    @Inject(method = "drop", at = @At("HEAD"))
    private void voxelc$beforeDrop(ChunkPos chunkPos, CallbackInfo ci) {
        if (chunkPos == null) {
            return;
        }
        ClientChunkCache self = (ClientChunkCache) (Object) this;
        LevelChunk chunk = self.getChunk(chunkPos.x(), chunkPos.z(), ChunkStatus.FULL, false);
        if (chunk != null) {
            ClientFrameLifecycleBridge.onChunkPreTeleportArchive(this.level, chunk);
        }
    }

    /**
     * Captures and unloads any loaded chunks that will fall outside {@code storage.inRange(cx, cz)}
     * BEFORE Vanilla updates {@code viewCenterX/Z} (after which {@code ClientChunkCache.drop()}
     * returns early without invoking {@code ClientLevel.unload()} and {@code queueLightRemoval()}
     * strips light data before ring-buffer {@code replace()} runs).
     */
    @Inject(method = "updateViewCenter", at = @At("HEAD"))
    private void voxelc$beforeUpdateViewCenter(int newX, int newZ, CallbackInfo ci) {
        if (!this.voxelc$hasViewCenter) {
            this.voxelc$hasViewCenter = true;
            this.voxelc$lastViewCenterX = newX;
            this.voxelc$lastViewCenterZ = newZ;
            ClientFrameLifecycleBridge.onInitialViewCenter(newX, newZ);
            return;
        }
        int prevX = this.voxelc$lastViewCenterX;
        int prevZ = this.voxelc$lastViewCenterZ;
        this.voxelc$lastViewCenterX = newX;
        this.voxelc$lastViewCenterZ = newZ;
        if (!LiveColumnArchivePolicy.shouldArchiveOnViewCenterShift(prevX, prevZ, newX, newZ)) {
            return;
        }
        ClientChunkCache self = (ClientChunkCache) (Object) this;
        int shiftCheb = Math.max(Math.abs(newX - prevX), Math.abs(newZ - prevZ));
        boolean teleportShift = shiftCheb >= 4;
        long startNanos = teleportShift ? 0L : System.nanoTime();
        LiveColumnArchivePolicy.forEachOutOfRangeColumnOnViewCenterShift(
                prevX,
                prevZ,
                newX,
                newZ,
                this.voxelc$storageRadius,
                (cx, cz) -> {
                    if (!teleportShift && (System.nanoTime() - startNanos) >= 2_000_000L) {
                        return;
                    }
                    LevelChunk chunk = self.getChunk(cx, cz, ChunkStatus.FULL, false);
                    if (chunk != null) {
                        ClientFrameLifecycleBridge.onChunkPreTeleportArchive(this.level, chunk);
                    }
                });
    }

    @Inject(method = "onLightUpdate", at = @At("TAIL"))
    private void voxelc$onLightUpdate(LightLayer layer, SectionPos pos, CallbackInfo ci) {
        ClientFrameLifecycleBridge.onLightUpdate(pos);
    }

    @Inject(method = "replaceBiomes", at = @At("TAIL"))
    private void voxelc$onReplaceBiomes(
            int chunkX, int chunkZ, FriendlyByteBuf buffer, CallbackInfo ci) {
        ClientFrameLifecycleBridge.onBiomesReplaced(chunkX, chunkZ);
    }
}
