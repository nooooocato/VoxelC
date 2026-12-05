package dev.voxelc.adapter;

import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.config.TerrainConfig;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;

/**
 * Synchronous, ordered 1-to-N cold-path lifecycle bus coordinating:
 * <ol>
 *   <li>{@link #triggerResourceReload(ResourceManager)} (Fabric {@code v1} reload + Stage 0 fallback)</li>
 *   <li>{@link #onWorldUnload()} (with idempotency guard against consecutive 3x disconnect hooks)</li>
 *   <li>{@link #onChunkUnload(int, int)}</li>
 *   <li>{@link #onConfigChanged(TerrainConfig)}</li>
 * </ol>
 */
public final class ClientLifecycleBus implements ResourceManagerReloadListener {

    private final LongSupplier frameIndexSupplier;
    private final Supplier<HostGraphicsPort.SamplerImageHandles> atlasHandlesSupplier;
    private final List<ClientLifecycleParticipant> participants;
    private volatile boolean worldUnloadedSinceActive;

    /** Creates an ordered lifecycle bus backed by {@code participants}. */
    public ClientLifecycleBus(
            LongSupplier frameIndexSupplier,
            Supplier<HostGraphicsPort.SamplerImageHandles> atlasHandlesSupplier,
            List<ClientLifecycleParticipant> participants
    ) {
        this.frameIndexSupplier = Objects.requireNonNull(frameIndexSupplier, "frameIndexSupplier");
        this.atlasHandlesSupplier = Objects.requireNonNull(atlasHandlesSupplier, "atlasHandlesSupplier");
        this.participants = List.copyOf(Objects.requireNonNull(participants, "participants"));
    }

    @Override
    public void onResourceManagerReload(ResourceManager resourceManager) {
        triggerResourceReload(resourceManager);
    }

    /** Executes an ordered reload when Stage 0 frame-boundary atlas diff detection fires. */
    public void onFallbackAtlasChanged() {
        triggerResourceReload(null);
    }

    /** Runs the ordered {@link ClientLifecycleParticipant#onResourceReload} sequence synchronously. */
    public void triggerResourceReload(ResourceManager resourceManager) {
        long frameIndex = Math.max(0L, frameIndexSupplier.getAsLong());
        HostGraphicsPort.SamplerImageHandles atlas = atlasHandlesSupplier.get();
        long atlasView = atlas != null ? atlas.imageViewHandle() : 0L;
        long atlasSampler = atlas != null ? atlas.samplerHandle() : 0L;

        ClientLifecycleParticipant.ReloadContext context = new ClientLifecycleParticipant.ReloadContext(
                frameIndex, atlasView, atlasSampler, false, resourceManager);
        for (ClientLifecycleParticipant participant : participants) {
            participant.onResourceReload(context);
        }
    }

    /**
     * Marks world state active again so the next {@link #onWorldUnload()} will execute (called on
     * world entry, section compile, or frame rendering).
     */
    public void markWorldActive() {
        worldUnloadedSinceActive = false;
    }

    /** Returns whether {@link #onWorldUnload()} has already run since the last active world state. */
    public boolean isWorldUnloaded() {
        return worldUnloadedSinceActive;
    }

    /**
     * Runs the ordered {@link ClientLifecycleParticipant#onWorldUnload} sequence synchronously.
     * Guarded idempotently so consecutive {@code ClientLevel.disconnect} + {@code GameRenderer.resetData}
     * + {@code AFTER_CLIENT_LEVEL_CHANGE(null)} triggers execute world teardown exactly once.
     *
     * @return {@code true} if teardown executed, {@code false} if skipped as idempotent repeat
     */
    public boolean onWorldUnload() {
        if (worldUnloadedSinceActive) {
            return false;
        }
        worldUnloadedSinceActive = true;
        for (ClientLifecycleParticipant participant : participants) {
            participant.onWorldUnload();
        }
        return true;
    }

    /** Runs the ordered {@link ClientLifecycleParticipant#onChunkUnload} sequence synchronously. */
    public void onChunkUnload(int chunkX, int chunkZ) {
        for (ClientLifecycleParticipant participant : participants) {
            participant.onChunkUnload(chunkX, chunkZ);
        }
    }

    /** Runs the ordered {@link ClientLifecycleParticipant#onConfigChanged} sequence synchronously. */
    public void onConfigChanged(TerrainConfig config) {
        Objects.requireNonNull(config, "config");
        for (ClientLifecycleParticipant participant : participants) {
            participant.onConfigChanged(config);
        }
    }

    List<ClientLifecycleParticipant> participants() {
        return participants;
    }
}
