package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DiagnosticsProvider;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.DriverIsaMetrics;
import dev.voxelc.api.GpuOccupancyModel;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.PipelineCompileConfig;
import dev.voxelc.api.PipelineExecutableReport;
import dev.voxelc.api.ShaderInspectionSink;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.hardware.GpuArchitectureTier;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.HandTileRoi;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.telemetry.VulkanTimestampProfiler;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaTotalStatistics;
import org.lwjgl.vulkan.EXTDebugUtils;
import org.lwjgl.vulkan.EXTSubgroupSizeControl;
import org.lwjgl.vulkan.EXTValidationFeatures;
import org.lwjgl.vulkan.KHRPipelineExecutableProperties;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.KHRShaderIntegerDotProduct;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkBufferMemoryBarrier2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackDataEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCreateInfoEXT;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkLayerProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDeviceShaderIntegerDotProductFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupSizeControlFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupSizeControlProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceSynchronization2FeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkValidationFeaturesEXT;

/**
 * L3 real-GPU headless Vulkan smoke test: creates a strict Vulkan 1.2 baseline instance and device
 * ({@code VK_API_VERSION_1_2} + {@code VK_KHR_synchronization2} + optional {@code
 * VK_EXT_subgroup_size_control}, matching Renderpearl and {@link VmaVulkanRuntime}, auto-enabling
 * {@code VK_LAYER_KHRONOS_validation} when available), creates all 15 compute PSOs, decodes driver
 * ISA/local-memory/SGPR/occupancy stats, executes a real 4-frame {@code 16x16} World + Hand +
 * VanillaSolidSeed + fallback-texture CommandBuffer submission through {@link VulkanFrameExecutor},
 * verifies timestamp queries and VMA zero-leak cleanup, and writes {@code
 * voxelc-core/build/reports/gpu-smoke-report.md}.
 */
@Tag("gpu")
final class HeadlessVulkanGpuSmokeTest {

    private static final String VVL_LAYER = "VK_LAYER_KHRONOS_validation";
    private static final int PASCAL_HOT_PASS_VGPR_HARD_CAP = 64;
    private static final int PASCAL_HOT_PASS_VGPR_OBSERVATIONAL_TARGET = 48;
    private static final double PASCAL_HOT_PASS_MIN_OCCUPANCY_PCT = 50.0;
    private static final int NON_PASCAL_HOT_PASS_VGPR_HARD_CAP = 96;
    private static final Set<String> TIER_A_HOT_PASSES =
            Set.of(
                    "RASTER_TRANSLUCENT",
                    "BLIT_VOXEL",
                    "BLIT_GENERAL",
                    "RASTER_LARRABEE_CUTOUT",
                    "QUAD_SETUP_GENERAL",
                    "RASTER_MICRO_CUTOUT",
                    "QUAD_SETUP_DYNAMIC");

    @Test
    void createsAllComputePipelinesSubmitsVirtualFramesAndPassesVvlAndVmaZeroLeak()
            throws Exception {
        List<String> vvlErrors = new CopyOnWriteArrayList<>();
        List<PipelineExecutableReport> isaReports = new CopyOnWriteArrayList<>();
        VkInstance instance = null;
        long debugMessenger = VK10.VK_NULL_HANDLE;
        VkDebugUtilsMessengerCallbackEXT debugCallback = null;
        VkDevice device = null;
        VulkanBindlessDescriptorSet bindless = null;
        VulkanComputePipelineSet pipelineSet = null;
        VmaVulkanRuntime runtime = null;
        long commandPool = VK10.VK_NULL_HANDLE;
        long fence = VK10.VK_NULL_HANDLE;
        long queryPool = VK10.VK_NULL_HANDLE;
        VmaVulkanRuntime.GpuImage dummyAtlas = null;
        VmaVulkanRuntime.GpuBuffer dynBuf = null;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            boolean hasVvl = hasInstanceLayer(stack, VVL_LAYER);
            boolean hasDebugExt =
                    hasInstanceExtension(
                                    stack, null, EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME)
                            || (hasVvl
                                    && hasInstanceExtension(
                                            stack,
                                            VVL_LAYER,
                                            EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME));
            boolean hasSyncValExt =
                    hasVvl
                            && (hasInstanceExtension(
                                            stack,
                                            null,
                                            EXTValidationFeatures
                                                    .VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME)
                                    || hasInstanceExtension(
                                            stack,
                                            VVL_LAYER,
                                            EXTValidationFeatures
                                                    .VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME));

            IntBuffer instVer = stack.ints(0);
            int supportedInstApi =
                    VK11.vkEnumerateInstanceVersion(instVer) == VK10.VK_SUCCESS
                            ? instVer.get(0)
                            : VK10.VK_API_VERSION_1_0;
            assumeTrue(
                    supportedInstApi >= VK12.VK_API_VERSION_1_2, "Vulkan 1.2+ loader unavailable");

            VkApplicationInfo appInfo =
                    VkApplicationInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO)
                            .pApplicationName(stack.UTF8("VoxelC-GpuSmoke"))
                            .applicationVersion(1)
                            .pEngineName(stack.UTF8("VoxelC"))
                            .engineVersion(1)
                            .apiVersion(VK12.VK_API_VERSION_1_2);

            VkInstanceCreateInfo instInfo =
                    VkInstanceCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                            .pApplicationInfo(appInfo);

            if (hasVvl) {
                PointerBuffer layers = stack.mallocPointer(1);
                layers.put(0, stack.UTF8(VVL_LAYER));
                instInfo.ppEnabledLayerNames(layers);
            }
            if (hasDebugExt && hasSyncValExt) {
                PointerBuffer exts = stack.mallocPointer(2);
                exts.put(0, stack.UTF8(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME));
                exts.put(
                        1,
                        stack.UTF8(
                                EXTValidationFeatures.VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME));
                instInfo.ppEnabledExtensionNames(exts);
            } else if (hasDebugExt) {
                PointerBuffer exts = stack.mallocPointer(1);
                exts.put(0, stack.UTF8(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME));
                instInfo.ppEnabledExtensionNames(exts);
            } else if (hasSyncValExt) {
                PointerBuffer exts = stack.mallocPointer(1);
                exts.put(
                        0,
                        stack.UTF8(
                                EXTValidationFeatures.VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME));
                instInfo.ppEnabledExtensionNames(exts);
            }
            if (hasSyncValExt) {
                VkValidationFeaturesEXT valFeats =
                        VkValidationFeaturesEXT.calloc(stack)
                                .sType(
                                        EXTValidationFeatures
                                                .VK_STRUCTURE_TYPE_VALIDATION_FEATURES_EXT)
                                .pEnabledValidationFeatures(
                                        stack.ints(
                                                EXTValidationFeatures
                                                        .VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT));
                instInfo.pNext(valFeats.address());
            }

            PointerBuffer pInst = stack.mallocPointer(1);
            int instErr = VK10.vkCreateInstance(instInfo, null, pInst);
            assumeTrue(
                    instErr == VK10.VK_SUCCESS,
                    "Vulkan instance unavailable (VkResult=" + instErr + ")");
            instance = new VkInstance(pInst.get(0), instInfo);

