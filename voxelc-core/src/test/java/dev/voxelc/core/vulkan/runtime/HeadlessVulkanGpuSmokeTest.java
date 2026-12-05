package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DiagnosticsProvider;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.ExecutableStatistic;
import dev.voxelc.api.PipelineExecutableReport;
import dev.voxelc.api.ShaderInspectionSink;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.util.vma.VmaTotalStatistics;
import org.lwjgl.util.vma.VmaVulkanFunctions;
import org.lwjgl.vulkan.EXTDebugUtils;
import org.lwjgl.vulkan.EXTSubgroupSizeControl;
import org.lwjgl.vulkan.KHRPipelineExecutableProperties;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackDataEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCreateInfoEXT;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkLayerProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupSizeControlFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupSizeControlProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceSynchronization2FeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;
import org.lwjgl.vulkan.VkQueueFamilyProperties;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * L3 real-GPU headless Vulkan smoke test: creates a Vulkan 1.2+ compute device (auto-enabling
 * {@code VK_LAYER_KHRONOS_validation} when available), compiles and creates all 14 compute PSOs,
 * captures live driver ISA/register stats, verifies VMA zero-leak cleanup, and writes
 * {@code voxelc-core/build/reports/gpu-smoke-report.md}.
 */
@Tag("gpu")
final class HeadlessVulkanGpuSmokeTest {

    private static final String VVL_LAYER = "VK_LAYER_KHRONOS_validation";

    @Test
    void createsAllComputePipelinesCapturesLiveIsaAndPassesVvlAndVmaZeroLeak() throws Exception {
        List<String> vvlErrors = new CopyOnWriteArrayList<>();
        List<PipelineExecutableReport> isaReports = new CopyOnWriteArrayList<>();
        VkInstance instance = null;
        long debugMessenger = VK10.VK_NULL_HANDLE;
        VkDebugUtilsMessengerCallbackEXT debugCallback = null;
        VkDevice device = null;
        long allocator = 0L;
        VulkanBindlessDescriptorSet bindless = null;
        VulkanComputePipelineSet pipelineSet = null;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            boolean hasVvl = hasInstanceLayer(stack, VVL_LAYER);
            boolean hasDebugExt = hasInstanceExtension(stack, EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME);

            VkApplicationInfo appInfo = VkApplicationInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO)
                    .pApplicationName(stack.UTF8("VoxelC-GpuSmoke"))
                    .applicationVersion(1)
                    .pEngineName(stack.UTF8("VoxelC"))
                    .engineVersion(1)
                    .apiVersion(VK12.VK_API_VERSION_1_2);

            VkInstanceCreateInfo instInfo = VkInstanceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                    .pApplicationInfo(appInfo);

            if (hasVvl) {
                PointerBuffer layers = stack.mallocPointer(1);
                layers.put(0, stack.UTF8(VVL_LAYER));
                instInfo.ppEnabledLayerNames(layers);
            }
            if (hasDebugExt) {
                PointerBuffer exts = stack.mallocPointer(1);
                exts.put(0, stack.UTF8(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME));
                instInfo.ppEnabledExtensionNames(exts);
            }

            PointerBuffer pInst = stack.mallocPointer(1);
            int instErr = VK10.vkCreateInstance(instInfo, null, pInst);
            assumeTrue(instErr == VK10.VK_SUCCESS, "Vulkan instance unavailable (VkResult=" + instErr + ")");
            instance = new VkInstance(pInst.get(0), instInfo);

