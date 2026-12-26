package dev.voxelc.adapter;

import dev.voxelc.api.ConfigTable;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.server.packs.resources.ResourceManager;

/**
 * Ordered client lifecycle participant notified on the 4 genuine 1-to-N cold-path events: resource
 * reloads (optional off-main-thread {@link #prepareResourceReload} followed by synchronous {@link
 * #onResourceReload} apply), world unloads / dimension transitions, chunk column unloads, and
 * runtime configuration changes.
 */
public interface ClientLifecycleParticipant {

    /**
     * Context passed synchronously across ordered participants during a client resource reload.
     *
     * <p>Participant #1 advances {@code TerrainCoordinator.worldEpoch} first before Participant #3
     * reloads {@code ResourcePackAssetContext} (which marks {@link #markMicroLodRequiresRemesh()}
     * if compiled Micro-LOD GPU Slang tables changed so downstream {@code ShaderPipelineManager}
     * participants can queue an asynchronous recompile).
     */
    final class ReloadContext {
        private final long frameIndex;
        private final long atlasViewHandle;
        private final long atlasSamplerHandle;
        private final ResourceManager resourceManager;
        private final Map<ClientLifecycleParticipant, Object> preparedByParticipant;
        private boolean microLodRequiresRemesh;

        public ReloadContext(
                long frameIndex,
                long atlasViewHandle,
                long atlasSamplerHandle,
                boolean microLodRequiresRemesh,
                ResourceManager resourceManager) {
            this(
                    frameIndex,
                    atlasViewHandle,
                    atlasSamplerHandle,
                    microLodRequiresRemesh,
                    resourceManager,
                    Map.of());
        }

        public ReloadContext(
                long frameIndex,
                long atlasViewHandle,
                long atlasSamplerHandle,
                boolean microLodRequiresRemesh,
                ResourceManager resourceManager,
                Map<ClientLifecycleParticipant, Object> preparedByParticipant) {
            this.frameIndex = frameIndex;
            this.atlasViewHandle = atlasViewHandle;
            this.atlasSamplerHandle = atlasSamplerHandle;
            this.microLodRequiresRemesh = microLodRequiresRemesh;
            this.resourceManager = resourceManager;
            this.preparedByParticipant =
                    preparedByParticipant != null ? preparedByParticipant : new IdentityHashMap<>();
        }

        public long frameIndex() {
            return frameIndex;
        }

        public long atlasViewHandle() {
            return atlasViewHandle;
        }

        public long atlasSamplerHandle() {
            return atlasSamplerHandle;
        }

        public boolean microLodRequiresRemesh() {
            return microLodRequiresRemesh;
        }

        public ResourceManager resourceManager() {
            return resourceManager;
        }

        /**
         * Returns the off-thread prepared payload produced by {@code participant}, or {@code null}.
         */
        public Object preparedData(ClientLifecycleParticipant participant) {
            return participant != null ? preparedByParticipant.get(participant) : null;
        }

        /** Marks that Micro-LOD table compilation changed and requires an async shader reload. */
        public void markMicroLodRequiresRemesh() {
            this.microLodRequiresRemesh = true;
        }
    }

    /**
     * Optional off-main-thread preparation executed on Minecraft's {@code backgroundExecutor}
     * during {@link net.minecraft.server.packs.resources.PreparableReloadListener#reload}. Must not
     * mutate live render-thread or Vulkan state; return an immutable prepared payload to be swapped
     * atomically inside {@link #onResourceReload(ReloadContext)}.
     */
    default Object prepareResourceReload(ResourceManager resourceManager) {
        return null;
    }

    /** Invoked synchronously on the render thread after {@code ATLAS} and {@code MODELS} reload. */
    default void onResourceReload(ReloadContext context) {}

    /**
     * Invoked synchronously on dimension change, server disconnect, or singleplayer save-and-quit.
     */
    default void onWorldUnload() {}

    /** Invoked synchronously when a chunk column {@code (chunkX, chunkZ)} unloads. */
    default void onChunkUnload(int chunkX, int chunkZ) {}

    /** Invoked synchronously when runtime {@link ConfigTable} settings change. */
    default void onConfigChanged(ConfigTable config) {}
}
