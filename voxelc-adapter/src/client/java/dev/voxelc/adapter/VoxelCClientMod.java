package dev.voxelc.adapter;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.config.TerrainConfig;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.resource.v1.ResourceLoader;
import net.fabricmc.fabric.api.resource.v1.reloader.ResourceReloaderKeys;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;

/**
 * Fabric client entrypoint for VoxelC. Instantiates {@link VoxelCClientRuntime}, binds it to
 * {@link ClientFrameLifecycleBridge}, and registers Fabric {@code v1} tick, level-change, and
 * ordered resource reload listeners without storing mutable static runtime state.
 */
public final class VoxelCClientMod implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        VoxelCClientRuntime runtime = VoxelCClientRuntime.createLive();
        ClientFrameLifecycleBridge.bind(runtime);
        ClientTickEvents.END_CLIENT_TICK.register(runtime::onClientTick);
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register(
                (_, level) -> ClientFrameLifecycleBridge.onClientLevelChanged(level));

        Identifier reloadListenerId = Identifier.fromNamespaceAndPath(
                VoxelCCore.modId(), "client_resource_reload");
        ResourceLoader resourceLoader = ResourceLoader.get(PackType.CLIENT_RESOURCES);
        resourceLoader.registerReloadListener(reloadListenerId, runtime.reloadCoordinator());
        resourceLoader.addListenerOrdering(ResourceReloaderKeys.Client.ATLAS, reloadListenerId);
        resourceLoader.addListenerOrdering(ResourceReloaderKeys.Client.MODELS, reloadListenerId);
    }

    /**
     * Returns whether the real-time Vanilla pixel-diff heatmap is active:
     * active only in {@link DebugViewMode#SHADED} when F10 is toggled ON.
     * {@link DebugViewMode#WHITE_AO} always renders pure VoxelC White AO.
     */
    public static boolean isDiffCompareActive(DebugViewMode mode, TerrainConfig config) {
        if (mode == null || config == null) {
            return false;
        }
        return mode == DebugViewMode.SHADED && config.suppressVanillaFullBlocks();
    }
}