            if (hasVvl && hasDebugExt) {
                debugCallback =
                        VkDebugUtilsMessengerCallbackEXT.create(
                                (severity, types, pData, userData) -> {
                                    String msg =
                                            VkDebugUtilsMessengerCallbackDataEXT.create(pData)
                                                    .pMessageString();
                                    if ((severity
                                                    & EXTDebugUtils
                                                            .VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                                            != 0) {
                                        vvlErrors.add(msg);
                                    }
                                    return VK10.VK_FALSE;
                                });
                VkDebugUtilsMessengerCreateInfoEXT dbgInfo =
                        VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                                .sType(
                                        EXTDebugUtils
                                                .VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
                                .messageSeverity(
                                        EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT
                                                | EXTDebugUtils
                                                        .VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT)
                                .messageType(
                                        EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT
                                                | EXTDebugUtils
                                                        .VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT
                                                | EXTDebugUtils
                                                        .VK_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT)
                                .pfnUserCallback(debugCallback);
                LongBuffer pMessenger = stack.mallocLong(1);
                if (EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(
                                instance, dbgInfo, null, pMessenger)
                        == VK10.VK_SUCCESS) {
                    debugMessenger = pMessenger.get(0);
                }
            }

            SelectedGpu gpu = selectPhysicalDevice(instance, stack);
            assumeTrue(gpu != null, "No Vulkan 1.2+ physical device with compute queue found");
            assumeTrue(
                    gpu.supportsCoreVoxelCFeatures,
                    "Physical device " + gpu.name + " lacks required Vulkan 1.2 VoxelC features");

            device = createLogicalDevice(gpu, stack);
            VulkanPhysicalDeviceInfo vkInfo =
                    VulkanPhysicalDeviceProber.probe(
                            gpu.device,
                            true,
                            true,
                            gpu.shaderSharedInt64Atomics,
                            true,
                            gpu.subgroupSizeControl);
            AdaptiveParameterSolver.SolvedParameters solved = AdaptiveParameterSolver.solve(vkInfo);
            HardwareSnapshot hwSnapshot = solved.toHardwareSnapshot(vkInfo);
            GpuArchitectureTier archTier =
                    GpuArchitectureTier.classify(
                            vkInfo.vendorId(), vkInfo.deviceType(), vkInfo.deviceName());
            boolean fastHalf =
                    AdaptiveParameterSolver.supportsFastHalf(vkInfo, vkInfo.shaderFloat16());
            CapabilityEvaluator.CapabilityDecision decision =
                    CapabilityEvaluator.evaluate(
                            CapabilityEvaluator.CapabilityInput.builder()
                                    .enabledByUser(true)
                                    .vulkanBackendAvailable(true)
                                    .shaderInt64(true)
                                    .shaderBufferInt64Atomics(true)
                                    .shaderSharedInt64Atomics(vkInfo.shaderSharedInt64Atomics())
                                    .bindlessTextures(vkInfo.bindlessTextures())
                                    .subgroupSizeControl(vkInfo.subgroupSizeControl())
                                    .samplerFilterMinmax(vkInfo.samplerFilterMinmax())
                                    .fastHalf(fastHalf)
                                    .architectureTier(archTier)
                                    .r32SfloatStorageImage(vkInfo.r32SfloatStorageImage())
                                    .build());
            assertTrue(
                    decision.isActive(),
                    "Expected ACTIVE capability decision, got: " + decision.reason());

            ComputePipelineCompilePlan primaryPlan =
                    ComputePipelineCompilePlan.resolve(
                            hwSnapshot, decision.backendProfile(), true, false, false);
            BackendProfile activeProfile = primaryPlan.backendProfile();
            GpuOccupancyModel.ArchProfile archProfile =
                    GpuOccupancyModel.inferProfile(
                            hwSnapshot.gpuName(),
                            hwSnapshot.vendorId(),
                            vkInfo.minSubgroupSize() > 0
                                    ? vkInfo.minSubgroupSize()
                                    : vkInfo.subgroupSize(),
                            hwSnapshot.maxSharedMemoryBytes());

            AtomicReference<PipelineCompileConfig> publishedCompileConfig = new AtomicReference<>();
            DiagnosticsSpi.registerProvider(
                    new SmokeDiagnosticsProvider(isaReports, publishedCompileConfig));
            PipelineCompileConfig expectedApiConfig = primaryPlan.toApiConfig();
            DiagnosticsSpi.shaderInspectionSink().publishCompileConfig(expectedApiConfig);
            assertEquals(expectedApiConfig, publishedCompileConfig.get());

            Map<ComputePassId, byte[]> spirvByPass;
            Map<ComputePassId, byte[]> baselineDiagSpirvByPass;
            ComputePipelineCompilePlan baselineDiagPlan =
                    ComputePipelineCompilePlan.resolve(
                            hwSnapshot, BackendProfile.BASELINE_SSBO, true, false, true);
            try (ShaderCompilerBackend compiler = SharedTestShaderCompiler.backend()) {
                spirvByPass = compileAllComputePasses(compiler, primaryPlan);
                baselineDiagSpirvByPass =
                        baselineDiagPlan.backendProfile() == primaryPlan.backendProfile()
                                        && baselineDiagPlan
                                                .computeMacros()
                                                .equals(primaryPlan.computeMacros())
                                ? spirvByPass
                                : compileAllComputePasses(compiler, baselineDiagPlan);
            }

            bindless = new VulkanBindlessDescriptorSet(device);
            pipelineSet =
                    new VulkanComputePipelineSet(
                            device,
                            spirvByPass,
                            bindless.descriptorSetLayout(),
                            gpu.subgroupSizeControl,
                            gpu.minSubgroupSize,
                            gpu.maxSubgroupSize,
                            null,
                            null,
                            primaryPlan.specializationConstants());

            for (ComputePassId pass : ComputePassId.values()) {
                VulkanComputePipelineSet.PassPipeline pp = pipelineSet.get(pass);
                assertNotEquals(0L, pp.pipeline(), "Null VkPipeline for " + pass);
                assertNotEquals(0L, pp.pipelineLayout(), "Null VkPipelineLayout for " + pass);
            }

            List<IsaRow> decodedIsa = new ArrayList<>();
            List<IsaRow> tierADecodedIsa = new ArrayList<>();
            ComputePipelineCompilePlan tierAPlan = primaryPlan.withTierATextures(true);
            if (gpu.pipelineExecutableProps) {
                assertFalse(
                        isaReports.isEmpty(),
                        "Expected PipelineExecutableReport captures when VK_KHR_pipeline_executable_properties is enabled");
                int hotPassVgprCap =
                        archProfile == GpuOccupancyModel.ArchProfile.PASCAL_SM61
                                ? PASCAL_HOT_PASS_VGPR_HARD_CAP
                                : NON_PASCAL_HOT_PASS_VGPR_HARD_CAP;
                for (PipelineExecutableReport report : isaReports) {
                    DriverIsaMetrics m = DriverIsaMetrics.fromReport(report);
                    GpuOccupancyModel.OccupancyResult occ = m.computeOccupancy(archProfile);
                    assertFalse(
                            m.hasSpillOrScratchViolation(archProfile),
                            "Driver spill/scratch violation for "
                                    + m.passName()
                                    + ": lmem="
                                    + m.localMemoryBytes()
                                    + " B, spill="
                                    + m.explicitSpillBytes()
                                    + " B, spillInstr="
                                    + m.spillInstructionCount()
                                    + ", baseline="
                                    + DriverIsaMetrics.maxAllowedLocalScratchBytes(
                                            m.passName(), archProfile)
                                    + " B");
                    assertEquals(
                            0L,
                            m.localMemoryBytes(),
                            "Repo-wide 0 B Local Memory gate failed for " + m.passName());
                    assertEquals(
                            0L,
                            m.explicitSpillBytes(),
                            "Repo-wide 0 B explicit spill gate failed for " + m.passName());
                    assertEquals(
                            0,
                            m.spillInstructionCount(),
                            "Repo-wide 0 spill instruction gate failed for " + m.passName());
                    if (TIER_A_HOT_PASSES.contains(m.passName())
                            || "QUAD_SETUP".equals(m.passName())) {
                        assertTrue(
                                m.vgprs() <= hotPassVgprCap,
                                m.passName()
                                        + " live VGPRs must be <= "
                                        + hotPassVgprCap
                                        + " on "
                                        + archProfile.id()
                                        + ", got "
                                        + m.vgprs());
                        if (archProfile == GpuOccupancyModel.ArchProfile.PASCAL_SM61) {
                            assertTrue(
                                    occ.occupancyPct() >= PASCAL_HOT_PASS_MIN_OCCUPANCY_PCT,
                                    m.passName()
                                            + " live occupancy must be >= "
                                            + PASCAL_HOT_PASS_MIN_OCCUPANCY_PCT
                                            + "% on Pascal sm_61, got "
                                            + occ.formatCompact());
                        }
                    }
                    if ("HIZ_BUILD_PASS_A".equals(m.passName())) {
                        assertTrue(
                                m.sharedMemoryBytes() <= 256L,
                                "HIZ_BUILD_PASS_A driver LDS must be <= 256 B, got "
                                        + m.sharedMemoryBytes()
                                        + " B");
                        if (archProfile == GpuOccupancyModel.ArchProfile.PASCAL_SM61) {
                            assertTrue(
                                    m.vgprs() <= PASCAL_HOT_PASS_VGPR_HARD_CAP,
                                    "HIZ_BUILD_PASS_A live VGPRs must be <= "
                                            + PASCAL_HOT_PASS_VGPR_HARD_CAP
                                            + " on Pascal sm_61, got "
                                            + m.vgprs());
                        }
                    }
                    assertFalse(
                            m.hasSgprHardViolation(archProfile),
                            "Driver SGPR hard cap violation for "
                                    + m.passName()
                                    + ": sgprs="
                                    + m.sgprs());
                    decodedIsa.add(new IsaRow(m, occ));
                }

                // Verify production kEnableTierATextures=1 ISA across all passes (closes CI Tier-A
                // blind spot).
                tierADecodedIsa.addAll(
                        verifyTierAIsaSet(
                                device,
                                spirvByPass,
                                bindless.descriptorSetLayout(),
                                gpu,
                                archProfile,
                                tierAPlan,
                                isaReports));

                // Verify live-profile + kEnableDiagCounters=1 ISA across all passes.
                ComputePipelineCompilePlan liveDiagPlan = primaryPlan.withDiagCounters(true);
                verifyDiagIsaSet(
                        device,
                        spirvByPass,
                        bindless.descriptorSetLayout(),
                        gpu,
                        archProfile,
                        liveDiagPlan,
                        isaReports,
                        "LiveDiag(" + liveDiagPlan.backendProfile() + ")");

                // Verify golden BASELINE_SSBO + kEnableDiagCounters=1 ISA across all passes.
                verifyDiagIsaSet(
                        device,
                        baselineDiagSpirvByPass,
                        bindless.descriptorSetLayout(),
                        gpu,
                        archProfile,
                        baselineDiagPlan,
                        isaReports,
                        "BaselineDiag(BASELINE_SSBO)");
            }

            // Verify on-demand F8 cold specialization for RASTER_TRANSLUCENT (WIREFRAME != SHADED)
            // + cache hit
            VulkanComputePipelineSet.PassPipeline shadedTrans =
                    pipelineSet.getForMode(
                            ComputePassId.RASTER_TRANSLUCENT, DebugViewMode.SHADED.shaderModeId());
            assertEquals(pipelineSet.get(ComputePassId.RASTER_TRANSLUCENT), shadedTrans);
            VulkanComputePipelineSet.PassPipeline wireTrans =
                    pipelineSet.getForMode(
                            ComputePassId.RASTER_TRANSLUCENT,
                            DebugViewMode.WIREFRAME.shaderModeId());
            assertNotEquals(
                    shadedTrans.pipeline(),
                    wireTrans.pipeline(),
                    "On-demand F8 cold specialization must build a distinct VkPipeline for WIREFRAME");
            assertEquals(
                    wireTrans,
                    pipelineSet.getForMode(
                            ComputePassId.RASTER_TRANSLUCENT,
                            DebugViewMode.WIREFRAME.shaderModeId()),
                    "Repeat F8 debug lookup must hit cached specialized pipeline");

            runtime = new VmaVulkanRuntime(device);
            String submitStatus;
            if (gpu.hasGraphicsQueue && gpu.sync2Ext) {
                assertTrue(
                        device.getCapabilities().Vulkan12,
                        "Expected Vulkan 1.2 device capabilities");
                assertFalse(
                        device.getCapabilities().Vulkan13,
                        "Vulkan 1.2 baseline instance must not bind Vulkan 1.3 core capabilities");
                assertTrue(
                        device.getCapabilities().VK_KHR_synchronization2,
                        "Expected VK_KHR_synchronization2 extension capabilities");
                // Odd 35x33 viewport (hiZMipCount=6 > 5) exercises both HIZ_BUILD_PASS_A (odd
                // border) and HIZ_BUILD_PASS_B (TLD.LZ) under VVL.
                ViewportResourceSet vr = runtime.allocateViewportResources(35, 33, 4096, 4096, 0L);
                vr = runtime.ensureInternalOverlayTargets();
                dummyAtlas =
                        runtime.createImageWithViews(VK10.VK_FORMAT_R8G8B8A8_UNORM, 1, 1, 1, false);
                bindless.updateDescriptorSlot(0, dummyAtlas.fullView(), dummyAtlas.sampler());
                dynBuf =
                        runtime.createDeviceBuffer(
                                256,
                                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                                        | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT);

                PointerBuffer pQueue = stack.mallocPointer(1);
                VK10.vkGetDeviceQueue(device, gpu.queueFamily, 0, pQueue);
                VkQueue queue = new VkQueue(pQueue.get(0), device);

                LongBuffer pHandle = stack.mallocLong(1);
                assertEquals(
                        VK10.VK_SUCCESS,
                        VK10.vkCreateCommandPool(
                                device,
                                VkCommandPoolCreateInfo.calloc(stack)
                                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                                        .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                                        .queueFamilyIndex(gpu.queueFamily),
                                null,
                                pHandle));
                commandPool = pHandle.get(0);

                PointerBuffer pCmd = stack.mallocPointer(1);
                assertEquals(
                        VK10.VK_SUCCESS,
                        VK10.vkAllocateCommandBuffers(
                                device,
                                VkCommandBufferAllocateInfo.calloc(stack)
                                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                                        .commandPool(commandPool)
                                        .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                                        .commandBufferCount(1),
                                pCmd));
                VkCommandBuffer cmd = new VkCommandBuffer(pCmd.get(0), device);

                assertEquals(
                        VK10.VK_SUCCESS,
                        VK10.vkCreateFence(
                                device,
                                VkFenceCreateInfo.calloc(stack)
                                        .sType(VK10.VK_STRUCTURE_TYPE_FENCE_CREATE_INFO),
                                null,
                                pHandle));
                fence = pHandle.get(0);

                assertEquals(
                        VK10.VK_SUCCESS,
                        VK10.vkCreateQueryPool(
                                device,
                                VkQueryPoolCreateInfo.calloc(stack)
                                        .sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
                                        .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
                                        .queryCount(VulkanTimestampProfiler.TOTAL_QUERIES),
                                null,
                                pHandle));
                queryPool = pHandle.get(0);

                submitStatus =
                        runTwoVirtualFrames(
                                device,
                                queue,
                                cmd,
                                fence,
                                queryPool,
                                runtime,
                                vr,
                                activeProfile,
                                pipelineSet,
                                bindless.descriptorSet(),
                                dummyAtlas,
                                dynBuf,
                                stack);

                try (VulkanComputePipelineSet tierAPipelines =
                        new VulkanComputePipelineSet(
                                device,
                                spirvByPass,
                                bindless.descriptorSetLayout(),
                                gpu.subgroupSizeControl,
                                gpu.minSubgroupSize,
                                gpu.maxSubgroupSize,
                                null,
                                null,
                                tierAPlan.specializationConstants())) {
                    submitStatus +=
                            " + "
                                    + runUnfencedThreeFrameSyncValBurst(
                                            device,
                                            queue,
                                            commandPool,
                                            fence,
                                            runtime,
                                            vr,
                                            activeProfile,
                                            tierAPipelines,
                                            bindless,
                                            dummyAtlas,
                                            dynBuf,
                                            stack);
                }

                runtime.destroyImage(dummyAtlas);
                dummyAtlas = null;
                runtime.destroyBuffer(dynBuf);
                dynBuf = null;
            } else {
                dynBuf = runtime.createDeviceBuffer(256, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
                runtime.destroyBuffer(dynBuf);
                dynBuf = null;
                submitStatus = "SKIPPED (requires graphics+compute queue & Sync2)";
            }
            runtime.destroyAll();

            VmaTotalStatistics vmaStats = VmaTotalStatistics.calloc(stack);
            Vma.vmaCalculateStatistics(runtime.allocatorHandle(), vmaStats);
            assertEquals(
                    0, vmaStats.total().statistics().allocationCount(), "Leaked VMA allocations");
            assertEquals(0L, vmaStats.total().statistics().allocationBytes(), "Leaked VMA bytes");

            writeSmokeReport(
                    gpu,
                    vkInfo,
                    hwSnapshot,
                    archProfile,
                    primaryPlan,
                    tierAPlan,
                    hasVvl,
                    hasSyncValExt,
                    vvlErrors,
                    submitStatus,
                    decodedIsa,
                    tierADecodedIsa,
                    vmaStats);
            assertTrue(
                    vvlErrors.isEmpty(),
                    "Vulkan Validation Layer errors:\n  " + String.join("\n  ", vvlErrors));
        } finally {
            DiagnosticsSpi.reset();
            if (runtime != null) {
                runtime.destroyImage(dummyAtlas);
                runtime.destroyBuffer(dynBuf);
                runtime.close();
            }
            if (device != null) {
                if (queryPool != VK10.VK_NULL_HANDLE) {
                    VK10.vkDestroyQueryPool(device, queryPool, null);
                }
                if (fence != VK10.VK_NULL_HANDLE) {
                    VK10.vkDestroyFence(device, fence, null);
                }
                if (commandPool != VK10.VK_NULL_HANDLE) {
                    VK10.vkDestroyCommandPool(device, commandPool, null);
                }
            }
            if (pipelineSet != null) {
                pipelineSet.close();
            }
            if (bindless != null) {
                bindless.close();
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

    private static String runTwoVirtualFrames(
            VkDevice device,
            VkQueue queue,
            VkCommandBuffer cmd,
            long fence,
            long queryPool,
            VmaVulkanRuntime runtime,
            ViewportResourceSet vr,
            BackendProfile activeProfile,
            VulkanComputePipelineSet pipelineSet,
            long bindlessSet,
            VmaVulkanRuntime.GpuImage dummyAtlas,
            VmaVulkanRuntime.GpuBuffer dynBuf,
            MemoryStack stack) {
        ByteBuffer frameBytes = createTestFrameUniforms(vr.sizing());
        ByteBuffer shadingBytes = createTestShadingUniforms();
        ByteBuffer skyBytes = createTestSkyUniforms();
        BackendStrategyBundle strategies = BackendStrategyBundle.assemble(activeProfile);

        // Frame 0: UNDEFINED images, initializes dummy atlas and dynBuf, runs full World
        // RenderGraph
        VK10.vkResetCommandBuffer(cmd, 0);
        VK10.vkResetFences(device, fence);
        assertEquals(
                VK10.VK_SUCCESS,
                VK10.vkBeginCommandBuffer(
                        cmd,
                        VkCommandBufferBeginInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)));

        VK10.vkCmdResetQueryPool(
                cmd,
                queryPool,
                VulkanTimestampProfiler.baseQueryIndex(0L),
                VulkanTimestampProfiler.QUERIES_PER_FRAME);
        VK10.vkCmdWriteTimestamp(
                cmd,
                VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                queryPool,
                VulkanTimestampProfiler.startQueryIndex(0L, GpuPassId.FRAME_SPAN));

        VK10.vkCmdFillBuffer(cmd, dynBuf.buffer(), 0L, 256L, 0);
        transitionDummyResourcesForCompute(cmd, dummyAtlas.image(), dynBuf.buffer(), stack);

        runtime.allocatePool(
                ArenaPoolId.MATERIAL_TABLE,
                256L,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT);
        runtime.writePool(ArenaPoolId.MATERIAL_TABLE, 0L, ByteBuffer.allocate(32));
        runtime.writePool(ArenaPoolId.MATERIAL_TABLE, 0L, ByteBuffer.allocate(32));

        runtime.beginFrameSlots(0L);
        frameBytes.rewind();
        shadingBytes.rewind();
        skyBytes.rewind();
        FrameDispatchRequest.ExternalTextures dummyExt =
                new FrameDispatchRequest.ExternalTextures(
                        dummyAtlas.fullView(),
                        dummyAtlas.sampler(),
                        dummyAtlas.fullView(),
                        dummyAtlas.sampler(),
                        bindlessSet);
        VulkanFrameExecutor.PassTimestampSink ts0 =
                (pass, isStart) -> writePassTimestamp(cmd, queryPool, 0L, pass, isStart);
        VulkanFrameExecutor.recordFrame(
                FrameDispatchRequest.builder()
                        .cmd(cmd)
                        .pipelines(pipelineSet)
                        .runtime(runtime)
                        .mode(DebugViewMode.SHADED)
                        .activeSectionSlots(0)
                        .uniforms(frameBytes, shadingBytes, skyBytes)
                        .externalTextures(dummyExt)
                        .dynamicStream(
                                new FrameDispatchRequest.DynamicStreamInput(
                                        dynBuf.buffer(), 0, 0, false))
                        .outputTarget(
                                vr.toComputeOutputTarget(
                                        false, ComputeOutputTarget.ColorPrecision.LDR_RGBA8))
                        .strategies(strategies)
                        .timestampSink(ts0)
                        .build());

        VK10.vkCmdWriteTimestamp(
                cmd,
                VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                queryPool,
                VulkanTimestampProfiler.endQueryIndex(0L, GpuPassId.FRAME_SPAN));
        assertEquals(VK10.VK_SUCCESS, VK10.vkEndCommandBuffer(cmd));
        submitAndWait(queue, cmd, fence, stack);

        // Frame 1: steady-state World with Two-Phase Hi-Z active (exercises Phase-2 setupCountBuf
        // transfer under VVL) + Hand sub-frame
        VK10.vkResetCommandBuffer(cmd, 0);
        VK10.vkResetFences(device, fence);
        assertEquals(
                VK10.VK_SUCCESS,
                VK10.vkBeginCommandBuffer(
                        cmd,
                        VkCommandBufferBeginInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)));

        VK10.vkCmdResetQueryPool(
                cmd,
                queryPool,
                VulkanTimestampProfiler.baseQueryIndex(1L),
                VulkanTimestampProfiler.QUERIES_PER_FRAME);
        VK10.vkCmdWriteTimestamp(
                cmd,
                VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                queryPool,
                VulkanTimestampProfiler.startQueryIndex(1L, GpuPassId.FRAME_SPAN));

        runtime.beginFrameSlots(1L);
        frameBytes.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS, 1);
        frameBytes.rewind();
        shadingBytes.rewind();
        skyBytes.rewind();
        VulkanFrameExecutor.PassTimestampSink ts1 =
                (pass, isStart) -> writePassTimestamp(cmd, queryPool, 1L, pass, isStart);
        ComputeOutputTarget steadyTarget =
                vr.toComputeOutputTarget(true, ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        VulkanFrameExecutor.recordFrame(
                FrameDispatchRequest.builder()
                        .cmd(cmd)
                        .pipelines(pipelineSet)
                        .runtime(runtime)
                        .mode(DebugViewMode.SHADED)
                        .activeSectionSlots(0)
                        .uniforms(frameBytes, shadingBytes, skyBytes)
                        .externalTextures(dummyExt)
                        .dynamicStream(
                                new FrameDispatchRequest.DynamicStreamInput(
                                        dynBuf.buffer(), 0, 0, true))
                        .outputTarget(steadyTarget)
                        .strategies(strategies)
                        .timestampSink(ts1)
                        .build());

        assertNotEquals(
                vr.worldVisBuffer(1L).buffer(),
                vr.handVisBuffer(1L).buffer(),
                "Dual visBufferRing must assign disjoint Curr (World) and Prev (Hand) buffers");
        assertEquals(
                vr.worldVisBuffer(0L).buffer(),
                vr.handVisBuffer(1L).buffer(),
                "Dual visBufferRing must ping-pong Curr/Prev across frames");

        HandTileRoi tightHandRoi = new HandTileRoi(1, 1, 1, 1);
        frameBytes.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS, 0);
        frameBytes.rewind();
        shadingBytes.rewind();
        VulkanFrameExecutor.recordHandSubFrame(
                HandSubFrameRequest.builder()
                        .cmd(cmd)
                        .pipelines(pipelineSet)
                        .runtime(runtime)
                        .mode(DebugViewMode.SHADED)
                        .uniforms(frameBytes, shadingBytes)
                        .externalTextures(dummyExt)
                        .dynamicStream(dynBuf.buffer(), 0, 1)
                        .outputTarget(steadyTarget)
                        .strategies(strategies)
                        .handTileRoi(tightHandRoi)
                        .timestampSink(ts1)
                        .build());

        // Exercise ROI-scoped F8 hand_debug_blit (Prev-slot ghosting guard) under VVL
        frameBytes.putInt(
                FrameUniformsLayout.OFFSET_BIN_AND_DEBUG + 4,
                DebugViewMode.REVERSED_Z_DEPTH.shaderModeId());
        frameBytes.rewind();
        shadingBytes.rewind();
        VulkanFrameExecutor.recordHandSubFrame(
                HandSubFrameRequest.builder()
                        .cmd(cmd)
                        .pipelines(pipelineSet)
                        .runtime(runtime)
                        .mode(DebugViewMode.REVERSED_Z_DEPTH)
                        .uniforms(frameBytes, shadingBytes)
                        .externalTextures(dummyExt)
                        .dynamicStream(dynBuf.buffer(), 0, 1)
                        .outputTarget(steadyTarget)
                        .strategies(strategies)
                        .handTileRoi(tightHandRoi)
                        .build());
        frameBytes.putInt(
                FrameUniformsLayout.OFFSET_BIN_AND_DEBUG + 4, DebugViewMode.SHADED.shaderModeId());

        VK10.vkCmdWriteTimestamp(
                cmd,
                VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                queryPool,
                VulkanTimestampProfiler.endQueryIndex(1L, GpuPassId.FRAME_SPAN));
        assertEquals(VK10.VK_SUCCESS, VK10.vkEndCommandBuffer(cmd));
        submitAndWait(queue, cmd, fence, stack);

        // Frame 2: active VanillaSolidSeedInput (hasVanillaSolidSeed = true) exercising
        // SEED_VANILLA_SOLID under VVL
        VK10.vkResetCommandBuffer(cmd, 0);
        VK10.vkResetFences(device, fence);
        assertEquals(
                VK10.VK_SUCCESS,
                VK10.vkBeginCommandBuffer(
                        cmd,
                        VkCommandBufferBeginInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)));

        VK10.vkCmdResetQueryPool(
                cmd,
                queryPool,
                VulkanTimestampProfiler.baseQueryIndex(2L),
                VulkanTimestampProfiler.QUERIES_PER_FRAME);
        VK10.vkCmdWriteTimestamp(
                cmd,
                VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                queryPool,
                VulkanTimestampProfiler.startQueryIndex(2L, GpuPassId.FRAME_SPAN));

        runtime.beginFrameSlots(2L);
        frameBytes.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS, 0);
        frameBytes.rewind();
        shadingBytes.rewind();
        skyBytes.rewind();
        VulkanFrameExecutor.PassTimestampSink ts2 =
                (pass, isStart) -> writePassTimestamp(cmd, queryPool, 2L, pass, isStart);
        FrameDispatchRequest.VanillaSolidSeedInput activeSeed =
                new FrameDispatchRequest.VanillaSolidSeedInput(
                        dummyAtlas.fullView(), dummyAtlas.fullView(), dummyAtlas.sampler());
        VulkanFrameExecutor.recordFrame(
                FrameDispatchRequest.builder()
                        .cmd(cmd)
                        .pipelines(pipelineSet)
                        .runtime(runtime)
                        .mode(DebugViewMode.SHADED)
                        .activeSectionSlots(0)
                        .uniforms(frameBytes, shadingBytes, skyBytes)
                        .externalTextures(dummyExt)
                        .vanillaSolidSeed(activeSeed)
                        .dynamicStream(
                                new FrameDispatchRequest.DynamicStreamInput(
                                        dynBuf.buffer(), 0, 0, false))
                        .outputTarget(steadyTarget)
                        .strategies(strategies)
                        .timestampSink(ts2)
                        .build());

