package dev.voxelc.core;

import dev.voxelc.api.VoxelCApi;

/**
 * Core rendering engine marker for VoxelC.
 * This module must never depend on Minecraft or Fabric APIs.
 */
public final class VoxelCCore {

    private VoxelCCore() {
    }

    public static String modId() {
        return VoxelCApi.MOD_ID;
    }
}
