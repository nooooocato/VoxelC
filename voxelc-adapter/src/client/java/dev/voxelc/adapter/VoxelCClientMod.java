package dev.voxelc.adapter;

import dev.voxelc.adapter.baker.McaPreBakerScreenHooks;
import dev.voxelc.core.VoxelCCore;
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
        McaPreBakerScreenHooks.register(
                runtime.mcaBakerLauncher(),
                runtime::startOfflineMcaPreBake,
                runtime::resolveOfflinePreBakeWorkDir);
        ClientTickEvents.END_CLIENT_TICK.register(runtime::onClientTick);
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register(
                (_, level) -> ClientFrameLifecycleBridge.onClientLevelChanged(level));

        Identifier reloadListenerId = Identifier.fromNamespaceAndPath(
                VoxelCCore.modId(), "client_resource_reload");
        ResourceLoader resourceLoader = ResourceLoader.get(PackType.CLIENT_RESOURCES);
        resourceLoader.registerReloadListener(reloadListenerId, runtime.lifecycleBus());
        resourceLoader.addListenerOrdering(ResourceReloaderKeys.Client.ATLAS, reloadListenerId);
        resourceLoader.addListenerOrdering(ResourceReloaderKeys.Client.MODELS, reloadListenerId);
    }
}
