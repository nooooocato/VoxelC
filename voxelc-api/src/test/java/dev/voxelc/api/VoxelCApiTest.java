package dev.voxelc.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VoxelCApiTest {

    @Test
    void exposesCanonicalModId() {
        assertEquals("voxelc", VoxelCApi.MOD_ID);
    }
}
