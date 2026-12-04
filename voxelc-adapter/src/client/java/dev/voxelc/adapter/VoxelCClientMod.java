package dev.voxelc.adapter;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.config.TerrainConfig;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

/**
 * Fabric client entrypoint for VoxelC. Instantiates {@link VoxelCClientRuntime}, binds it to
 * {@link ClientFrameLifecycleBridge}, and registers Fabric lifecycle callbacks without storing
 * mutable static runtime state.
 */
public final class VoxelCClientMod implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        VoxelCClientRuntime runtime = VoxelCClientRuntime.createLive();
        ClientFrameLifecycleBridge.bind(runtime);
        ClientTickEvents.END_CLIENT_TICK.register(runtime::onClientTick);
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
