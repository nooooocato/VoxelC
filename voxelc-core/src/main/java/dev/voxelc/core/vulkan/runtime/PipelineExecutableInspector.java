package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.ExecutableStatistic;
import dev.voxelc.api.InternalRepresentation;
import dev.voxelc.api.PipelineExecutableReport;
import dev.voxelc.compiler.inspect.SpirvInspector;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRPipelineExecutableProperties;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineExecutableInfoKHR;
import org.lwjgl.vulkan.VkPipelineExecutableInternalRepresentationKHR;
import org.lwjgl.vulkan.VkPipelineExecutablePropertiesKHR;
import org.lwjgl.vulkan.VkPipelineExecutableStatisticKHR;
import org.lwjgl.vulkan.VkPipelineInfoKHR;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runtime {@code VK_KHR_pipeline_executable_properties} capture helper, strictly gated behind
 * {@link DiagnosticsSpi#isShaderIsaInspectionEnabled()}.
 *
 * <p>When {@code voxelc-agent} is detached, {@link #resolvePipelineCreateFlags} returns {@code 0}
 * and {@link #captureAndPublishIfEnabled} returns immediately with zero Vulkan calls or
 * allocations.
 */
public final class PipelineExecutableInspector {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");

    private PipelineExecutableInspector() {}

    /**
     * Returns {@code VkPipelineCreateFlags} for compute pipeline creation.
     *
     * @param isaInspectionEnabled whether {@link DiagnosticsSpi#isShaderIsaInspectionEnabled()} is
     *     {@code true}
     * @param extensionSupported whether {@code VK_KHR_pipeline_executable_properties} is supported
     *     on the device
     * @return capture flags if both are {@code true}, else {@code 0}
     */
    public static int resolvePipelineCreateFlags(
            boolean isaInspectionEnabled, boolean extensionSupported) {
        if (!isaInspectionEnabled || !extensionSupported) {
            return 0;
        }
        return KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR
                | KHRPipelineExecutableProperties
                        .VK_PIPELINE_CREATE_CAPTURE_INTERNAL_REPRESENTATIONS_BIT_KHR;
    }

    /**
     * Queries pipeline executable properties, statistics, and internal representations (ISA/IR)
     * when {@link DiagnosticsSpi#isShaderIsaInspectionEnabled()} is {@code true} and the extension
     * is supported on {@code device}.
     *
     * @param device active Vulkan logical device
     * @param passId compute pass identifier
     * @param pipeline created {@code VkPipeline} handle
     * @param extensionSupported whether {@code VK_KHR_pipeline_executable_properties} is supported
     */
    public static void captureAndPublishIfEnabled(
            VkDevice device, ComputePassId passId, long pipeline, boolean extensionSupported) {
        captureAndPublishIfEnabled(device, passId, pipeline, null, extensionSupported);
    }

    /**
     * Queries pipeline executable properties, statistics, and internal representations (ISA/IR)
     * when {@link DiagnosticsSpi#isShaderIsaInspectionEnabled()} is {@code true} and the extension
     * is supported on {@code device}, appending offline SPIR-V disassembly when the driver omits
     * proprietary ISA text.
     *
     * @param device active Vulkan logical device
     * @param passId compute pass identifier
     * @param pipeline created {@code VkPipeline} handle
     * @param spirv compiled SPIR-V bytecode for fallback disassembly (nullable)
     * @param extensionSupported whether {@code VK_KHR_pipeline_executable_properties} is supported
     */
    public static void captureAndPublishIfEnabled(
            VkDevice device,
            ComputePassId passId,
            long pipeline,
            byte[] spirv,
            boolean extensionSupported) {
        captureAndPublishCount(device, passId, pipeline, spirv, extensionSupported);
    }

    /**
     * Queries and publishes pipeline executable reports when enabled, returning the number of
     * executable reports published for {@code passId}.
     *
     * @param device active Vulkan logical device
     * @param passId compute pass identifier
     * @param pipeline created {@code VkPipeline} handle
     * @param spirv compiled SPIR-V bytecode for fallback disassembly (nullable)
     * @param extensionSupported whether {@code VK_KHR_pipeline_executable_properties} is supported
     * @return number of executable reports published ({@code 0} when disabled or unavailable)
     */
    public static int captureAndPublishCount(
            VkDevice device,
            ComputePassId passId,
            long pipeline,
            byte[] spirv,
            boolean extensionSupported) {
        List<PipelineExecutableReport> reports =
                captureReportsIfEnabled(device, passId, pipeline, spirv, extensionSupported);
        for (PipelineExecutableReport report : reports) {
            DiagnosticsSpi.shaderInspectionSink().publishReport(report);
        }
        return reports.size();
    }

    /**
     * Queries pipeline executable reports without publishing them immediately so multi-pass
     * builders can replace all reports atomically only after every pass compiles.
     *
     * @param device active Vulkan logical device
     * @param passId compute pass identifier
     * @param pipeline created {@code VkPipeline} handle
     * @param spirv compiled SPIR-V bytecode for fallback disassembly (nullable)
     * @param extensionSupported whether {@code VK_KHR_pipeline_executable_properties} is supported
     * @return immutable list of captured executable reports (empty when disabled or unavailable)
     */
    public static List<PipelineExecutableReport> captureReportsIfEnabled(
            VkDevice device,
            ComputePassId passId,
            long pipeline,
            byte[] spirv,
            boolean extensionSupported) {
        if (!DiagnosticsSpi.isShaderIsaInspectionEnabled()
                || !extensionSupported
                || pipeline == 0L) {
            return List.of();
        }
        List<PipelineExecutableReport> reports = new ArrayList<>();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineInfoKHR pipelineInfo =
                    VkPipelineInfoKHR.calloc(stack)
                            .sType(
                                    KHRPipelineExecutableProperties
                                            .VK_STRUCTURE_TYPE_PIPELINE_INFO_KHR)
                            .pipeline(pipeline);
            IntBuffer countBuf = stack.ints(0);
            int err =
                    KHRPipelineExecutableProperties.vkGetPipelineExecutablePropertiesKHR(
                            device, pipelineInfo, countBuf, null);
            int execCount = countBuf.get(0);
            if (err != VK10.VK_SUCCESS || execCount <= 0) {
                LOGGER.warn(
                        "vkGetPipelineExecutablePropertiesKHR returned err={}, count={} for {}",
                        err,
                        execCount,
                        passId);
                return List.of();
            }

            VkPipelineExecutablePropertiesKHR.Buffer props =
                    VkPipelineExecutablePropertiesKHR.calloc(execCount, stack);
            for (int i = 0; i < execCount; i++) {
                props.get(i)
                        .sType(
                                KHRPipelineExecutableProperties
                                        .VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_PROPERTIES_KHR);
            }
            err =
                    KHRPipelineExecutableProperties.vkGetPipelineExecutablePropertiesKHR(
                            device, pipelineInfo, countBuf, props);
            if (err != VK10.VK_SUCCESS) {
                return List.of();
            }

            for (int i = 0; i < execCount; i++) {
                VkPipelineExecutablePropertiesKHR execProp = props.get(i);
                VkPipelineExecutableInfoKHR execInfo =
                        VkPipelineExecutableInfoKHR.calloc(stack)
                                .sType(
                                        KHRPipelineExecutableProperties
                                                .VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_INFO_KHR)
                                .pipeline(pipeline)
                                .executableIndex(i);

                List<ExecutableStatistic> stats =
                        new ArrayList<>(queryStatistics(device, execInfo, stack));
                if (spirv != null && spirv.length > 0) {
                    try {
                        List<Integer> wgSize = SpirvInspector.inspect(spirv).workgroupSize();
                        int wgThreads = 1;
                        for (int dim : wgSize) {
                            wgThreads *= dim;
                        }
                        if (!wgSize.isEmpty() && wgThreads > 0) {
                            stats.add(
                                    new ExecutableStatistic(
                                            "Workgroup Threads",
                                            "SPIR-V LocalSize X*Y*Z",
                                            "UINT64",
                                            Integer.toString(wgThreads)));
                        }
                    } catch (RuntimeException _) {
                        // Preserve driver statistics even if optional SPIR-V inspection fails.
                    }
                }
                List<InternalRepresentation> irs =
                        new ArrayList<>(queryInternalRepresentations(device, execInfo, stack));
                if (irs.isEmpty() && spirv != null && spirv.length > 0) {
                    String spirvAsm = SpirvInspector.disassemble(spirv);
                    irs.add(
                            new InternalRepresentation(
                                    "SPIR-V",
                                    "Offline SPIR-V disassembly (driver exposed 0 native ISA IRs)",
                                    true,
                                    spirvAsm,
                                    spirvAsm.getBytes(StandardCharsets.UTF_8)));
                }
                reports.add(
                        new PipelineExecutableReport(
                                passId.name(),
                                execProp.nameString(),
                                "COMPUTE",
                                execProp.subgroupSize(),
                                stats,
                                irs));
                if (passId == ComputePassId.CLEAR && i == 0) {
                    LOGGER.info(
                            "VK_KHR_pipeline_executable_properties active: captured {} (stats={}, irs={})",
                            passId,
                            stats.size(),
                            irs.size());
                }
            }
        } catch (Throwable t) {
            LOGGER.warn(
                    "VK_KHR_pipeline_executable_properties capture failed for {}: {}",
                    passId,
                    t.toString());
        }
        return reports;
    }

    private static List<ExecutableStatistic> queryStatistics(
            VkDevice device, VkPipelineExecutableInfoKHR execInfo, MemoryStack stack) {
        IntBuffer countBuf = stack.ints(0);
        int err =
                KHRPipelineExecutableProperties.vkGetPipelineExecutableStatisticsKHR(
                        device, execInfo, countBuf, null);
        int count = countBuf.get(0);
        if (err != VK10.VK_SUCCESS || count <= 0) {
            return List.of();
        }
        VkPipelineExecutableStatisticKHR.Buffer buf =
                VkPipelineExecutableStatisticKHR.calloc(count, stack);
        for (int i = 0; i < count; i++) {
            buf.get(i)
                    .sType(
                            KHRPipelineExecutableProperties
                                    .VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_STATISTIC_KHR);
        }
        err =
                KHRPipelineExecutableProperties.vkGetPipelineExecutableStatisticsKHR(
                        device, execInfo, countBuf, buf);
        if (err != VK10.VK_SUCCESS) {
            return List.of();
        }
        List<ExecutableStatistic> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            VkPipelineExecutableStatisticKHR s = buf.get(i);
            int fmt = s.format();
            String fmtName =
                    switch (fmt) {
                        case KHRPipelineExecutableProperties
                                        .VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_BOOL32_KHR ->
                                "BOOL32";
                        case KHRPipelineExecutableProperties
                                        .VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_INT64_KHR ->
                                "INT64";
                        case KHRPipelineExecutableProperties
                                        .VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_UINT64_KHR ->
                                "UINT64";
                        case KHRPipelineExecutableProperties
                                        .VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_FLOAT64_KHR ->
                                "FLOAT64";
                        default -> "UNKNOWN";
                    };
            String value =
                    formatStatisticValue(fmt, s.value().u64(), s.value().i64(), s.value().f64());
            list.add(
                    new ExecutableStatistic(s.nameString(), s.descriptionString(), fmtName, value));
        }
        return list;
    }

    private static List<InternalRepresentation> queryInternalRepresentations(
            VkDevice device, VkPipelineExecutableInfoKHR execInfo, MemoryStack stack) {
        IntBuffer countBuf = stack.ints(0);
        int err =
                KHRPipelineExecutableProperties.vkGetPipelineExecutableInternalRepresentationsKHR(
                        device, execInfo, countBuf, null);
        int count = countBuf.get(0);
        if (err != VK10.VK_SUCCESS || count <= 0) {
            return List.of();
        }
        VkPipelineExecutableInternalRepresentationKHR.Buffer buf =
                VkPipelineExecutableInternalRepresentationKHR.calloc(count, stack);
        for (int i = 0; i < count; i++) {
            buf.get(i)
                    .sType(
                            KHRPipelineExecutableProperties
                                    .VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_INTERNAL_REPRESENTATION_KHR);
        }
        err =
                KHRPipelineExecutableProperties.vkGetPipelineExecutableInternalRepresentationsKHR(
                        device, execInfo, countBuf, buf);
        if (err != VK10.VK_SUCCESS) {
            return List.of();
        }

        List<ByteBuffer> allocations = new ArrayList<>(count);
        try {
            for (int i = 0; i < count; i++) {
                long size = buf.get(i).dataSize();
                if (size > 0 && size <= 8 * 1024 * 1024) {
                    ByteBuffer mem = MemoryUtil.memAlloc((int) size);
                    allocations.add(mem);
                    MemoryUtil.memPutAddress(
                            buf.get(i).address()
                                    + VkPipelineExecutableInternalRepresentationKHR.PDATA,
                            MemoryUtil.memAddress(mem));
                }
            }
            err =
                    KHRPipelineExecutableProperties
                            .vkGetPipelineExecutableInternalRepresentationsKHR(
                                    device, execInfo, countBuf, buf);
            if (err != VK10.VK_SUCCESS) {
                return List.of();
            }
            List<InternalRepresentation> list = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                VkPipelineExecutableInternalRepresentationKHR ir = buf.get(i);
                ByteBuffer dataBuf = ir.pData();
                byte[] bytes = new byte[0];
                if (dataBuf != null && ir.dataSize() > 0) {
                    int len = Math.toIntExact(Math.min(ir.dataSize(), dataBuf.capacity()));
                    bytes = new byte[len];
                    dataBuf.get(0, bytes, 0, len);
                }
                boolean isText = ir.isText();
                String text = isText ? decodeNullTerminatedUtf8(bytes) : "";
                list.add(
                        new InternalRepresentation(
                                ir.nameString(), ir.descriptionString(), isText, text, bytes));
            }
            return list;
        } finally {
            for (ByteBuffer mem : allocations) {
                MemoryUtil.memFree(mem);
            }
        }
    }

    static String formatStatisticValue(int format, long u64, long i64, double f64) {
        return switch (format) {
            case KHRPipelineExecutableProperties
                            .VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_BOOL32_KHR ->
                    u64 != 0L ? "true" : "false";
            case KHRPipelineExecutableProperties
                            .VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_INT64_KHR ->
                    Long.toString(i64);
            case KHRPipelineExecutableProperties
                            .VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_UINT64_KHR ->
                    Long.toUnsignedString(u64);
            case KHRPipelineExecutableProperties
                            .VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_FLOAT64_KHR ->
                    Double.toString(f64);
            default -> Long.toUnsignedString(u64);
        };
    }

    private static String decodeNullTerminatedUtf8(byte[] bytes) {
        int len = bytes.length;
        while (len > 0 && bytes[len - 1] == 0) {
            len--;
        }
        return new String(bytes, 0, len, StandardCharsets.UTF_8);
    }
}
