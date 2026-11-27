package dev.voxelc.adapter;

import dev.voxelc.core.VoxelCCore;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VoxelCAdapterSmokeTest {

    @Test
    void resolvesCoreModule() {
        assertEquals("voxelc", VoxelCCore.modId());
    }
}
