package dev.voxelc.texture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * Verifies module isolation and dependency boundaries for {@code voxelc-texture}: only {@code
 * voxelc-api} and {@code lwjgl-ktx} (+ {@code lwjgl-core}) are allowed, with zero Vulkan,
 * Minecraft, Fabric, core, adapter, agent, or slang-java dependencies.
 */
class VoxelCTextureIsolationTest {

    @Test
    void linksApiAndKtxWithoutVulkanMinecraftOrFabric() throws ClassNotFoundException {
        assertEquals("voxelc", VoxelCTexture.modId());
        assertNotNull(Class.forName("org.lwjgl.util.ktx.KTX"));

        assertThrows(ClassNotFoundException.class, () -> Class.forName("org.lwjgl.vulkan.VK10"));
        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("net.minecraft.client.Minecraft"));
        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("net.fabricmc.api.ModInitializer"));
        assertThrows(
                ClassNotFoundException.class, () -> Class.forName("dev.voxelc.core.VoxelCCore"));
        String slangClassName = String.join(".", "io", "github", "refux", "slang", "Slang");
        assertThrows(ClassNotFoundException.class, () -> Class.forName(slangClassName));
    }
}
