package dev.voxelc.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.voxelc.core.VoxelCCore;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("integration")
class VoxelCAdapterSmokeTest {

    @Test
    void resolvesCoreModule() {
        assertEquals("voxelc", VoxelCCore.modId());
    }
}
