package dev.voxelc.agent;

import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.VoxelCApi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoxelCAgentTest {

    @BeforeEach
    void setUp() {
        VoxelCAgent.detach();
    }

    @AfterEach
    void tearDown() {
        VoxelCAgent.detach();
    }

    @Test
    void defaultsToDetachedState() {
        assertFalse(VoxelCAgent.isAttached());
        assertFalse(DiagnosticsSpi.isAgentAttached());
        assertEquals(VoxelCApi.MOD_ID, VoxelCAgent.targetModId());
    }

    @Test
    void premainRegistersRealDiagnosticsProviderIntoSpi() {
        VoxelCAgent.premain("", null);

        assertTrue(VoxelCAgent.isAttached());
        assertTrue(DiagnosticsSpi.isAgentAttached());
        assertEquals("voxelc-agent", DiagnosticsSpi.activeProviderId().orElseThrow());
        assertTrue(DiagnosticsSpi.telemetrySink().isEnabled());
        assertTrue(DiagnosticsSpi.detailedHudProvider().isAvailable());
        assertTrue(DiagnosticsSpi.gpuDiagnosticsReader().isAvailable());

        VoxelCAgent.detach();
        assertFalse(VoxelCAgent.isAttached());
        assertFalse(DiagnosticsSpi.isAgentAttached());
    }
}