        VK10.vkCmdWriteTimestamp(
                cmd,
                VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                queryPool,
                VulkanTimestampProfiler.endQueryIndex(2L, GpuPassId.FRAME_SPAN));
        assertEquals(VK10.VK_SUCCESS, VK10.vkEndCommandBuffer(cmd));
        submitAndWait(queue, cmd, fence, stack);

        long[] f0Queries = new long[VulkanTimestampProfiler.QUERIES_PER_FRAME * 2];
        long[] f1Queries = new long[VulkanTimestampProfiler.QUERIES_PER_FRAME * 2];
        long[] f2Queries = new long[VulkanTimestampProfiler.QUERIES_PER_FRAME * 2];
        int res0 =
                VK10.vkGetQueryPoolResults(
                        device,
                        queryPool,
                        VulkanTimestampProfiler.baseQueryIndex(0L),
                        VulkanTimestampProfiler.QUERIES_PER_FRAME,
                        f0Queries,
                        Long.BYTES * 2L,
                        VulkanTimestampProfiler.READBACK_FLAGS);
        int res1 =
                VK10.vkGetQueryPoolResults(
                        device,
                        queryPool,
                        VulkanTimestampProfiler.baseQueryIndex(1L),
                        VulkanTimestampProfiler.QUERIES_PER_FRAME,
                        f1Queries,
                        Long.BYTES * 2L,
                        VulkanTimestampProfiler.READBACK_FLAGS);
        int res2 =
                VK10.vkGetQueryPoolResults(
                        device,
                        queryPool,
                        VulkanTimestampProfiler.baseQueryIndex(2L),
                        VulkanTimestampProfiler.QUERIES_PER_FRAME,
                        f2Queries,
                        Long.BYTES * 2L,
                        VulkanTimestampProfiler.READBACK_FLAGS);
        assertTrue(
                res0 == VK10.VK_SUCCESS || res0 == VK10.VK_NOT_READY,
                "Unexpected queryPool res0=" + res0);
        assertTrue(
                res1 == VK10.VK_SUCCESS || res1 == VK10.VK_NOT_READY,
                "Unexpected queryPool res1=" + res1);
        assertTrue(
                res2 == VK10.VK_SUCCESS || res2 == VK10.VK_NOT_READY,
                "Unexpected queryPool res2=" + res2);

