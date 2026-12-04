package dev.voxelc.adapter;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.config.MicroLodGsonLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;

/**
 * Coordinates Fabric {@code v1} {@link net.fabricmc.fabric.api.resource.v1.ResourceLoader} resource
 * reloads and synchronous world/dimension unload notifications across an ordered list of
 * {@link ClientLifecycleParticipant}s.
 */
public final class ClientResourceReloadCoordinator implements ResourceManagerReloadListener {

    private final LongSupplier frameIndexSupplier;
    private final Supplier<RenderpearlCameraExtractor.SamplerHandles> atlasHandlesSupplier;
    private final MicroLodGsonLoader microLodLoader;
    private final Function<ResourceManager, List<String>> overlayCollector;
    private final Path userConfigPath;
    private final List<ClientLifecycleParticipant> participants;

    /** Creates a coordinator using live resource-pack collection from {@link ResourceManager}. */
    public ClientResourceReloadCoordinator(
            LongSupplier frameIndexSupplier,
            Supplier<RenderpearlCameraExtractor.SamplerHandles> atlasHandlesSupplier,
            MicroLodGsonLoader microLodLoader,
            List<ClientLifecycleParticipant> participants) {
        this(frameIndexSupplier, atlasHandlesSupplier, microLodLoader, null, null, participants);
    }

    /** Creates a coordinator with injectable overlay loader and user config path for unit testing. */
    public ClientResourceReloadCoordinator(
            LongSupplier frameIndexSupplier,
            Supplier<RenderpearlCameraExtractor.SamplerHandles> atlasHandlesSupplier,
            MicroLodGsonLoader microLodLoader,
            Function<ResourceManager, List<String>> overlayCollector,
            Path userConfigPath,
            List<ClientLifecycleParticipant> participants) {
        this.frameIndexSupplier = Objects.requireNonNull(frameIndexSupplier, "frameIndexSupplier");
        this.atlasHandlesSupplier = Objects.requireNonNull(atlasHandlesSupplier, "atlasHandlesSupplier");
        this.microLodLoader = Objects.requireNonNull(microLodLoader, "microLodLoader");
        this.overlayCollector = overlayCollector;
        this.userConfigPath = userConfigPath;
        this.participants = List.copyOf(Objects.requireNonNull(participants, "participants"));
    }

    @Override
    public void onResourceManagerReload(ResourceManager resourceManager) {
        triggerResourceReload(resourceManager);
    }

    /** Executes an ordered reload when fallback atlas-handle diff detection detects a change. */
    public void onFallbackAtlasChanged() {
        triggerResourceReload(null);
    }

    /** Runs the ordered {@link ClientLifecycleParticipant#onResourceReload} sequence. */
    public void triggerResourceReload(ResourceManager resourceManager) {
        long frameIndex = Math.max(0L, frameIndexSupplier.getAsLong());
        RenderpearlCameraExtractor.SamplerHandles atlas = atlasHandlesSupplier.get();
        long atlasView = atlas != null ? atlas.imageViewHandle() : 0L;
        long atlasSampler = atlas != null ? atlas.samplerHandle() : 0L;

        MicroLodGsonLoader.ReloadResult lodResult = reloadMicroLod(resourceManager);
        ClientLifecycleParticipant.ReloadContext context = new ClientLifecycleParticipant.ReloadContext(
                frameIndex, atlasView, atlasSampler, lodResult.requiresRemesh(), resourceManager);
        for (ClientLifecycleParticipant participant : participants) {
            participant.onResourceReload(context);
        }
    }

    /** Runs the ordered {@link ClientLifecycleParticipant#onWorldUnload} sequence synchronously. */
    public void onWorldUnload() {
        for (ClientLifecycleParticipant participant : participants) {
            participant.onWorldUnload();
        }
    }

    private MicroLodGsonLoader.ReloadResult reloadMicroLod(ResourceManager resourceManager) {
        if (overlayCollector != null) {
            List<String> overlays = overlayCollector.apply(resourceManager);
            return microLodLoader.reload(overlays, userConfigPath);
        }
        return resourceManager != null
                ? microLodLoader.reloadFromResourceManager(resourceManager, userConfigPath)
                : microLodLoader.reloadFromClient();
    }
}
