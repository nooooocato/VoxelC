package dev.voxelc.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ShaderInspectionSpiTest {

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void defaultsToDisabledAndNoOpWhenAgentDetached() {
        DiagnosticsSpi.reset();
        assertFalse(DiagnosticsSpi.isShaderIsaInspectionEnabled());
        assertSame(ShaderInspectionSink.NO_OP, DiagnosticsSpi.shaderInspectionSink());
        // No-op sink must accept calls without allocating or throwing
        DiagnosticsSpi.shaderInspectionSink()
                .publishReport(
                        new PipelineExecutableReport(
                                "clear", "main", "COMPUTE", 32, List.of(), List.of()));
        DiagnosticsSpi.shaderInspectionSink().clearReports();
    }

    @Test
    void dtoRecordsAreImmutableAndDefensivelyCopied() {
        ExecutableStatistic stat =
                new ExecutableStatistic("VGPRs", "Vector GPR count", "UINT64", "24");
        assertEquals("VGPRs", stat.name());
        assertEquals("24", stat.value());

        byte[] raw = new byte[] {1, 2, 3, 4};
        InternalRepresentation ir =
                new InternalRepresentation("ISA", "Driver assembly", true, "s_endpgm", raw);
        raw[0] = 99;
        assertArrayEquals(new byte[] {1, 2, 3, 4}, ir.data());
        byte[] copy = ir.data();
        copy[1] = 88;
        assertArrayEquals(new byte[] {1, 2, 3, 4}, ir.data());

        PipelineExecutableReport report =
                new PipelineExecutableReport(
                        "raster_larrabee", "main", "COMPUTE", 32, List.of(stat), List.of(ir));
        assertThrows(UnsupportedOperationException.class, () -> report.statistics().add(stat));
        assertThrows(
                UnsupportedOperationException.class,
                () -> report.internalRepresentations().add(ir));
    }

    @Test
    void providerRegistrationEnablesInspectionAndRoutesReports() {
        List<PipelineExecutableReport> captured = new ArrayList<>();
        ShaderInspectionSink sink =
                new ShaderInspectionSink() {
                    @Override
                    public void publishReport(PipelineExecutableReport report) {
                        captured.add(report);
                    }

                    @Override
                    public void clearReports() {
                        captured.clear();
                    }
                };

        DiagnosticsSpi.registerProvider(
                new DiagnosticsProvider() {
                    @Override
                    public String providerId() {
                        return "test-agent";
                    }

                    @Override
                    public boolean shaderIsaInspectionEnabled() {
                        return true;
                    }

                    @Override
                    public ShaderInspectionSink shaderInspectionSink() {
                        return sink;
                    }
                });

        assertTrue(DiagnosticsSpi.isShaderIsaInspectionEnabled());
        PipelineExecutableReport report =
                new PipelineExecutableReport(
                        "clear",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(new ExecutableStatistic("VGPRs", "VGPR count", "UINT64", "16")),
                        List.of());
        DiagnosticsSpi.shaderInspectionSink().publishReport(report);
        assertEquals(1, captured.size());
        assertEquals("clear", captured.getFirst().passName());

        DiagnosticsSpi.reset();
        assertFalse(DiagnosticsSpi.isShaderIsaInspectionEnabled());
        assertSame(ShaderInspectionSink.NO_OP, DiagnosticsSpi.shaderInspectionSink());
    }
}
