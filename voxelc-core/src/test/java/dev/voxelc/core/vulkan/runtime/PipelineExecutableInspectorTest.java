package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DiagnosticsProvider;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.ExecutableStatistic;
import dev.voxelc.api.InternalRepresentation;
import dev.voxelc.api.PipelineExecutableReport;
import dev.voxelc.api.ShaderInspectionSink;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.KHRPipelineExecutableProperties;

class PipelineExecutableInspectorTest {

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void returnsZeroCaptureFlagsWhenAgentDetachedOrExtensionUnsupported() {
        DiagnosticsSpi.reset();
        assertEquals(0, PipelineExecutableInspector.resolvePipelineCreateFlags(false, false));
        assertEquals(0, PipelineExecutableInspector.resolvePipelineCreateFlags(false, true));
        assertEquals(0, PipelineExecutableInspector.resolvePipelineCreateFlags(true, false));

        int expected =
                KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR
                        | KHRPipelineExecutableProperties
                                .VK_PIPELINE_CREATE_CAPTURE_INTERNAL_REPRESENTATIONS_BIT_KHR;
        assertEquals(expected, PipelineExecutableInspector.resolvePipelineCreateFlags(true, true));
    }

    @Test
    void formatsStatisticsAndPublishesStructuredReportWhenEnabled() {
        assertEquals(
                "true",
                PipelineExecutableInspector.formatStatisticValue(
                        KHRPipelineExecutableProperties
                                .VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_BOOL32_KHR,
                        1L,
                        0L,
                        0.0));
        assertEquals(
                "-42",
                PipelineExecutableInspector.formatStatisticValue(
                        KHRPipelineExecutableProperties
                                .VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_INT64_KHR,
                        0L,
                        -42L,
                        0.0));
        assertEquals(
                "64",
                PipelineExecutableInspector.formatStatisticValue(
                        KHRPipelineExecutableProperties
                                .VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_UINT64_KHR,
                        64L,
                        0L,
                        0.0));
        assertEquals(
                "1.5",
                PipelineExecutableInspector.formatStatisticValue(
                        KHRPipelineExecutableProperties
                                .VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_FLOAT64_KHR,
                        0L,
                        0L,
                        1.5));

        List<PipelineExecutableReport> published = new ArrayList<>();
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
                        return published::add;
                    }
                });

        PipelineExecutableReport report =
                new PipelineExecutableReport(
                        "raster_larrabee",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(new ExecutableStatistic("VGPRs", "Vector GPRs", "UINT64", "32")),
                        List.of(
                                new InternalRepresentation(
                                        "ISA",
                                        "GCN ISA",
                                        true,
                                        "s_endpgm",
                                        "s_endpgm".getBytes(StandardCharsets.UTF_8))));
        DiagnosticsSpi.shaderInspectionSink().publishReport(report);

        assertEquals(1, published.size());
        assertEquals("raster_larrabee", published.getFirst().passName());
        assertTrue(published.getFirst().internalRepresentations().getFirst().isText());
    }
}
