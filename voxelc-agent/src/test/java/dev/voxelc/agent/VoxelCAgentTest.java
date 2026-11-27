package dev.voxelc.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class VoxelCAgentTest {

    @Test
    void defaultsToDetachedState() {
        assertFalse(VoxelCAgent.isAttached());
        assertEquals("voxelc", VoxelCAgent.targetModId());
    }
}
