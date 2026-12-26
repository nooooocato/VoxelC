package dev.voxelc.adapter;

import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.host.HostGraphicsPort;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Ordered 1-to-N cold-path lifecycle bus coordinating:
 *
 * <ol>
 *   <li>Async {@link PreparableReloadListener} resource reload (off-main-thread prepare on {@code
 *       backgroundExecutor} + atomic apply on {@code gameExecutor}, plus Stage-0 fallback)
 *   <li>{@link #onWorldUnload()} (with idempotency guard against consecutive 3x disconnect hooks)
 *   <li>{@link #onChunkUnload(int, int)}
 *   <li>{@link #onConfigChanged(ConfigTable)}
 * </ol>
 */
public final class ClientLifecycleBus implements PreparableReloadListener {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");

    private final LongSupplier frameIndexSupplier;
    private final Supplier<HostGraphicsPort.SamplerImageHandles> atlasHandlesSupplier;
    private final List<ClientLifecycleParticipant> participants;
    private volatile boolean worldUnloadedSinceActive;

    /** Creates an ordered lifecycle bus backed by {@code participants}. */
    public ClientLifecycleBus(
            LongSupplier frameIndexSupplier,
            Supplier<HostGraphicsPort.SamplerImageHandles> atlasHandlesSupplier,
            List<ClientLifecycleParticipant> participants) {
        this.frameIndexSupplier = Objects.requireNonNull(frameIndexSupplier, "frameIndexSupplier");
        this.atlasHandlesSupplier =
                Objects.requireNonNull(atlasHandlesSupplier, "atlasHandlesSupplier");
        this.participants = List.copyOf(Objects.requireNonNull(participants, "participants"));
    }

    @Override
    public CompletableFuture<Void> reload(
            SharedState currentReload,
            Executor backgroundExecutor,
            PreparationBarrier preparationBarrier,
            Executor gameExecutor) {
        ResourceManager resourceManager =
                currentReload != null ? currentReload.resourceManager() : null;
        AtomicReference<Map<ClientLifecycleParticipant, Object>> preparedRef =
                new AtomicReference<>();
        AtomicBoolean applied = new AtomicBoolean(false);
        AtomicBoolean cancelledOrFailed = new AtomicBoolean(false);
        CompletableFuture<Void> result = new CompletableFuture<>();
        result.whenComplete((_, throwable) -> {
            if (throwable != null || !applied.get()) {
                cancelledOrFailed.set(true);
                disposePreparedPayloads(preparedRef.getAndSet(null));
            }
        });
        CompletableFuture.supplyAsync(
                        () -> {
                            Map<ClientLifecycleParticipant, Object> prepared =
                                    prepareParticipants(resourceManager);
                            preparedRef.set(prepared);
                            if (cancelledOrFailed.get() && !applied.get()) {
                                disposePreparedPayloads(preparedRef.getAndSet(null));
                            }
                            return prepared;
                        },
                        backgroundExecutor)
                .thenCompose(prepared ->
                        cancelledOrFailed.get()
                                ? CompletableFuture.failedFuture(
                                        new CancellationException("Resource reload cancelled"))
                                : preparationBarrier.wait(prepared))
                .thenAcceptAsync(
                        prepared -> {
                            if (cancelledOrFailed.get()) {
                                disposePreparedPayloads(preparedRef.getAndSet(null));
                                return;
                            }
                            applyPreparedReload(resourceManager, prepared);
                            applied.set(true);
                        },
                        gameExecutor)
                .whenComplete((_, throwable) -> {
                    if (throwable != null) {
                        cancelledOrFailed.set(true);
                        disposePreparedPayloads(preparedRef.getAndSet(null));
                        result.completeExceptionally(throwable);
                    } else if (!result.isDone()) {
                        result.complete(null);
                    }
                });
        return result;
    }

    private static void disposePreparedPayloads(Map<ClientLifecycleParticipant, Object> prepared) {
        if (prepared == null) {
            return;
        }
        for (Object payload : prepared.values()) {
            if (payload instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception _) {
                    // Best-effort cleanup of abandoned off-thread reload payloads.
                }
            }
        }
    }

    /** Convenience synchronous reload entry point for Stage-0 fallback and headless tests. */
    public void onResourceManagerReload(ResourceManager resourceManager) {
        triggerResourceReload(resourceManager);
    }

    /** Executes an ordered reload when Stage 0 frame-boundary atlas diff detection fires. */
    public void onFallbackAtlasChanged() {
        triggerResourceReload(null);
    }

    /** Runs participant prepare and apply synchronously on the calling thread. */
    public void triggerResourceReload(ResourceManager resourceManager) {
        Map<ClientLifecycleParticipant, Object> prepared = prepareParticipants(resourceManager);
        applyPreparedReload(resourceManager, prepared);
    }

    private Map<ClientLifecycleParticipant, Object> prepareParticipants(
            ResourceManager resourceManager) {
        Map<ClientLifecycleParticipant, Object> prepared = new IdentityHashMap<>();
        for (ClientLifecycleParticipant participant : participants) {
            Object payload = participant.prepareResourceReload(resourceManager);
            if (payload != null) {
                prepared.put(participant, payload);
            }
        }
        return prepared;
    }

    private void applyPreparedReload(
            ResourceManager resourceManager, Map<ClientLifecycleParticipant, Object> prepared) {
        long frameIndex = Math.max(0L, frameIndexSupplier.getAsLong());
        HostGraphicsPort.SamplerImageHandles atlas = atlasHandlesSupplier.get();
        long atlasView = atlas != null ? atlas.imageViewHandle() : 0L;
        long atlasSampler = atlas != null ? atlas.samplerHandle() : 0L;

        ClientLifecycleParticipant.ReloadContext context =
                new ClientLifecycleParticipant.ReloadContext(
                        frameIndex, atlasView, atlasSampler, false, resourceManager, prepared);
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

    /**
     * Returns whether {@link #onWorldUnload()} has already run since the last active world state.
     */
    public boolean isWorldUnloaded() {
        return worldUnloadedSinceActive;
    }

    /**
     * Runs the ordered {@link ClientLifecycleParticipant#onWorldUnload} sequence synchronously.
     * Guarded idempotently so consecutive {@code ClientLevel.disconnect} + {@code
     * GameRenderer.resetData} + {@code AFTER_CLIENT_LEVEL_CHANGE(null)} triggers execute world
     * teardown exactly once.
     *
     * @return {@code true} if teardown executed, {@code false} if skipped as idempotent repeat
     */
    public boolean onWorldUnload() {
        if (worldUnloadedSinceActive) {
            return false;
        }
        worldUnloadedSinceActive = true;
        for (ClientLifecycleParticipant participant : participants) {
            try {
                participant.onWorldUnload();
            } catch (Throwable t) {
                // Never allow a teardown exception to abort Minecraft.exitWorldAndClose() before
                // IntegratedServer stops.
                LOGGER.error(
                        "VoxelC participant failed during onWorldUnload; continuing teardown.", t);
            }
        }
        return true;
    }

    /** Runs the ordered {@link ClientLifecycleParticipant#onChunkUnload} sequence synchronously. */
    public void onChunkUnload(int chunkX, int chunkZ) {
        for (ClientLifecycleParticipant participant : participants) {
            participant.onChunkUnload(chunkX, chunkZ);
        }
    }

    /**
     * Runs the ordered {@link ClientLifecycleParticipant#onConfigChanged} sequence synchronously.
     */
    public void onConfigChanged(ConfigTable config) {
        Objects.requireNonNull(config, "config");
        for (ClientLifecycleParticipant participant : participants) {
            participant.onConfigChanged(config);
        }
    }

    List<ClientLifecycleParticipant> participants() {
        return participants;
    }
}
