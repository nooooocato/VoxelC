package dev.voxelc.adapter.dynamic;

import dev.voxelc.api.host.HostModelPort;
import java.util.Objects;
import java.util.function.IntSupplier;

/**
 * Hexagonal {@link HostModelPort} implementation delegating Stream 2 dynamic interception,
 * material registry versioning, and resource-reload notifications.
 *
 * <p><b>Unwired multi-host reservation slot</b>: retained intact to preserve the 4-Port
 * hexagonal contract ({@link HostModelPort}) for future non-Minecraft / multi-loader hosts.
 * On Minecraft 26.3, live Stream 2 dynamic interception and resource reloads route directly
 * through {@code DynamicFrameCaptureSession}, {@code ResourcePackAssetContext}, and
 * {@code ClientLifecycleBus}.
 */
public final class MinecraftHostModelPort implements HostModelPort {

    private final DynamicCollectionController collectionController;
    private final IntSupplier materialVersionSupplier;
    private final Runnable resourceReloadAction;

    /** Creates a {@link HostModelPort} delegating dynamic Stream 2 capture and reload events. */
    public MinecraftHostModelPort(
            DynamicCollectionController collectionController,
            IntSupplier materialVersionSupplier,
            Runnable resourceReloadAction
    ) {
        this.collectionController = Objects.requireNonNull(collectionController, "collectionController");
        this.materialVersionSupplier = Objects.requireNonNull(materialVersionSupplier, "materialVersionSupplier");
        this.resourceReloadAction = Objects.requireNonNull(resourceReloadAction, "resourceReloadAction");
    }

    @Override
    public boolean shouldInterceptDynamic(DynamicCategory category) {
        return collectionController.shouldIntercept(category);
    }

    @Override
    public <T> T interceptDynamicCollector(DynamicCategory category, T delegate) {
        return collectionController.interceptCollector(category, delegate);
    }

    @Override
    public int materialTableVersion() {
        return materialVersionSupplier.getAsInt();
    }

    @Override
    public void onResourceReload() {
        resourceReloadAction.run();
    }
}