            if (hasVvl && hasDebugExt) {
                debugCallback = VkDebugUtilsMessengerCallbackEXT.create((severity, types, pData, userData) -> {
                    String msg = VkDebugUtilsMessengerCallbackDataEXT.create(pData).pMessageString();
                    if ((severity & EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT) != 0) {
                        vvlErrors.add(msg);
                    }
                    return VK10.VK_FALSE;
                });
                VkDebugUtilsMessengerCreateInfoEXT dbgInfo = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                        .sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
                        .messageSeverity(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT
                                | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT)
                        .messageType(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT
                                | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT
                                | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT)
                        .pfnUserCallback(debugCallback);
                LongBuffer pMessenger = stack.mallocLong(1);
                if (EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, dbgInfo, null, pMessenger) == VK10.VK_SUCCESS) {
                    debugMessenger = pMessenger.get(0);
                }
            }

            SelectedGpu gpu = selectPhysicalDevice(instance, stack);
            assumeTrue(gpu != null, "No Vulkan 1.2+ physical device with compute queue found");

            device = createLogicalDevice(gpu, stack);

            DiagnosticsSpi.registerProvider(new SmokeDiagnosticsProvider(isaReports));

            Map<ComputePassId, byte[]> spirvByPass = new EnumMap<>(ComputePassId.class);
            VirtualShaderOverlay overlay = BackendConfigGenerator.generateOverlay(BackendProfile.IMR_SSBO_MINMAX);
            try (ShaderCompilerBackend compiler = new RefuxSlangBackend()) {
                for (ComputePassId pass : ComputePassId.values()) {
                    String mod = pass.shaderPath().endsWith(".slang")
                            ? pass.shaderPath().substring(0, pass.shaderPath().length() - ".slang".length())
                            : pass.shaderPath();
                    CompiledArtifact artifact = compiler.compile(CompileRequest.classpath(
                            mod, pass.entryPoint(), ShaderStage.COMPUTE,
                            ShaderCompileOptions.spirv15(pass.compileMacros(), overlay)));
                    spirvByPass.put(pass, artifact.bytecode());
                }
            }

            bindless = new VulkanBindlessDescriptorSet(device);
            pipelineSet = new VulkanComputePipelineSet(
                    device,
                    spirvByPass,
                    bindless.descriptorSetLayout(),
                    gpu.subgroupSizeControl,
                    gpu.minSubgroupSize,
                    gpu.maxSubgroupSize);

            for (ComputePassId pass : ComputePassId.values()) {
                VulkanComputePipelineSet.PassPipeline pp = pipelineSet.get(pass);
                assertNotEquals(0L, pp.pipeline(), "Null VkPipeline for " + pass);
                assertNotEquals(0L, pp.pipelineLayout(), "Null VkPipelineLayout for " + pass);
            }

            if (gpu.pipelineExecutableProps) {
                assertFalse(isaReports.isEmpty(),
                        "Expected PipelineExecutableReport captures when VK_KHR_pipeline_executable_properties is enabled");
                for (PipelineExecutableReport report : isaReports) {
                    for (ExecutableStatistic stat : report.statistics()) {
                        String lower = stat.name().toLowerCase();
                        if (lower.contains("spill") || lower.contains("scratch")) {
                            assertEquals(0.0, parseNumericOrZero(stat.value()), 0.0,
                                    "Non-zero driver spill/scratch for " + report.passName() + ": " + stat.name());
                        }
                    }
                }
            }

            // VMA create -> allocate -> destroy -> assert 0 leaked allocations
            VmaVulkanFunctions funcs = VmaVulkanFunctions.calloc(stack).set(instance, device);
            VmaAllocatorCreateInfo allocCreateInfo = VmaAllocatorCreateInfo.calloc(stack)
                    .physicalDevice(gpu.device)
                    .device(device)
                    .instance(instance)
                    .pVulkanFunctions(funcs)
                    .vulkanApiVersion(VK12.VK_API_VERSION_1_2);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            assertEquals(VK10.VK_SUCCESS, Vma.vmaCreateAllocator(allocCreateInfo, pAlloc));
            allocator = pAlloc.get(0);

            VkBufferCreateInfo bufInfo = VkBufferCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(256)
                    .usage(VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo vmaAllocInfo = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_AUTO);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pBufAlloc = stack.mallocPointer(1);
            assertEquals(VK10.VK_SUCCESS, Vma.vmaCreateBuffer(allocator, bufInfo, vmaAllocInfo, pBuf, pBufAlloc, null));
            Vma.vmaDestroyBuffer(allocator, pBuf.get(0), pBufAlloc.get(0));

            VmaTotalStatistics stats = VmaTotalStatistics.calloc(stack);
            Vma.vmaCalculateStatistics(allocator, stats);
            assertEquals(0, stats.total().statistics().allocationCount(), "Leaked VMA allocations");
            assertEquals(0L, stats.total().statistics().allocationBytes(), "Leaked VMA bytes");

            writeSmokeReport(gpu, hasVvl, vvlErrors, isaReports, stats);
            assertTrue(vvlErrors.isEmpty(), "Vulkan Validation Layer errors:\n  " + String.join("\n  ", vvlErrors));
        } finally {
            DiagnosticsSpi.reset();
            if (pipelineSet != null) {
                pipelineSet.close();
            }
            if (bindless != null) {
                bindless.close();
            }
            if (allocator != 0L) {
                Vma.vmaDestroyAllocator(allocator);
            }
            if (device != null) {
                VK10.vkDestroyDevice(device, null);
            }
            if (instance != null && debugMessenger != VK10.VK_NULL_HANDLE) {
                EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, debugMessenger, null);
            }
            if (debugCallback != null) {
                debugCallback.free();
            }
            if (instance != null) {
                VK10.vkDestroyInstance(instance, null);
            }
        }
    }

    private static void writeSmokeReport(
            SelectedGpu gpu,
            boolean hasVvl,
            List<String> vvlErrors,
            List<PipelineExecutableReport> isaReports,
            VmaTotalStatistics vmaStats) throws Exception {
        StringBuilder md = new StringBuilder();
        md.append("# Headless Vulkan GPU Smoke Report\n\n");
        md.append("- **GPU**: `").append(gpu.name).append("`\n");
        md.append("- **Vulkan API**: `").append(VK10.VK_API_VERSION_MAJOR(gpu.apiVersion))
                .append('.').append(VK10.VK_API_VERSION_MINOR(gpu.apiVersion))
                .append('.').append(VK10.VK_API_VERSION_PATCH(gpu.apiVersion)).append("`\n");
        md.append("- **VVL (`VK_LAYER_KHRONOS_validation`)**: ")
                .append(hasVvl ? "ACTIVE (errors=" + vvlErrors.size() + ")" : "NOT INSTALLED").append('\n');
        md.append("- **SubgroupSizeControl**: ").append(gpu.subgroupSizeControl)
                .append(" (min=").append(gpu.minSubgroupSize).append(", max=").append(gpu.maxSubgroupSize).append(")\n");
        md.append("- **VMA Residual Allocations**: count=").append(vmaStats.total().statistics().allocationCount())
                .append(", bytes=").append(vmaStats.total().statistics().allocationBytes()).append("\n\n");
        md.append("## Live Driver Pipeline ISA Stats (`VK_KHR_pipeline_executable_properties`)\n\n");
        md.append("| Pass | Subgroup | Driver Statistics |\n");
        md.append("| :--- | :---: | :--- |\n");
        for (PipelineExecutableReport r : isaReports) {
            List<String> stats = new ArrayList<>();
            for (ExecutableStatistic s : r.statistics()) {
                stats.add(s.name() + "=" + s.value());
            }
            md.append("| `").append(r.passName()).append("` | ").append(r.subgroupSize())
                    .append(" | ").append(stats.isEmpty() ? "(none)" : String.join(", ", stats)).append(" |\n");
        }
        Path out = Path.of("build/reports/gpu-smoke-report.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, md.toString(), StandardCharsets.UTF_8);
    }

    private static SelectedGpu selectPhysicalDevice(VkInstance instance, MemoryStack stack) {
        IntBuffer count = stack.ints(0);
        VK10.vkEnumeratePhysicalDevices(instance, count, null);
        if (count.get(0) == 0) {
            return null;
        }
        PointerBuffer devs = stack.mallocPointer(count.get(0));
        VK10.vkEnumeratePhysicalDevices(instance, count, devs);

        SelectedGpu best = null;
        for (int i = 0; i < count.get(0); i++) {
            VkPhysicalDevice pd = new VkPhysicalDevice(devs.get(i), instance);
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(pd, props);
            if (props.apiVersion() < VK12.VK_API_VERSION_1_2) {
                continue;
            }
            int queueFamily = findComputeQueueFamily(pd, stack);
            if (queueFamily < 0) {
                continue;
            }
            Set<String> exts = enumerateDeviceExtensions(pd, stack);
            if (!exts.contains(KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME)) {
                continue;
            }

            boolean hasSync2Ext = exts.contains(KHRSynchronization2.VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME);
            boolean hasSubgroupCtrl = exts.contains(EXTSubgroupSizeControl.VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME);
            boolean hasIsaExt = exts.contains(KHRPipelineExecutableProperties.VK_KHR_PIPELINE_EXECUTABLE_PROPERTIES_EXTENSION_NAME);

            int minSg = 32;
            int maxSg = 32;
            if (VulkanPhysicalDeviceProber.shouldQuerySubgroupSizeControl(props.apiVersion(), exts)) {
                VkPhysicalDeviceSubgroupSizeControlProperties sgProps =
                        VkPhysicalDeviceSubgroupSizeControlProperties.calloc(stack)
                                .sType(VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_SIZE_CONTROL_PROPERTIES);
                org.lwjgl.vulkan.VkPhysicalDeviceProperties2 p2 =
                        org.lwjgl.vulkan.VkPhysicalDeviceProperties2.calloc(stack)
                                .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
                                .pNext(sgProps);
                VK11.vkGetPhysicalDeviceProperties2(pd, p2);
                minSg = sgProps.minSubgroupSize();
                maxSg = sgProps.maxSubgroupSize();
            }

            SelectedGpu candidate = new SelectedGpu(
                    pd, props.deviceNameString(), props.apiVersion(), props.deviceType(),
                    queueFamily, hasSync2Ext, hasSubgroupCtrl, hasIsaExt, minSg, maxSg);
            if (best == null || props.deviceType() == VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
                best = candidate;
                if (props.deviceType() == VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
                    break;
                }
            }
        }
        return best;
    }

    private static VkDevice createLogicalDevice(SelectedGpu gpu, MemoryStack stack) {
        VkDeviceQueueCreateInfo.Buffer queueInfo = VkDeviceQueueCreateInfo.calloc(1, stack)
                .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                .queueFamilyIndex(gpu.queueFamily)
                .pQueuePriorities(stack.floats(1.0f));

        List<String> enabledExts = new ArrayList<>();
        enabledExts.add(KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME);
        if (gpu.sync2Ext) {
            enabledExts.add(KHRSynchronization2.VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME);
        }
        if (gpu.subgroupSizeControl) {
            enabledExts.add(EXTSubgroupSizeControl.VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME);
        }
        if (gpu.pipelineExecutableProps) {
            enabledExts.add(KHRPipelineExecutableProperties.VK_KHR_PIPELINE_EXECUTABLE_PROPERTIES_EXTENSION_NAME);
        }
        PointerBuffer pExts = stack.mallocPointer(enabledExts.size());
        for (int i = 0; i < enabledExts.size(); i++) {
            pExts.put(i, stack.UTF8(enabledExts.get(i)));
        }

        VkPhysicalDeviceFeatures2 features2 = VkPhysicalDeviceFeatures2.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2);
        features2.features()
                .shaderInt64(true)
                .shaderStorageImageReadWithoutFormat(true)
                .shaderStorageImageWriteWithoutFormat(true);

        VkPhysicalDeviceVulkan12Features vk12 = VkPhysicalDeviceVulkan12Features.calloc(stack)
                .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES)
                .shaderBufferInt64Atomics(true)
                .descriptorBindingPartiallyBound(true)
                .descriptorBindingSampledImageUpdateAfterBind(true)
                .runtimeDescriptorArray(true)
                .shaderSampledImageArrayNonUniformIndexing(true);
        long pNextChain = vk12.address();

        if (gpu.sync2Ext) {
            VkPhysicalDeviceSynchronization2FeaturesKHR sync2 = VkPhysicalDeviceSynchronization2FeaturesKHR.calloc(stack)
                    .sType(KHRSynchronization2.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES_KHR)
                    .synchronization2(true)
                    .pNext(pNextChain);
            pNextChain = sync2.address();
        }
        if (gpu.subgroupSizeControl) {
            VkPhysicalDeviceSubgroupSizeControlFeatures sg = VkPhysicalDeviceSubgroupSizeControlFeatures.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_SIZE_CONTROL_FEATURES)
                    .subgroupSizeControl(true)
                    .pNext(pNextChain);
            pNextChain = sg.address();
        }
        if (gpu.pipelineExecutableProps) {
            VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR isa =
                    VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR.calloc(stack)
                            .sType(KHRPipelineExecutableProperties
                                    .VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PIPELINE_EXECUTABLE_PROPERTIES_FEATURES_KHR)
                            .pipelineExecutableInfo(true)
                            .pNext(pNextChain);
            pNextChain = isa.address();
        }
        features2.pNext(pNextChain);

        VkDeviceCreateInfo devInfo = VkDeviceCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                .pNext(features2.address())
                .pQueueCreateInfos(queueInfo)
                .ppEnabledExtensionNames(pExts);

        PointerBuffer pDev = stack.mallocPointer(1);
        int err = VK10.vkCreateDevice(gpu.device, devInfo, null, pDev);
        assertEquals(VK10.VK_SUCCESS, err, "vkCreateDevice failed with VkResult " + err);
        return new VkDevice(pDev.get(0), gpu.device, devInfo);
    }

    private static int findComputeQueueFamily(VkPhysicalDevice pd, MemoryStack stack) {
        IntBuffer count = stack.ints(0);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(pd, count, null);
        VkQueueFamilyProperties.Buffer props = VkQueueFamilyProperties.calloc(count.get(0), stack);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(pd, count, props);
        for (int i = 0; i < props.capacity(); i++) {
            if ((props.get(i).queueFlags() & VK10.VK_QUEUE_COMPUTE_BIT) != 0) {
                return i;
            }
        }
        return -1;
    }

    private static Set<String> enumerateDeviceExtensions(VkPhysicalDevice pd, MemoryStack stack) {
        IntBuffer count = stack.ints(0);
        VK10.vkEnumerateDeviceExtensionProperties(pd, (String) null, count, null);
        Set<String> names = new HashSet<>();
        try (VkExtensionProperties.Buffer props = VkExtensionProperties.calloc(count.get(0))) {
            VK10.vkEnumerateDeviceExtensionProperties(pd, (String) null, count, props);
            for (int i = 0; i < props.capacity(); i++) {
                names.add(props.get(i).extensionNameString());
            }
        }
        return names;
    }

    private static boolean hasInstanceLayer(MemoryStack stack, String layerName) {
        IntBuffer count = stack.ints(0);
        VK10.vkEnumerateInstanceLayerProperties(count, null);
        try (VkLayerProperties.Buffer props = VkLayerProperties.calloc(count.get(0))) {
            VK10.vkEnumerateInstanceLayerProperties(count, props);
            for (int i = 0; i < props.capacity(); i++) {
                if (layerName.equals(props.get(i).layerNameString())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasInstanceExtension(MemoryStack stack, String extName) {
        IntBuffer count = stack.ints(0);
        VK10.vkEnumerateInstanceExtensionProperties((String) null, count, null);
        try (VkExtensionProperties.Buffer props = VkExtensionProperties.calloc(count.get(0))) {
            VK10.vkEnumerateInstanceExtensionProperties((String) null, count, props);
            for (int i = 0; i < props.capacity(); i++) {
                if (extName.equals(props.get(i).extensionNameString())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static double parseNumericOrZero(String raw) {
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ignored) {
            return 0.0;
        }
    }

    private record SelectedGpu(
            VkPhysicalDevice device,
            String name,
            int apiVersion,
            int deviceType,
            int queueFamily,
            boolean sync2Ext,
            boolean subgroupSizeControl,
            boolean pipelineExecutableProps,
            int minSubgroupSize,
            int maxSubgroupSize
    ) {
    }

    private static final class SmokeDiagnosticsProvider implements DiagnosticsProvider {
        private final List<PipelineExecutableReport> sink;

        private SmokeDiagnosticsProvider(List<PipelineExecutableReport> sink) {
            this.sink = sink;
        }

        @Override
        public String providerId() {
            return "gpu-smoke";
        }

        @Override
        public boolean shaderIsaInspectionEnabled() {
            return true;
        }

        @Override
        public ShaderInspectionSink shaderInspectionSink() {
            return new ShaderInspectionSink() {
                @Override
                public void publishReport(PipelineExecutableReport report) {
                    if (report != null) {
                        sink.add(report);
                    }
                }

                @Override
                public void clearReports() {
                    sink.clear();
                }
            };
        }

        @Override
        public void onAttach(ControlHostBridge controlHost) {
        }
    }
}