        assertTimestampAvailable(f0Queries, GpuPassId.FRAME_SPAN, "frame 0");
        assertTimestampAvailable(f0Queries, GpuPassId.CLEAR, "frame 0");
        assertTimestampAvailable(f1Queries, GpuPassId.FRAME_SPAN, "frame 1");
        assertTimestampAvailable(f1Queries, GpuPassId.QUAD_SETUP_GENERAL, "frame 1");
        assertTimestampAvailable(f1Queries, GpuPassId.RASTER_MICRO_CUTOUT, "frame 1");
        assertTimestampAvailable(f1Queries, GpuPassId.PHASE2, "frame 1");
        assertTimestampAvailable(f1Queries, GpuPassId.HAND_SUBFRAME, "frame 1");
        assertTimestampAvailable(f2Queries, GpuPassId.FRAME_SPAN, "frame 2");
        assertTimestampAvailable(f2Queries, GpuPassId.SEED_VANILLA_SOLID, "frame 2");

        // Frame 3: SHADED fallback frame with zero atlas/lightmap views (binding
        // fallbackSampledImage in GENERAL
        // layout on Set 0 while keeping Set 2 bindless bound for bindless BLIT_VOXEL/ENV_SKY_CLOUDS
        // passes)
        VK10.vkResetCommandBuffer(cmd, 0);
        VK10.vkResetFences(device, fence);
        assertEquals(
                VK10.VK_SUCCESS,
                VK10.vkBeginCommandBuffer(
                        cmd,
                        VkCommandBufferBeginInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)));

        VK10.vkCmdResetQueryPool(
                cmd,
                queryPool,
                VulkanTimestampProfiler.baseQueryIndex(3L),
                VulkanTimestampProfiler.QUERIES_PER_FRAME);
        VK10.vkCmdWriteTimestamp(
                cmd,
                VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                queryPool,
                VulkanTimestampProfiler.startQueryIndex(3L, GpuPassId.FRAME_SPAN));

        runtime.beginFrameSlots(3L);
        frameBytes.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS, 0);
        frameBytes.rewind();
        shadingBytes.rewind();
        skyBytes.rewind();
        VulkanFrameExecutor.PassTimestampSink ts3 =
                (pass, isStart) -> writePassTimestamp(cmd, queryPool, 3L, pass, isStart);
        FrameDispatchRequest.ExternalTextures fallbackAtlasAndLightmap =
                new FrameDispatchRequest.ExternalTextures(0L, 0L, 0L, 0L, bindlessSet);
        VulkanFrameExecutor.recordFrame(
                FrameDispatchRequest.builder()
                        .cmd(cmd)
                        .pipelines(pipelineSet)
                        .runtime(runtime)
                        .mode(DebugViewMode.SHADED)
                        .activeSectionSlots(0)
                        .uniforms(frameBytes, shadingBytes, skyBytes)
                        .externalTextures(fallbackAtlasAndLightmap)
                        .dynamicStream(
                                new FrameDispatchRequest.DynamicStreamInput(
                                        dynBuf.buffer(), 0, 0, false))
                        .outputTarget(steadyTarget)
                        .strategies(strategies)
                        .timestampSink(ts3)
                        .build());

        VK10.vkCmdWriteTimestamp(
                cmd,
                VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                queryPool,
                VulkanTimestampProfiler.endQueryIndex(3L, GpuPassId.FRAME_SPAN));
        assertEquals(VK10.VK_SUCCESS, VK10.vkEndCommandBuffer(cmd));
        submitAndWait(queue, cmd, fence, stack);

        long[] f3Queries = new long[VulkanTimestampProfiler.QUERIES_PER_FRAME * 2];
        int res3 =
                VK10.vkGetQueryPoolResults(
                        device,
                        queryPool,
                        VulkanTimestampProfiler.baseQueryIndex(3L),
                        VulkanTimestampProfiler.QUERIES_PER_FRAME,
                        f3Queries,
                        Long.BYTES * 2L,
                        VulkanTimestampProfiler.READBACK_FLAGS);
        assertTrue(
                res3 == VK10.VK_SUCCESS || res3 == VK10.VK_NOT_READY,
                "Unexpected queryPool res3=" + res3);
        assertTimestampAvailable(f3Queries, GpuPassId.FRAME_SPAN, "frame 3");
        assertTimestampAvailable(f3Queries, GpuPassId.BLIT_VOXEL, "frame 3");

        return "PASS (4x 16x16 World+Phase2+Hand+VanillaSolidSeed+FallbackTex submits, Sync2 + timestamp readback verified)";
    }

    /**
     * Submits 3 consecutive frames ({@code cmd[0..2]}) back-to-back without inter-frame host fences
     * driving the real {@code ProductionRenderGraphBuilder} World + Hand + {@code TierA=1} + {@code
     * ClipmapVolume3D} + {@code activeSectionSlots=1} + {@code world_pre_transfer} pipeline,
     * followed by a 3-frame skipped-Hand World-only unfenced burst so Vulkan SyncVal validates all
     * cross-frame WAR/WAW edges ({@code World->Transfer}, {@code Hand(N)->World(N+1)}, {@code
     * World(N-1)->Hand(N)}, and {@code World(N-1)->World(N+1)}).
     */
    private static String runUnfencedThreeFrameSyncValBurst(
            VkDevice device,
            VkQueue queue,
            long commandPool,
            long fence,
            VmaVulkanRuntime runtime,
            ViewportResourceSet vr,
            BackendProfile activeProfile,
            VulkanComputePipelineSet tierAPipelines,
            VulkanBindlessDescriptorSet bindless,
            VmaVulkanRuntime.GpuImage dummyAtlas,
            VmaVulkanRuntime.GpuBuffer dynBuf,
            MemoryStack stack) {
        PointerBuffer pCmds = stack.mallocPointer(3);
        assertEquals(
                VK10.VK_SUCCESS,
                VK10.vkAllocateCommandBuffers(
                        device,
                        VkCommandBufferAllocateInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                                .commandPool(commandPool)
                                .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                                .commandBufferCount(3),
                        pCmds));
        VkCommandBuffer[] cmds = {
            new VkCommandBuffer(pCmds.get(0), device),
            new VkCommandBuffer(pCmds.get(1), device),
            new VkCommandBuffer(pCmds.get(2), device)
        };

        int poolUsage =
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        for (ArenaPoolId pool : ArenaPoolId.values()) {
            long minBytes =
                    switch (pool) {
                        case LIGHT_GRID -> SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION;
                        case BIOME_PALETTE -> SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION;
                        case SECTION_META -> SectionMetaLayout.BYTE_SIZE * 4L;
                        default -> 1024L;
                    };
            runtime.allocatePool(pool, minBytes, poolUsage);
        }
        ByteBuffer secMetaBytes =
                ByteBuffer.allocate(SectionMetaLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        int flags = SectionMetaLayout.packLodAndFlags(0, true, false, false, true);
        SectionMetaLayout.SectionMeta sec0 =
                new SectionMetaLayout.SectionMeta(
                        0,
                        0,
                        0,
                        0,
                        1,
                        0,
                        0,
                        0,
                        flags,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        SectionMetaLayout.packUniformLightAndBiomeSlot(15, 15, 0));
        SectionMetaLayout.writeTo(sec0, secMetaBytes, 0);
        runtime.writePool(ArenaPoolId.SECTION_META, 0L, secMetaBytes);

        ByteBuffer quadBytes = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        quadBytes.putInt(0, 0x00000101).putInt(4, 0x00000000);
        ByteBuffer matBytes = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer secOrderBytes =
                ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 0);
        VmaVulkanRuntime.GpuImage3D dummyVol = runtime.clipmapVolume3D();
        assertEquals(1, dummyVol.width());
        assertEquals(1, dummyVol.height());
        assertEquals(1, dummyVol.depth());
        assertNotEquals(dummyVol.linearSampler(), dummyVol.maxSampler());

        ByteBuffer frameBytes = createTestFrameUniforms(vr.sizing());
        ByteBuffer shadingBytes = createTestShadingUniforms();
        ByteBuffer skyBytes = createTestSkyUniforms();
        BackendStrategyBundle strategies = BackendStrategyBundle.assemble(activeProfile);
        ComputeOutputTarget steadyTarget =
                vr.toComputeOutputTarget(true, ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        HandTileRoi tightHandRoi = new HandTileRoi(1, 1, 1, 1);

        // Burst A: 3 unfenced World + Hand frames (tests World->Transfer, Hand(N)->World(N+1),
        // World(N-1)->Hand(N))
        submitThreeUnfencedFrames(
                device,
                queue,
                cmds,
                fence,
                10L,
                true,
                runtime,
                tierAPipelines,
                bindless,
                dummyAtlas,
                dynBuf,
                frameBytes,
                shadingBytes,
                skyBytes,
                strategies,
                steadyTarget,
                tightHandRoi,
                quadBytes,
                matBytes,
                secOrderBytes,
                stack);

        // Burst B: 3 unfenced World-only frames (tests skipped-Hand World(N-1)->World(N+1)
        // visBufferRing reuse)
        submitThreeUnfencedFrames(
                device,
                queue,
                cmds,
                fence,
                13L,
                false,
                runtime,
                tierAPipelines,
                bindless,
                dummyAtlas,
                dynBuf,
                frameBytes,
                shadingBytes,
                skyBytes,
                strategies,
                steadyTarget,
                tightHandRoi,
                quadBytes,
                matBytes,
                secOrderBytes,
                stack);

        return "SyncVal 2x3f unfenced (World+Hand & World-only, TierA=1, 1x1x1 ClipmapDummy, activeSectionSlots=1)";
    }

    private static void submitThreeUnfencedFrames(
            VkDevice device,
            VkQueue queue,
            VkCommandBuffer[] cmds,
            long fence,
            long startFrameIndex,
            boolean includeHand,
            VmaVulkanRuntime runtime,
            VulkanComputePipelineSet pipelines,
            VulkanBindlessDescriptorSet bindless,
            VmaVulkanRuntime.GpuImage dummyAtlas,
            VmaVulkanRuntime.GpuBuffer dynBuf,
            ByteBuffer frameBytes,
            ByteBuffer shadingBytes,
            ByteBuffer skyBytes,
            BackendStrategyBundle strategies,
            ComputeOutputTarget steadyTarget,
            HandTileRoi handRoi,
            ByteBuffer quadBytes,
            ByteBuffer matBytes,
            ByteBuffer secOrderBytes,
            MemoryStack stack) {
        VK10.vkResetFences(device, fence);
        for (int i = 0; i < 3; i++) {
            long fi = startFrameIndex + i;
            VkCommandBuffer cb = cmds[i];
            runtime.writePool(ArenaPoolId.QUAD_DATA, 0L, quadBytes.duplicate().rewind());
            runtime.writePool(ArenaPoolId.MATERIAL_TABLE, 0L, matBytes.duplicate().rewind());

            VK10.vkResetCommandBuffer(cb, 0);
            assertEquals(
                    VK10.VK_SUCCESS,
                    VK10.vkBeginCommandBuffer(
                            cb,
                            VkCommandBufferBeginInfo.calloc(stack)
                                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                                    .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)));
            runtime.beginFrameSlots(fi);
            long set2 = bindless.syncForFrame(fi);
            FrameDispatchRequest.ExternalTextures ext =
                    new FrameDispatchRequest.ExternalTextures(
                            dummyAtlas.fullView(),
                            dummyAtlas.sampler(),
                            dummyAtlas.fullView(),
                            dummyAtlas.sampler(),
                            set2);
            frameBytes.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS, i == 1 ? 1 : 0);
            frameBytes.rewind();
            shadingBytes.rewind();
            skyBytes.rewind();
            VulkanFrameExecutor.recordFrame(
                    FrameDispatchRequest.builder()
                            .cmd(cb)
                            .pipelines(pipelines)
                            .runtime(runtime)
                            .mode(DebugViewMode.SHADED)
                            .activeSectionSlots(1)
                            .uniforms(frameBytes, shadingBytes, skyBytes)
                            .externalTextures(ext)
                            .dynamicStream(
                                    new FrameDispatchRequest.DynamicStreamInput(
                                            dynBuf.buffer(), 0, 0, false))
                            .outputTarget(steadyTarget)
                            .strategies(strategies)
                            .preBarrierTransfers(() -> {
                                runtime.writeBufferOrUpdate(
                                        cb,
                                        runtime.activeSectionOrder(),
                                        0L,
                                        secOrderBytes.duplicate().rewind());
                            })
                            .build());
            if (includeHand) {
                frameBytes.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS, 0);
                frameBytes.rewind();
                shadingBytes.rewind();
                VulkanFrameExecutor.recordHandSubFrame(
                        HandSubFrameRequest.builder()
                                .cmd(cb)
                                .pipelines(pipelines)
                                .runtime(runtime)
                                .mode(DebugViewMode.SHADED)
                                .uniforms(frameBytes, shadingBytes)
                                .externalTextures(ext)
                                .dynamicStream(dynBuf.buffer(), 0, 1)
                                .outputTarget(steadyTarget)
                                .strategies(strategies)
                                .handTileRoi(handRoi)
                                .build());
            }
            assertEquals(VK10.VK_SUCCESS, VK10.vkEndCommandBuffer(cb));
            VkSubmitInfo submit =
                    VkSubmitInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                            .pCommandBuffers(stack.pointers(cb));
            long submitFence = (i == 2) ? fence : VK10.VK_NULL_HANDLE;
            assertEquals(
                    VK10.VK_SUCCESS,
                    VK10.vkQueueSubmit(queue, submit, submitFence),
                    "Unfenced vkQueueSubmit failed on frame " + fi);
        }
        assertEquals(VK10.VK_SUCCESS, VK10.vkWaitForFences(device, fence, true, 10_000_000_000L));
    }

    private static void transitionDummyResourcesForCompute(
            VkCommandBuffer cmd, long dummyImage, long dynBuf, MemoryStack stack) {
        VkBufferMemoryBarrier2.Buffer bufBarrier =
                VkBufferMemoryBarrier2.calloc(1, stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2)
                        .srcStageMask(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                        .srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                        .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                        .dstAccessMask(VK13.VK_ACCESS_2_SHADER_READ_BIT)
                        .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .buffer(dynBuf)
                        .offset(0L)
                        .size(256L);
        VkImageMemoryBarrier2.Buffer imgBarrier =
                VkImageMemoryBarrier2.calloc(1, stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                        .srcStageMask(VK13.VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT)
                        .srcAccessMask(0L)
                        .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                        .dstAccessMask(VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT)
                        .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                        .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                        .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .image(dummyImage);
        imgBarrier
                .get(0)
                .subresourceRange()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1);
        VkDependencyInfo dep =
                VkDependencyInfo.calloc(stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                        .pBufferMemoryBarriers(bufBarrier)
                        .pImageMemoryBarriers(imgBarrier);
        VulkanSync2.cmdPipelineBarrier2(cmd, dep);
    }

    private static void writePassTimestamp(
            VkCommandBuffer cmd, long queryPool, long frameIndex, GpuPassId pass, boolean isStart) {
        if (pass == null || !pass.hasHardwareQueries()) {
            return;
        }
        int stage =
                isStart
                        ? VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT
                        : VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT;
        int idx =
                isStart
                        ? VulkanTimestampProfiler.startQueryIndex(frameIndex, pass)
                        : VulkanTimestampProfiler.endQueryIndex(frameIndex, pass);
        VK10.vkCmdWriteTimestamp(cmd, stage, queryPool, idx);
    }

    private static void submitAndWait(
            VkQueue queue, VkCommandBuffer cmd, long fence, MemoryStack stack) {
        PointerBuffer pCmd = stack.pointers(cmd);
        VkSubmitInfo submit =
                VkSubmitInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                        .pCommandBuffers(pCmd);
        assertEquals(
                VK10.VK_SUCCESS, VK10.vkQueueSubmit(queue, submit, fence), "vkQueueSubmit failed");
        assertEquals(
                VK10.VK_SUCCESS,
                VK10.vkWaitForFences(deviceFromQueue(queue), fence, true, 10_000_000_000L));
    }

    private static VkDevice deviceFromQueue(VkQueue queue) {
        return queue.getDevice();
    }

    private static void assertTimestampAvailable(long[] results, GpuPassId pass, String label) {
        assertTrue(
                results[VulkanTimestampProfiler.startQueryOffset(pass) * 2 + 1] != 0L,
                "Missing start timestamp availability for " + pass + " on " + label);
        assertTrue(
                results[VulkanTimestampProfiler.endQueryOffset(pass) * 2 + 1] != 0L,
                "Missing end timestamp availability for " + pass + " on " + label);
    }

    private static ByteBuffer createTestFrameUniforms(ViewportSizing sizing) {
        float[] mat = {1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f};
        float[] planes = new float[24];
        for (int i = 0; i < 6; i++) {
            planes[i * 4 + 2] = 1.0f;
            planes[i * 4 + 3] = 100.0f;
        }
        FrameUniformsLayout.FrameUniforms u =
                FrameUniformsLayout.FrameUniforms.builder()
                        .camRelViewProj(mat)
                        .frustumPlanes(planes)
                        .cameraSection(0, 0, 0, 0)
                        .cameraFrac(0f, 0f, 0f, 64f)
                        .viewport(
                                sizing.width(),
                                sizing.height(),
                                sizing.numTilesX(),
                                sizing.numTilesY())
                        .binningAndDebug(4096, DebugViewMode.SHADED.shaderModeId(), 0, 4096)
                        .timingAndClip(0.5f, 0.05f, FrameUniformsLayout.DEFAULT_BOB_MARGIN, 4096f)
                        .hiZ(0, sizing.hiZMipCount(), sizing.width(), sizing.height())
                        .microThresholds(16, 8)
                        .build();
        ByteBuffer buf =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        FrameUniformsLayout.writeTo(u, buf, 0);
        return buf;
    }

    private static ByteBuffer createTestShadingUniforms() {
        ByteBuffer buf =
                ByteBuffer.allocate(ShadingUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ShadingUniformsLayout.writeTo(ShadingUniformsLayout.vanillaOverworldDefaults(), buf, 0);
        return buf;
    }

    private static ByteBuffer createTestSkyUniforms() {
        ByteBuffer buf =
                ByteBuffer.allocate(SkyAndCloudUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        buf.putFloat(SkyAndCloudUniformsLayout.OFFSET_INV_CAM_REL_VIEW_PROJ, 1.0f);
        buf.putFloat(
                SkyAndCloudUniformsLayout.OFFSET_INV_CAM_REL_VIEW_PROJ + 5 * Float.BYTES, 1.0f);
        buf.putFloat(
                SkyAndCloudUniformsLayout.OFFSET_INV_CAM_REL_VIEW_PROJ + 10 * Float.BYTES, 1.0f);
        buf.putFloat(
                SkyAndCloudUniformsLayout.OFFSET_INV_CAM_REL_VIEW_PROJ + 15 * Float.BYTES, 1.0f);
        buf.putInt(
                SkyAndCloudUniformsLayout.OFFSET_SKY_COLOR_AND_MODE + 12,
                SkyAndCloudUniformsLayout.SKY_MODE_NONE);
        buf.putInt(
                SkyAndCloudUniformsLayout.OFFSET_TEX_SLOTS, SkyAndCloudUniformsLayout.NO_TEX_SLOT);
        buf.putInt(
                SkyAndCloudUniformsLayout.OFFSET_TEX_SLOTS + 4,
                SkyAndCloudUniformsLayout.NO_TEX_SLOT);
        buf.putInt(
                SkyAndCloudUniformsLayout.OFFSET_TEX_SLOTS + 8,
                SkyAndCloudUniformsLayout.NO_TEX_SLOT);
        buf.putInt(
                SkyAndCloudUniformsLayout.OFFSET_TEX_SLOTS + 12,
                SkyAndCloudUniformsLayout.NO_TEX_SLOT);
        return buf;
    }

    private static Map<ComputePassId, byte[]> compileAllComputePasses(
            ShaderCompilerBackend compiler, ComputePipelineCompilePlan plan) {
        Map<ComputePassId, byte[]> spirvByPass = new EnumMap<>(ComputePassId.class);
        VirtualShaderOverlay overlay = plan.backendOverlay();
        for (ComputePassId pass : ComputePassId.values()) {
            String mod =
                    pass.shaderPath().endsWith(".slang")
                            ? pass.shaderPath()
                                    .substring(0, pass.shaderPath().length() - ".slang".length())
                            : pass.shaderPath();
            byte[] spirv =
                    compiler.compile(
                                    CompileRequest.classpath(
                                            mod,
                                            pass.entryPoint(),
                                            ShaderStage.COMPUTE,
                                            ShaderCompileOptions.spirv15(
                                                    plan.macrosForPass(pass), overlay)))
                            .bytecode();
            spirvByPass.put(pass, spirv);
        }
        return spirvByPass;
    }

    private static List<IsaRow> verifyTierAIsaSet(
            VkDevice device,
            Map<ComputePassId, byte[]> spirvByPass,
            long bindlessLayout,
            SelectedGpu gpu,
            GpuOccupancyModel.ArchProfile archProfile,
            ComputePipelineCompilePlan tierAPlan,
            List<PipelineExecutableReport> isaReports) {
        assertTrue(
                tierAPlan.specializationConstants().enableTierATextures(),
                "Tier-A verification plan must enable kEnableTierATextures=1");
        isaReports.clear();
        try (VulkanComputePipelineSet tierASet =
                new VulkanComputePipelineSet(
                        device,
                        spirvByPass,
                        bindlessLayout,
                        gpu.subgroupSizeControl,
                        gpu.minSubgroupSize,
                        gpu.maxSubgroupSize,
                        null,
                        null,
                        tierAPlan.specializationConstants())) {
            for (ComputePassId pass : ComputePassId.values()) {
                VulkanComputePipelineSet.PassPipeline pp = tierASet.get(pass);
                assertNotEquals(0L, pp.pipeline(), "Tier-A null VkPipeline for " + pass);
                assertNotEquals(
                        0L, pp.pipelineLayout(), "Tier-A null VkPipelineLayout for " + pass);
            }
        }
        assertFalse(isaReports.isEmpty(), "Tier-A (kEnableTierATextures=1) expected ISA reports");

        List<IsaRow> rows = new ArrayList<>(isaReports.size());
        Set<String> seenPasses = new HashSet<>();
        List<String> violations = new ArrayList<>();
        StringBuilder summary = new StringBuilder();
        int hotPassVgprCap =
                archProfile == GpuOccupancyModel.ArchProfile.PASCAL_SM61
                        ? PASCAL_HOT_PASS_VGPR_HARD_CAP
                        : NON_PASCAL_HOT_PASS_VGPR_HARD_CAP;
        for (PipelineExecutableReport report : isaReports) {
            DriverIsaMetrics m = DriverIsaMetrics.fromReport(report);
            GpuOccupancyModel.OccupancyResult occ = m.computeOccupancy(archProfile);
            seenPasses.add(m.passName());
            summary.append(
                    String.format(
                            Locale.ROOT,
                            "  %-24s vgpr=%2d lmem=%3dB spill=%dB spillInstr=%d lds=%5dB occ=%s%n",
                            m.passName(),
                            m.vgprs(),
                            m.localMemoryBytes(),
                            m.explicitSpillBytes(),
                            m.spillInstructionCount(),
                            m.sharedMemoryBytes(),
                            occ.formatCompact()));
            if (m.hasSpillOrScratchViolation(archProfile)) {
                violations.add(
                        m.passName()
                                + ": spill/scratch violation (lmem="
                                + m.localMemoryBytes()
                                + " B, spill="
                                + m.explicitSpillBytes()
                                + " B, spillInstr="
                                + m.spillInstructionCount()
                                + ")");
            }
            if (m.localMemoryBytes() != 0L) {
                violations.add(
                        m.passName()
                                + ": Local Memory="
                                + m.localMemoryBytes()
                                + " B (expected 0 B)");
            }
            if (m.explicitSpillBytes() != 0L || m.spillInstructionCount() != 0) {
                violations.add(
                        m.passName()
                                + ": explicit spill="
                                + m.explicitSpillBytes()
                                + " B, spillInstr="
                                + m.spillInstructionCount());
            }
            if (m.hasSgprHardViolation(archProfile)) {
                violations.add(
                        m.passName() + ": SGPR hard cap violation (sgprs=" + m.sgprs() + ")");
            }
            if (TIER_A_HOT_PASSES.contains(m.passName()) && m.vgprs() > hotPassVgprCap) {
                violations.add(
                        m.passName()
                                + ": live VGPRs="
                                + m.vgprs()
                                + " > "
                                + hotPassVgprCap
                                + " ("
                                + archProfile.id()
                                + ")");
            }
            if (TIER_A_HOT_PASSES.contains(m.passName())
                    && archProfile == GpuOccupancyModel.ArchProfile.PASCAL_SM61
                    && occ.occupancyPct() < PASCAL_HOT_PASS_MIN_OCCUPANCY_PCT) {
                violations.add(
                        m.passName()
                                + ": live occupancy="
                                + occ.formatCompact()
                                + " < "
                                + PASCAL_HOT_PASS_MIN_OCCUPANCY_PCT
                                + "% ("
                                + archProfile.id()
                                + ")");
            }
            rows.add(new IsaRow(m, occ));
        }
        for (String hotPass : TIER_A_HOT_PASSES) {
            if (!seenPasses.contains(hotPass)) {
                violations.add(hotPass + ": missing from Tier-A ISA reports");
            }
        }
        assertTrue(
                violations.isEmpty(),
                "Tier-A (kEnableTierATextures=1) ISA gate violations:\n  - "
                        + String.join("\n  - ", violations)
                        + "\nFull Tier-A ISA summary:\n"
                        + summary);
        return rows;
    }

    private static void verifyDiagIsaSet(
            VkDevice device,
            Map<ComputePassId, byte[]> spirvByPass,
            long bindlessLayout,
            SelectedGpu gpu,
            GpuOccupancyModel.ArchProfile archProfile,
            ComputePipelineCompilePlan diagPlan,
            List<PipelineExecutableReport> isaReports,
            String label) {
        isaReports.clear();
        try (VulkanComputePipelineSet diagCheckSet =
                new VulkanComputePipelineSet(
                        device,
                        spirvByPass,
                        bindlessLayout,
                        gpu.subgroupSizeControl,
                        gpu.minSubgroupSize,
                        gpu.maxSubgroupSize,
                        null,
                        null,
                        diagPlan.specializationConstants())) {
            for (ComputePassId pass : ComputePassId.values()) {
                assertNotEquals(
                        0L,
                        diagCheckSet.get(pass).pipeline(),
                        label + " null VkPipeline for " + pass);
            }
        }
        assertFalse(isaReports.isEmpty(), label + " expected ISA reports");
        for (PipelineExecutableReport report : isaReports) {
            DriverIsaMetrics m = DriverIsaMetrics.fromReport(report);
            assertFalse(
                    m.hasSpillOrScratchViolation(archProfile),
                    label
                            + " driver spill/scratch violation for "
                            + m.passName()
                            + ": lmem="
                            + m.localMemoryBytes()
                            + " B, spill="
                            + m.explicitSpillBytes()
                            + " B, spillInstr="
                            + m.spillInstructionCount()
                            + ", baseline="
                            + DriverIsaMetrics.maxAllowedLocalScratchBytes(
                                    m.passName(), archProfile)
                            + " B");
            assertFalse(
                    m.hasSgprHardViolation(archProfile),
                    label
                            + " driver SGPR hard cap violation for "
                            + m.passName()
                            + ": sgprs="
                            + m.sgprs());
        }
    }

    private static void writeSmokeReport(
            SelectedGpu gpu,
            VulkanPhysicalDeviceInfo vkInfo,
            HardwareSnapshot hwSnapshot,
            GpuOccupancyModel.ArchProfile archProfile,
            ComputePipelineCompilePlan compilePlan,
            ComputePipelineCompilePlan tierAPlan,
            boolean hasVvl,
            boolean hasSyncVal,
            List<String> vvlErrors,
            String submitStatus,
            List<IsaRow> rows,
            List<IsaRow> tierARows,
            VmaTotalStatistics vmaStats)
            throws Exception {
        PipelineCompileConfig compileConfig = compilePlan.toApiConfig();
        PipelineCompileConfig tierAConfig = tierAPlan.toApiConfig();
        StringBuilder md = new StringBuilder();
        md.append("# Headless Vulkan GPU Smoke Report\n\n");
        md.append("- **GPU**: `")
                .append(vkInfo.deviceName())
                .append("` (Arch: `")
                .append(archProfile.id())
                .append("`, BackendProfile: `")
                .append(compileConfig.backendProfile())
                .append("`)\n");
        md.append("- **Effective Compile Config**: `BackendProfile=")
                .append(compileConfig.backendProfile())
                .append("`, `samplerFilterMinmax=")
                .append(hwSnapshot.samplerFilterMinmax())
                .append("`, `compileMacros=")
                .append(new TreeMap<>(compileConfig.compileMacros()))
                .append("`, `specConstants=")
                .append(new TreeMap<>(compileConfig.specConstants()))
                .append("`\n");
        md.append("- **Tier-A Production Compile Config**: `specConstants=")
                .append(new TreeMap<>(tierAConfig.specConstants()))
                .append("`\n");
        md.append("- **Vulkan API**: Instance `1.2` baseline (Device driver `")
                .append(VK10.VK_API_VERSION_MAJOR(gpu.apiVersion))
                .append('.')
                .append(VK10.VK_API_VERSION_MINOR(gpu.apiVersion))
                .append('.')
                .append(VK10.VK_API_VERSION_PATCH(gpu.apiVersion))
                .append("`, Sync2: `")
                .append(gpu.sync2Ext ? "VK_KHR_synchronization2" : "unavailable")
                .append("`)\n");
        md.append("- **VVL (`VK_LAYER_KHRONOS_validation`)**: ")
                .append(
                        hasVvl
                                ? "ACTIVE (errors="
                                        + vvlErrors.size()
                                        + ", syncVal="
                                        + hasSyncVal
                                        + ")"
                                : "NOT INSTALLED")
                .append('\n');
        md.append("- **CommandBuffer Virtual Frame**: ").append(submitStatus).append('\n');
        md.append("- **SubgroupSizeControl**: ")
                .append(gpu.subgroupSizeControl)
                .append(" (min=")
                .append(gpu.minSubgroupSize)
                .append(", max=")
                .append(gpu.maxSubgroupSize)
                .append(")\n");
        md.append("- **VMA Residual Allocations**: count=")
                .append(vmaStats.total().statistics().allocationCount())
                .append(", bytes=")
                .append(vmaStats.total().statistics().allocationBytes())
                .append("\n\n");
        md.append(
                "## Live Driver Pipeline ISA Stats (`VK_KHR_pipeline_executable_properties`)\n\n");
        appendIsaTable(md, archProfile, rows);
        md.append(
                "\n## Live Driver Pipeline ISA Stats — Production Tier-A (`kEnableTierATextures=1`)\n\n");
        appendIsaTable(md, archProfile, tierARows);
        Path out = Path.of("build/reports/gpu-smoke-report.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, md.toString(), StandardCharsets.UTF_8);
    }

    private static void appendIsaTable(
            StringBuilder md, GpuOccupancyModel.ArchProfile archProfile, List<IsaRow> rows) {
        md.append(
                "| Pass | WG | Subg | VGPR/Regs | SGPR | LDS (B) | LocalMem/Spill (B) | Stack (B) | Occ % (Blk/SM, Limiter) | Notes |\n");
        md.append("| :--- | ---: | :---: | ---: | ---: | ---: | ---: | ---: | :--- | :--- |\n");
        for (IsaRow r : rows) {
            DriverIsaMetrics m = r.metrics;
            long scratchTotal = m.localMemoryBytes() + m.explicitSpillBytes();
            String lmem = m.localMemoryBytes() + " / " + m.explicitSpillBytes();
            String note =
                    scratchTotal > 0L
                            ? String.format(
                                    Locale.ROOT,
                                    "scratch within %d B baseline%s",
                                    DriverIsaMetrics.maxAllowedLocalScratchBytes(
                                            m.passName(), archProfile),
                                    m.localMemoryFlaggedHigh32() ? " (NV hi32)" : "")
                            : (m.hasSgprSoftWarning(archProfile)
                                    ? "SGPR > " + archProfile.sgprSoftTarget()
                                    : "OK");
            if (archProfile == GpuOccupancyModel.ArchProfile.PASCAL_SM61
                    && (TIER_A_HOT_PASSES.contains(m.passName())
                            || "QUAD_SETUP".equals(m.passName()))) {
                String vgprObs =
                        m.vgprs() > PASCAL_HOT_PASS_VGPR_OBSERVATIONAL_TARGET
                                ? "obs: VGPR "
                                        + m.vgprs()
                                        + " > "
                                        + PASCAL_HOT_PASS_VGPR_OBSERVATIONAL_TARGET
                                        + " soft (<= "
                                        + PASCAL_HOT_PASS_VGPR_HARD_CAP
                                        + " cap)"
                                : "obs: VGPR <= "
                                        + PASCAL_HOT_PASS_VGPR_OBSERVATIONAL_TARGET
                                        + " soft";
                note = "OK".equals(note) ? vgprObs : note + "; " + vgprObs;
            }
            md.append("| `")
                    .append(m.passName())
                    .append("` | ")
                    .append(m.workgroupThreads())
                    .append(" | ")
                    .append(m.subgroupSize())
                    .append(" | ")
                    .append(m.vgprs())
                    .append(" | ")
                    .append(m.sgprs() > 0 ? m.sgprs() : "-")
                    .append(" | ")
                    .append(m.sharedMemoryBytes())
                    .append(" | ")
                    .append(lmem)
                    .append(" | ")
                    .append(m.stackSizeBytes())
                    .append(" | ")
                    .append(r.occupancy.formatCompact())
                    .append(" | ")
                    .append(note)
                    .append(" |\n");
        }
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
            QueueChoice qChoice = findComputeQueueFamily(pd, stack);
            if (qChoice.familyIndex < 0) {
                continue;
            }
            Set<String> exts = enumerateDeviceExtensions(pd, stack);
            if (!exts.contains(KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME)) {
                continue;
            }

            boolean hasSync2Ext =
                    exts.contains(KHRSynchronization2.VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME);
            boolean hasSubgroupExt =
                    exts.contains(
                            EXTSubgroupSizeControl.VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME);
            boolean hasIsaExt =
                    exts.contains(
                            KHRPipelineExecutableProperties
                                    .VK_KHR_PIPELINE_EXECUTABLE_PROPERTIES_EXTENSION_NAME);
            boolean hasDotProductExt =
                    exts.contains(
                            KHRShaderIntegerDotProduct
                                    .VK_KHR_SHADER_INTEGER_DOT_PRODUCT_EXTENSION_NAME);

            VkPhysicalDeviceFeatures2 f2 =
                    VkPhysicalDeviceFeatures2.calloc(stack)
                            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2);
            VkPhysicalDeviceVulkan12Features vk12F =
                    VkPhysicalDeviceVulkan12Features.calloc(stack)
                            .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES);
            long pNext = vk12F.address();

            VkPhysicalDeviceShaderIntegerDotProductFeatures dotF = null;
            if (hasDotProductExt) {
                dotF =
                        VkPhysicalDeviceShaderIntegerDotProductFeatures.calloc(stack)
                                .sType$Default()
                                .pNext(pNext);
                pNext = dotF.address();
            }

            VkPhysicalDeviceSynchronization2FeaturesKHR sync2F = null;
            if (hasSync2Ext) {
                sync2F =
                        VkPhysicalDeviceSynchronization2FeaturesKHR.calloc(stack)
                                .sType(
                                        KHRSynchronization2
                                                .VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES_KHR)
                                .pNext(pNext);
                pNext = sync2F.address();
            }
            VkPhysicalDeviceSubgroupSizeControlFeatures sgF = null;
            if (hasSubgroupExt) {
                sgF =
                        VkPhysicalDeviceSubgroupSizeControlFeatures.calloc(stack)
                                .sType(
                                        EXTSubgroupSizeControl
                                                .VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_SIZE_CONTROL_FEATURES_EXT)
                                .pNext(pNext);
                pNext = sgF.address();
            }
            VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR isaF = null;
            if (hasIsaExt) {
                isaF =
                        VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR.calloc(stack)
                                .sType(
                                        KHRPipelineExecutableProperties
                                                .VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PIPELINE_EXECUTABLE_PROPERTIES_FEATURES_KHR)
                                .pNext(pNext);
                pNext = isaF.address();
            }
            f2.pNext(pNext);
            VK11.vkGetPhysicalDeviceFeatures2(pd, f2);

            boolean coreOk =
                    f2.features().shaderInt64()
                            && f2.features().shaderStorageImageReadWithoutFormat()
                            && f2.features().shaderStorageImageWriteWithoutFormat()
                            && vk12F.shaderBufferInt64Atomics()
                            && vk12F.descriptorBindingPartiallyBound()
                            && vk12F.descriptorBindingSampledImageUpdateAfterBind()
                            && vk12F.runtimeDescriptorArray()
                            && vk12F.shaderSampledImageArrayNonUniformIndexing();
            boolean sync2ExtOk = hasSync2Ext && sync2F != null && sync2F.synchronization2();
            boolean subgroupOk = hasSubgroupExt && sgF != null && sgF.subgroupSizeControl();
            boolean isaOk = hasIsaExt && isaF != null && isaF.pipelineExecutableInfo();
            boolean dotProductOk =
                    hasDotProductExt && dotF != null && dotF.shaderIntegerDotProduct();
            boolean samplerMinmaxOk =
                    VulkanPhysicalDeviceProber.supportsSamplerFilterMinmax(
                            props.apiVersion(), exts, vk12F.samplerFilterMinmax());
            boolean sharedInt64Ok = vk12F.shaderSharedInt64Atomics();

            int minSg = 32;
            int maxSg = 32;
            if (hasSubgroupExt) {
                VkPhysicalDeviceSubgroupSizeControlProperties sgProps =
                        VkPhysicalDeviceSubgroupSizeControlProperties.calloc(stack)
                                .sType(
                                        EXTSubgroupSizeControl
                                                .VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_SIZE_CONTROL_PROPERTIES_EXT);
                VkPhysicalDeviceProperties2 p2 =
                        VkPhysicalDeviceProperties2.calloc(stack)
                                .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
                                .pNext(sgProps.address());
                VK11.vkGetPhysicalDeviceProperties2(pd, p2);
                minSg = sgProps.minSubgroupSize();
                maxSg = sgProps.maxSubgroupSize();
            }

            SelectedGpu candidate =
                    new SelectedGpu(
                            pd,
                            props.deviceNameString(),
                            props.vendorID(),
                            props.apiVersion(),
                            props.deviceType(),
                            props.limits().maxComputeSharedMemorySize(),
                            qChoice.familyIndex,
                            qChoice.hasGraphics,
                            coreOk,
                            sync2ExtOk,
                            subgroupOk,
                            isaOk,
                            dotProductOk,
                            samplerMinmaxOk,
                            sharedInt64Ok,
                            minSg,
                            maxSg);
            boolean discrete = props.deviceType() == VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU;
            if (best == null
                    || (candidate.supportsCoreVoxelCFeatures && !best.supportsCoreVoxelCFeatures)
                    || (candidate.supportsCoreVoxelCFeatures == best.supportsCoreVoxelCFeatures
                            && discrete)) {
                best = candidate;
            }
        }
        return best;
    }

    private static VkDevice createLogicalDevice(SelectedGpu gpu, MemoryStack stack) {
        VkDeviceQueueCreateInfo.Buffer queueInfo =
                VkDeviceQueueCreateInfo.calloc(1, stack)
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
            enabledExts.add(
                    KHRPipelineExecutableProperties
                            .VK_KHR_PIPELINE_EXECUTABLE_PROPERTIES_EXTENSION_NAME);
        }
        if (gpu.integerDotProduct) {
            enabledExts.add(
                    KHRShaderIntegerDotProduct.VK_KHR_SHADER_INTEGER_DOT_PRODUCT_EXTENSION_NAME);
        }
        PointerBuffer pExts = stack.mallocPointer(enabledExts.size());
        for (int i = 0; i < enabledExts.size(); i++) {
            pExts.put(i, stack.UTF8(enabledExts.get(i)));
        }

        VkPhysicalDeviceFeatures2 features2 =
                VkPhysicalDeviceFeatures2.calloc(stack)
                        .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2);
        features2
                .features()
                .shaderInt64(true)
                .shaderStorageImageReadWithoutFormat(true)
                .shaderStorageImageWriteWithoutFormat(true);

        VkPhysicalDeviceVulkan12Features vk12 =
                VkPhysicalDeviceVulkan12Features.calloc(stack)
                        .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES)
                        .shaderBufferInt64Atomics(true)
                        .shaderSharedInt64Atomics(gpu.shaderSharedInt64Atomics)
                        .descriptorBindingPartiallyBound(true)
                        .descriptorBindingSampledImageUpdateAfterBind(true)
                        .runtimeDescriptorArray(true)
                        .shaderSampledImageArrayNonUniformIndexing(true)
                        .samplerFilterMinmax(gpu.samplerFilterMinmax);
        long pNextChain = vk12.address();

        if (gpu.sync2Ext) {
            VkPhysicalDeviceSynchronization2FeaturesKHR sync2 =
                    VkPhysicalDeviceSynchronization2FeaturesKHR.calloc(stack)
                            .sType(
                                    KHRSynchronization2
                                            .VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES_KHR)
                            .synchronization2(true)
                            .pNext(pNextChain);
            pNextChain = sync2.address();
        }
        if (gpu.subgroupSizeControl) {
            VkPhysicalDeviceSubgroupSizeControlFeatures sg =
                    VkPhysicalDeviceSubgroupSizeControlFeatures.calloc(stack)
                            .sType(
                                    EXTSubgroupSizeControl
                                            .VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_SIZE_CONTROL_FEATURES_EXT)
                            .subgroupSizeControl(true)
                            .pNext(pNextChain);
            pNextChain = sg.address();
        }
        if (gpu.pipelineExecutableProps) {
            VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR isa =
                    VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR.calloc(stack)
                            .sType(
                                    KHRPipelineExecutableProperties
                                            .VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PIPELINE_EXECUTABLE_PROPERTIES_FEATURES_KHR)
                            .pipelineExecutableInfo(true)
                            .pNext(pNextChain);
            pNextChain = isa.address();
        }
        if (gpu.integerDotProduct) {
            VkPhysicalDeviceShaderIntegerDotProductFeatures dot =
                    VkPhysicalDeviceShaderIntegerDotProductFeatures.calloc(stack)
                            .sType$Default()
                            .shaderIntegerDotProduct(true)
                            .pNext(pNextChain);
            pNextChain = dot.address();
        }
        features2.pNext(pNextChain);

        VkDeviceCreateInfo devInfo =
                VkDeviceCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                        .pNext(features2.address())
                        .pQueueCreateInfos(queueInfo)
                        .ppEnabledExtensionNames(pExts);

        PointerBuffer pDev = stack.mallocPointer(1);
        int err = VK10.vkCreateDevice(gpu.device, devInfo, null, pDev);
        assertEquals(VK10.VK_SUCCESS, err, "vkCreateDevice failed with VkResult " + err);
        return new VkDevice(pDev.get(0), gpu.device, devInfo);
    }

    private record QueueChoice(int familyIndex, boolean hasGraphics) {}

    private static QueueChoice findComputeQueueFamily(VkPhysicalDevice pd, MemoryStack stack) {
        IntBuffer count = stack.ints(0);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(pd, count, null);
        VkQueueFamilyProperties.Buffer props = VkQueueFamilyProperties.calloc(count.get(0), stack);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(pd, count, props);
        int computeOnly = -1;
        for (int i = 0; i < props.capacity(); i++) {
            int flags = props.get(i).queueFlags();
            if ((flags & (VK10.VK_QUEUE_COMPUTE_BIT | VK10.VK_QUEUE_GRAPHICS_BIT))
                    == (VK10.VK_QUEUE_COMPUTE_BIT | VK10.VK_QUEUE_GRAPHICS_BIT)) {
                return new QueueChoice(i, true);
            }
            if (computeOnly < 0 && (flags & VK10.VK_QUEUE_COMPUTE_BIT) != 0) {
                computeOnly = i;
            }
        }
        return new QueueChoice(computeOnly, false);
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

    private static boolean hasInstanceExtension(
            MemoryStack stack, String layerName, String extName) {
        IntBuffer count = stack.ints(0);
        VK10.vkEnumerateInstanceExtensionProperties(layerName, count, null);
        if (count.get(0) <= 0) {
            return false;
        }
        try (VkExtensionProperties.Buffer props = VkExtensionProperties.calloc(count.get(0))) {
            VK10.vkEnumerateInstanceExtensionProperties(layerName, count, props);
            for (int i = 0; i < props.capacity(); i++) {
                if (extName.equals(props.get(i).extensionNameString())) {
                    return true;
                }
            }
        }
        return false;
    }

    private record IsaRow(DriverIsaMetrics metrics, GpuOccupancyModel.OccupancyResult occupancy) {}

    private record SelectedGpu(
            VkPhysicalDevice device,
            String name,
            int vendorId,
            int apiVersion,
            int deviceType,
            int maxSharedMemoryBytes,
            int queueFamily,
            boolean hasGraphicsQueue,
            boolean supportsCoreVoxelCFeatures,
            boolean sync2Ext,
            boolean subgroupSizeControl,
            boolean pipelineExecutableProps,
            boolean integerDotProduct,
            boolean samplerFilterMinmax,
            boolean shaderSharedInt64Atomics,
            int minSubgroupSize,
            int maxSubgroupSize) {}

    private static final class SmokeDiagnosticsProvider implements DiagnosticsProvider {
        private final List<PipelineExecutableReport> sink;
        private final AtomicReference<PipelineCompileConfig> compileConfigRef;

        private SmokeDiagnosticsProvider(
                List<PipelineExecutableReport> sink,
                AtomicReference<PipelineCompileConfig> compileConfigRef) {
            this.sink = sink;
            this.compileConfigRef = compileConfigRef;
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

                @Override
                public void publishCompileConfig(PipelineCompileConfig config) {
                    compileConfigRef.set(config);
                }
            };
        }

        @Override
        public void onAttach(ControlHostBridge controlHost) {}
    }
}
