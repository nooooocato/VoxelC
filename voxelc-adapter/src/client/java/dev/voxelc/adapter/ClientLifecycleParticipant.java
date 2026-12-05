package dev.voxelc.adapter;

import dev.voxelc.core.config.TerrainConfig;
import net.minecraft.server.packs.resources.ResourceManager;

/**
 * Ordered client lifecycle participant notified synchronously on the 4 genuine 1-to-N cold-path
 * events: resource reloads, world unloads / dimension transitions, chunk column unloads, and
 * runtime configuration changes.
 */
public interface ClientLifecycleParticipant {

    /**
     * Context passed synchronously across ordered participants during a client resource reload.
     *
     * <p>Participant #1 advances {@code TerrainCoordinator.worldEpoch} first before Participant #3
     * reloads {@code ResourcePackAssetContext} (which marks {@link #markMicroLodRequiresRemesh()} if
     * compiled Micro-LOD GPU Slang tables changed so downstream {@code ShaderPipelineManager}
     * participants can queue an asynchronous recompile).
     */
    final class ReloadContext {
        private final long frameIndex;
        private final long atlasViewHandle;
        private final long atlasSamplerHandle;
        private final ResourceManager resourceManager;
        private boolean microLodRequiresRemesh;

        public ReloadContext(
                long frameIndex,
                long atlasViewHandle,
                long atlasSamplerHandle,
                boolean microLodRequiresRemesh,
                ResourceManager resourceManager
        ) {
            this.frameIndex = frameIndex;
            this.atlasViewHandle = atlasViewHandle;
            this.atlasSamplerHandle = atlasSamplerHandle;
            this.microLodRequiresRemesh = microLodRequiresRemesh;
            this.resourceManager = resourceManager;
        }

        public long frameIndex() { return frameIndex; }
        public long atlasViewHandle() { return atlasViewHandle; }
        public long atlasSamplerHandle() { return atlasSamplerHandle; }
        public boolean microLodRequiresRemesh() { return microLodRequiresRemesh; }
        public ResourceManager resourceManager() { return resourceManager; }

        /** Marks that Micro-LOD table compilation changed and requires an async shader reload. */
        public void markMicroLodRequiresRemesh() {
            this.microLodRequiresRemesh = true;
        }
    }

    /** Invoked synchronously on the render thread after {@code ATLAS} and {@code MODELS} reload. */
    default void onResourceReload(ReloadContext context) {
    }

    /** Invoked synchronously on dimension change, server disconnect, or singleplayer save-and-quit. */
    default void onWorldUnload() {
    }

    /** Invoked synchronously when a chunk column {@code (chunkX, chunkZ)} unloads. */
    default void onChunkUnload(int chunkX, int chunkZ) {
    }

    /** Invoked synchronously when runtime {@link TerrainConfig} settings change. */
    default void onConfigChanged(TerrainConfig config) {
    }
}
