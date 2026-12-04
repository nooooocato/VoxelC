package dev.voxelc.adapter.world;

import dev.voxelc.api.host.HostWorldPort;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Hexagonal {@link HostWorldPort} implementation bridging Minecraft client world/chunk events
 * to VoxelC's section compilation, unloading, and world-switch lifecycle.
 */
public final class MinecraftHostWorldPort implements HostWorldPort {

    /** Callback notified when a section is marked dirty. */
    @FunctionalInterface
    public interface SectionDirtyListener {
        void onSectionDirty(int sectionX, int sectionY, int sectionZ, boolean inFrustum);
    }

    /** Callback notified when a resident section is touched for LRU tracking. */
    @FunctionalInterface
    public interface SectionTouchListener {
        void touchVisibleSection(int sectionX, int sectionY, int sectionZ);
    }

    /** Callback notified when a chunk column unloads. */
    @FunctionalInterface
    public interface ChunkUnloadListener {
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
