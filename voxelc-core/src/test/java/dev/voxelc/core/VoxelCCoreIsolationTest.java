package dev.voxelc.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class VoxelCCoreIsolationTest {

    @Test
    void linksApiWithoutMinecraftOnClasspath() {
        assertEquals("voxelc", VoxelCCore.modId());
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("net.minecraft.client.Minecraft"));
    }
}
