package dev.voxelc.adapter;

import dev.voxelc.core.VoxelCCore;
import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric client entrypoint for VoxelC.
 */
public final class VoxelCClientMod implements ClientModInitializer {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    @Override
    public void onInitializeClient() {
        LOGGER.info("VoxelC client adapter initialized (mod id: {}).", VoxelCCore.modId());
    }
}
