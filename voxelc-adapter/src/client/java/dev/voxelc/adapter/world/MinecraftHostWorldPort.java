package dev.voxelc.adapter.world;

import dev.voxelc.api.host.HostWorldPort;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Hexagonal {@link HostWorldPort} implementation bridging Minecraft client world/chunk events
 * to VoxelC's section compilation, unloading, and world-switch lifecycle.
 *
 * <p><b>Unwired multi-host reservation slot</b>: retained intact to preserve the 4-Port
 * hexagonal contract ({@link HostWorldPort}) for future non-Minecraft / multi-loader hosts.
 * On Minecraft 26.3, live frame orchestration routes directly through {@code VoxelCClientRuntime},
 * {@code ClientLifecycleBus}, and {@code ClientFramePipeline}.
 */
public final class MinecraftHostWorldPort implements HostWorldPort {

    /** Callback notified when a section is marked dirty. */
    @FunctionalInterface
    public interface SectionDirtyListener {
        /** Handles a dirty section notification at section coordinates {@code (sectionX, sectionY, sectionZ)}. */
        void onSectionDirty(int sectionX, int sectionY, int sectionZ, boolean inFrustum);
    }

    /** Callback notified when a resident section is touched for LRU tracking. */
    @FunctionalInterface
    public interface SectionTouchListener {
        /** Marks resident section {@code (sectionX, sectionY, sectionZ)} as touched this frame. */
        void touchVisibleSection(int sectionX, int sectionY, int sectionZ);
    }

    /** Callback notified when a chunk column unloads. */
    @FunctionalInterface
    public interface ChunkUnloadListener {
        /** Handles chunk column unload at chunk coordinates {@code (chunkX, chunkZ)}. */
        void onChunkUnload(int chunkX, int chunkZ);
    }

    private final SectionDirtyListener dirtyListener;
    private final SectionTouchListener touchListener;
    private final ChunkUnloadListener chunkUnloadListener;
    private final Runnable worldSwitchAction;
    private final Supplier<String> worldIdSupplier;
    private final Supplier<String> dimensionIdSupplier;
    private final BooleanSupplier vanillaSuppressionSupplier;
    private final Runnable rebuildAction;

    /** Creates a {@link HostWorldPort} wiring Minecraft world callbacks to VoxelC handlers. */
    public MinecraftHostWorldPort(
            SectionDirtyListener dirtyListener,
            SectionTouchListener touchListener,
            ChunkUnloadListener chunkUnloadListener,
            Runnable worldSwitchAction,
            Supplier<String> worldIdSupplier,
            Supplier<String> dimensionIdSupplier,
            BooleanSupplier vanillaSuppressionSupplier,
            Runnable rebuildAction
    ) {
        this.dirtyListener = Objects.requireNonNull(dirtyListener, "dirtyListener");
        this.touchListener = Objects.requireNonNull(touchListener, "touchListener");
        this.chunkUnloadListener = Objects.requireNonNull(chunkUnloadListener, "chunkUnloadListener");
        this.worldSwitchAction = Objects.requireNonNull(worldSwitchAction, "worldSwitchAction");
        this.worldIdSupplier = Objects.requireNonNull(worldIdSupplier, "worldIdSupplier");
        this.dimensionIdSupplier = Objects.requireNonNull(dimensionIdSupplier, "dimensionIdSupplier");
        this.vanillaSuppressionSupplier = Objects.requireNonNull(vanillaSuppressionSupplier, "vanillaSuppressionSupplier");
        this.rebuildAction = Objects.requireNonNull(rebuildAction, "rebuildAction");
    }

    @Override
    public void onSectionDirty(int sectionX, int sectionY, int sectionZ, boolean inFrustum) {
        dirtyListener.onSectionDirty(sectionX, sectionY, sectionZ, inFrustum);
    }

    @Override
    public void touchVisibleSection(int sectionX, int sectionY, int sectionZ) {
        touchListener.touchVisibleSection(sectionX, sectionY, sectionZ);
    }

    @Override
    public void onChunkUnload(int chunkX, int chunkZ) {
        chunkUnloadListener.onChunkUnload(chunkX, chunkZ);
    }

    @Override
    public void onWorldSwitch() {
        worldSwitchAction.run();
    }

    @Override
    public String activeWorldId() {
        String id = worldIdSupplier.get();
        return id != null ? id : "";
    }

    @Override
    public String activeDimensionId() {
        String id = dimensionIdSupplier.get();
        return id != null ? id : "";
    }

    @Override
    public boolean isVanillaSuppressionEffective() {
        return vanillaSuppressionSupplier.getAsBoolean();
    }

    @Override
    public void requestAllSectionsRebuild() {
        rebuildAction.run();
    }
}
