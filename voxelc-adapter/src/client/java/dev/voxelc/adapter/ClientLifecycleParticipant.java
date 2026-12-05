package dev.voxelc.adapter;

import net.minecraft.server.packs.resources.ResourceManager;

/**
 * Ordered client lifecycle participant notified synchronously on Fabric {@code v1} resource reloads
 * and world unload / dimension transitions.
 */
public interface ClientLifecycleParticipant {

    /**
     * Immutable context for a client resource reload event.
     *
     * @param frameIndex           authoritative monotonic frame index for deferred bindless reclamation
     * @param atlasViewHandle      unwrapped block atlas {@code VkImageView} handle ({@code 0L} if unavailable)
     * @param atlasSamplerHandle   unwrapped block atlas {@code VkSampler} handle ({@code 0L} if unavailable)
     * @param microLodRequiresRemesh whether {@code MicroLodGsonLoader} changed the compiled GPU Slang table
     * @param resourceManager      active Minecraft {@link ResourceManager} (nullable in headless tests)
     */
    record ReloadContext(
            long frameIndex,
            long atlasViewHandle,
            long atlasSamplerHandle,
            boolean microLodRequiresRemesh,
            ResourceManager resourceManager
    ) {
    }

    /** Invoked synchronously on the render thread after {@code ATLAS} and {@code MODELS} reload. */
    default void onResourceReload(ReloadContext context) {
    }

    /** Invoked synchronously on dimension change, server disconnect, or singleplayer save-and-quit. */
    default void onWorldUnload() {
    }
}
