package dev.voxelc.adapter.backend;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.voxelc.adapter.port.ResolveTargetPort;
import dev.voxelc.adapter.port.VulkanBackendPort;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.vulkan.runtime.ComputeOutputTarget;
import dev.voxelc.core.vulkan.runtime.DeferredCloseQueue;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanSync2;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bridges VoxelC's compute-rendered {@code overlayColor} ({@code RGBA8_UNORM}) and
 * {@code overlayDepth} ({@code R32_SFLOAT}) images into Renderpearl's graphics pipeline,
 * compiling and executing the 3-vertex fullscreen {@code resolve} pass onto Minecraft's main
 * {@link RenderTarget} (Spec Sections 3.4, 3.7 &amp; 4.4 Pass 6).
 */
public final class RenderpearlResolveBridge implements ResolveTargetPort {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    private static final Identifier VERTEX_ID = Identifier.fromNamespaceAndPath("voxelc", "resolve_vertex");
    private static final Identifier FRAG_OVERLAY_ID = Identifier.fromNamespaceAndPath("voxelc", "resolve_frag_overlay");
    private static final Identifier FRAG_DEPTH_ID = Identifier.fromNamespaceAndPath("voxelc", "resolve_frag_depth");
    private static final Identifier FRAG_DIFF_ID = Identifier.fromNamespaceAndPath("voxelc", "resolve_frag_diff");

    private int currentWidth;
    private int currentHeight;
    private GpuTexture overlayColorTex;
    private GpuTextureView overlayColorView;
    private GpuTexture overlayDepthTex;
    private GpuTextureView overlayDepthView;
    private GpuTexture vanillaColorTex;
    private GpuTextureView vanillaColorView;

    private CompiledRenderPipeline debugOverlayPipeline;
    private CompiledRenderPipeline shadedWriteDepthPipeline;
    private CompiledRenderPipeline diffComparePipeline;
    private String compiledVertexGlsl;
    private String compiledOverlayFragGlsl;
    private String compiledDepthFragGlsl;
    private String compiledDiffFragGlsl;
    private boolean loggedFirstResolve;
    private ComputeOutputTarget cachedDirectLdrTarget;
    private boolean lastAcquiredDirectWrite;
    private boolean loggedMissingTargetWarning;

    interface TargetAllocationOps {
        void createOverlayTargets(int width, int height);

        void createVanillaDiffTarget(int width, int height);

        void retireOverlayTargets(long frameIndex);

        void retireVanillaDiffTarget(long frameIndex);

        void drainExpired(long frameIndex);
    }

    static final class TargetState {
        private int width;
        private int height;
        private boolean hasOverlay;
        private boolean hasVanillaDiff;

        void ensureTargets(
                int reqWidth,
                int reqHeight,
                boolean diffCompareActive,
                long frameIndex,
                TargetAllocationOps ops) {
            if (reqWidth <= 0 || reqHeight <= 0) {
                throw new IllegalArgumentException("Viewport must be positive, got " + reqWidth + "x" + reqHeight);
            }
            ops.drainExpired(frameIndex);
            boolean sizeChanged = !hasOverlay || width != reqWidth || height != reqHeight;
            if (sizeChanged) {
                if (hasOverlay) {
                    ops.retireOverlayTargets(frameIndex);
                    hasOverlay = false;
                }
                if (hasVanillaDiff) {
                    ops.retireVanillaDiffTarget(frameIndex);
                    hasVanillaDiff = false;
                }
                ops.createOverlayTargets(reqWidth, reqHeight);
                hasOverlay = true;
                width = reqWidth;
                height = reqHeight;
            }
            if (diffCompareActive && !hasVanillaDiff) {
                ops.createVanillaDiffTarget(reqWidth, reqHeight);
                hasVanillaDiff = true;
            }
        }

        boolean hasVanillaDiffTarget() {
            return hasVanillaDiff;
        }

        void reset() {
            width = 0;
            height = 0;
            hasOverlay = false;
            hasVanillaDiff = false;
        }
    }

    private final DeferredCloseQueue<AutoCloseable> retiredTargets = new DeferredCloseQueue<>(3);
    private final TargetState targetState = new TargetState();
    private final TargetAllocationOps liveTargetOps = new TargetAllocationOps() {
        @Override
        public void createOverlayTargets(int width, int height) {
            GpuDevice device = RenderSystem.getDevice();
            int usage = GpuTexture.USAGE_TEXTURE_BINDING
                    | GpuTexture.USAGE_COPY_DST
                    | VulkanBackendPort.CUSTOM_STORAGE_IMAGE_USAGE_BIT;
            overlayColorTex = device.createTexture("voxelc_overlay_color", usage, GpuFormat.RGBA8_UNORM, width, height, 1, 1);
            overlayColorView = device.createTextureView(overlayColorTex);
            overlayDepthTex = device.createTexture("voxelc_overlay_depth", usage, GpuFormat.R32_FLOAT, width, height, 1, 1);
            overlayDepthView = device.createTextureView(overlayDepthTex);
            currentWidth = width;
            currentHeight = height;
            long colorImg = overlayColorImageHandle();
            long colorView = overlayColorViewHandle();
            long depthImg = overlayDepthImageHandle();
            long depthView = overlayDepthViewHandle();
            cachedDirectLdrTarget = (colorImg != 0L && colorView != 0L && depthImg != 0L && depthView != 0L)
                    ? ComputeOutputTarget.externalDirect(
                            colorImg, colorView, depthImg, depthView,
                            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                            VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                            VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                            ComputeOutputTarget.ColorPrecision.LDR_RGBA8)
                    : null;
            lastAcquiredDirectWrite = false;
        }

        @Override
        public void createVanillaDiffTarget(int width, int height) {
            GpuDevice device = RenderSystem.getDevice();
            vanillaColorTex = device.createTexture("voxelc_vanilla_color",
                    GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
                    GpuFormat.RGBA8_UNORM, width, height, 1, 1);
            vanillaColorView = device.createTextureView(vanillaColorTex);
        }

        @Override
        public void retireOverlayTargets(long frameIndex) {
            GpuTextureView oldCv = overlayColorView;
            GpuTexture oldCt = overlayColorTex;
            GpuTextureView oldDv = overlayDepthView;
            GpuTexture oldDt = overlayDepthTex;
            overlayColorView = null;
            overlayColorTex = null;
            overlayDepthView = null;
            overlayDepthTex = null;
            cachedDirectLdrTarget = null;
            lastAcquiredDirectWrite = false;
            retiredTargets.retire(() -> {
                closeQuietly(oldCv);
                closeQuietly(oldCt);
                closeQuietly(oldDv);
                closeQuietly(oldDt);
            }, frameIndex);
        }

        @Override
        public void retireVanillaDiffTarget(long frameIndex) {
            GpuTextureView oldVv = vanillaColorView;
            GpuTexture oldVt = vanillaColorTex;
            vanillaColorView = null;
            vanillaColorTex = null;
            retiredTargets.retire(() -> {
                closeQuietly(oldVv);
                closeQuietly(oldVt);
            }, frameIndex);
        }

        @Override
        public void drainExpired(long frameIndex) {
            retiredTargets.drainExpired(frameIndex);
        }
    };

    /**
     * Ensures Renderpearl-owned storage-enabled {@code overlayColor} and {@code overlayDepth}
     * textures exist for {@code width x height}. Recreates them on viewport resize.
     *
     * @param width  viewport width in pixels ({@code > 0})
     * @param height viewport height in pixels ({@code > 0})
     */
    @Override
    public void ensureTargets(int width, int height) {
        ensureTargets(width, height, false, 0L);
    }

    @Override
    public void ensureTargets(int width, int height, boolean diffCompareActive, long frameIndex) {
        targetState.ensureTargets(width, height, diffCompareActive, frameIndex, liveTargetOps);
    }

    private static void closeQuietly(AutoCloseable res) {
        if (res != null) {
            try {
                res.close();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Compiles or updates the cached Renderpearl {@link CompiledRenderPipeline}s from
     * {@code resolve.slang}'s GLSL 460 sources.
     *
     * @param vertexGlsl      GLSL 460 vertex shader source
     * @param overlayFragGlsl GLSL 460 fragment shader source without depth write
     * @param depthFragGlsl   GLSL 460 fragment shader source with {@code VOXELC_WRITE_DEPTH}
     */
    public void ensurePipelines(String vertexGlsl, String overlayFragGlsl, String depthFragGlsl) {
        ensurePipelines(vertexGlsl, overlayFragGlsl, depthFragGlsl, "");
    }

    public void ensurePipelines(
            String vertexGlsl, String overlayFragGlsl, String depthFragGlsl, String diffFragGlsl) {
        Objects.requireNonNull(vertexGlsl, "vertexGlsl");
        Objects.requireNonNull(overlayFragGlsl, "overlayFragGlsl");
        Objects.requireNonNull(depthFragGlsl, "depthFragGlsl");
        String safeDiff = diffFragGlsl != null ? diffFragGlsl : "";

        if (debugOverlayPipeline != null
                && shadedWriteDepthPipeline != null
                && (safeDiff.isEmpty() || diffComparePipeline != null)
                && vertexGlsl.equals(compiledVertexGlsl)
                && overlayFragGlsl.equals(compiledOverlayFragGlsl)
                && depthFragGlsl.equals(compiledDepthFragGlsl)
                && safeDiff.equals(compiledDiffFragGlsl)) {
            return;
        }

        destroyPipelines();
        GpuDevice device = RenderSystem.getDevice();
        ShaderSource source = new InMemoryShaderSource(vertexGlsl, overlayFragGlsl, depthFragGlsl, safeDiff);

        RenderPipeline overlaySpec = RenderPipeline.builder()
                .withLocation("voxelc/resolve_overlay")
                .withVertexShader(VERTEX_ID)
                .withFragmentShader(FRAG_OVERLAY_ID)
                .withBindGroupLayout(BindGroupLayout.builder()
                        .withUniform("InColorSampler", UniformType.COMBINED_IMAGE_SAMPLER)
                        .build())
                .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA))
                .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withCull(false)
                .build();

        RenderPipeline depthSpec = RenderPipeline.builder()
                .withLocation("voxelc/resolve_shaded")
                .withVertexShader(VERTEX_ID)
                .withFragmentShader(FRAG_DEPTH_ID)
                .withBindGroupLayout(BindGroupLayout.builder()
                        .withUniform("InColorSampler", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("InDepthSampler", UniformType.COMBINED_IMAGE_SAMPLER)
                        .build())
                .withColorTargetState(new ColorTargetState(
                        Optional.of(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA),
                        GpuFormat.RGBA8_UNORM,
                        ColorTargetState.WRITE_ALL))
                .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withCull(false)
                .build();

        CompiledRenderPipeline.Pending pendingOverlay =
                device.compilePipeline(overlaySpec, source, Runnable::run).join();
        CompiledRenderPipeline.Pending pendingDepth =
                device.compilePipeline(depthSpec, source, Runnable::run).join();

        this.debugOverlayPipeline = pendingOverlay.finishCompile();
        this.shadedWriteDepthPipeline = pendingDepth.finishCompile();
        if (!safeDiff.isEmpty()) {
            RenderPipeline diffSpec = RenderPipeline.builder()
                    .withLocation("voxelc/resolve_diff")
                    .withVertexShader(VERTEX_ID)
                    .withFragmentShader(FRAG_DIFF_ID)
                    .withBindGroupLayout(BindGroupLayout.builder()
                            .withUniform("InColorSampler", UniformType.COMBINED_IMAGE_SAMPLER)
                            .withUniform("VanillaColorSampler", UniformType.COMBINED_IMAGE_SAMPLER)
                            .build())
                    .withColorTargetState(new ColorTargetState(
                            Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_ALL))
                    .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                    .withCull(false)
                    .build();
            this.diffComparePipeline = device.compilePipeline(diffSpec, source, Runnable::run).join().finishCompile();
        }
        this.compiledVertexGlsl = vertexGlsl;
        this.compiledOverlayFragGlsl = overlayFragGlsl;
        this.compiledDepthFragGlsl = depthFragGlsl;
        this.compiledDiffFragGlsl = safeDiff;
    }

    /**
     * Copies {@code mainTarget}'s Vanilla color buffer into {@code vanillaColorTex} and runs the
     * zero-Z-fighting pixel-diff heatmap resolve pass ({@code abs(VoxelC Shaded - Vanilla)}).
     */
    public void resolveDiffToMainTarget(RenderTarget mainTarget) {
        Objects.requireNonNull(mainTarget, "mainTarget");
        if (overlayColorView == null || vanillaColorView == null || vanillaColorTex == null
                || diffComparePipeline == null || diffComparePipeline.isClosed()
                || mainTarget.getColorTexture() == null) {
            return;
        }
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        encoder.copyTextureToTexture(
                mainTarget.getColorTexture(), vanillaColorTex,
                0, 0, 0, 0, 0, currentWidth, currentHeight);
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        try (RenderPass pass = encoder.createRenderPass(
                () -> "VoxelC Diff Compare",
                mainTarget.getColorTextureView(),
                Optional.empty(),
                mainTarget.getDepthTextureView(),
                OptionalDouble.empty()
        )) {
            pass.setPipeline(diffComparePipeline);
            pass.setUniform("InColorSampler", overlayColorView, nearest);
            pass.setUniform("VanillaColorSampler", vanillaColorView, nearest);
            pass.draw(3, 1, 0, 0);
        }
    }

    /**
     * Executes the 3-vertex fullscreen {@code resolve} draw pass into {@code mainTarget}.
     *
     * @param viewMode   active {@link DebugViewMode}
     * @param mainTarget Minecraft's main {@link RenderTarget}
     */
    public void resolveToMainTarget(DebugViewMode viewMode, RenderTarget mainTarget) {
        Objects.requireNonNull(viewMode, "viewMode");
        Objects.requireNonNull(mainTarget, "mainTarget");
        if (!viewMode.isEnabled() || overlayColorView == null || overlayDepthView == null) {
            return;
        }
        boolean writeDepth = viewMode.writesDepth();
        CompiledRenderPipeline pipeline = writeDepth ? shadedWriteDepthPipeline : debugOverlayPipeline;
        if (pipeline == null || pipeline.isClosed()) {
            return;
        }

        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "VoxelC Resolve",
                mainTarget.getColorTextureView(),
                Optional.empty(),
                mainTarget.getDepthTextureView(),
                OptionalDouble.empty()
        )) {
            pass.setPipeline(pipeline);
            pass.setUniform("InColorSampler", overlayColorView, nearest);
            if (writeDepth) {
                pass.setUniform("InDepthSampler", overlayDepthView, nearest);
            }
            pass.draw(3, 1, 0, 0);
            if (!loggedFirstResolve) {
                loggedFirstResolve = true;
                LOGGER.info(
                        "VoxelC RenderpearlResolveBridge drew first fullscreen resolve ({}x{}, mode={}, writeDepth={}).",
                        currentWidth, currentHeight, viewMode.name(), writeDepth);
            }
        }
    }

    @Override
    public boolean hasDirectLdrTarget() {
        return cachedDirectLdrTarget != null;
    }

    @Override
    public ComputeOutputTarget acquireComputeOutputTarget(
            boolean requiresHdrSceneColor,
            VmaVulkanRuntime.ViewportResources fallbackResources,
            boolean internalImagesInitialized) {
        if (!requiresHdrSceneColor && cachedDirectLdrTarget != null) {
            lastAcquiredDirectWrite = true;
            return cachedDirectLdrTarget;
        }
        lastAcquiredDirectWrite = false;
        return ComputeOutputTarget.fromViewportResources(
                fallbackResources,
                internalImagesInitialized,
                requiresHdrSceneColor
                        ? ComputeOutputTarget.ColorPrecision.HDR_RGBA16F
                        : ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
    }

    @Override
    public void copyFromInternalOverlayIfNeeded(
            VkCommandBuffer cmd,
            long internalColorImage,
            long internalDepthImage,
            int width,
            int height,
            boolean copyDepth) {
        if (lastAcquiredDirectWrite) {
            return;
        }
        long dstColor = overlayColorImageHandle();
        long dstDepth = overlayDepthImageHandle();
        if (dstColor == 0L || (copyDepth && dstDepth == 0L)) {
            if (!loggedMissingTargetWarning) {
                loggedMissingTargetWarning = true;
                LOGGER.warn(
                        "VoxelC skipping overlay copy: resolve target handles unavailable (dstColor=0x{}, dstDepth=0x{}, copyDepth={}).",
                        Long.toHexString(dstColor),
                        Long.toHexString(dstDepth),
                        copyDepth);
            }
            return;
        }
        loggedMissingTargetWarning = false;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int count = copyDepth ? 2 : 1;
            VkImageMemoryBarrier2.Buffer preBarriers = VkImageMemoryBarrier2.calloc(count * 2, stack);
            fillBarrier(preBarriers.get(0), internalColorImage,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
            fillBarrier(preBarriers.get(1), dstColor,
                    VK13.VK_PIPELINE_STAGE_2_NONE, 0L,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            if (copyDepth) {
                fillBarrier(preBarriers.get(2), internalDepthImage,
                        VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
                fillBarrier(preBarriers.get(3), dstDepth,
                        VK13.VK_PIPELINE_STAGE_2_NONE, 0L,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            }
            VulkanSync2.cmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(preBarriers));

            VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
            region.srcSubresource(s -> s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1));
            region.dstSubresource(s -> s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1));
            region.extent(e -> e.width(width).height(height).depth(1));
            VK10.vkCmdCopyImage(cmd, internalColorImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    dstColor, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
            if (copyDepth) {
                VK10.vkCmdCopyImage(cmd, internalDepthImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        dstDepth, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
            }

            VkImageMemoryBarrier2.Buffer postBarriers = VkImageMemoryBarrier2.calloc(count * 2, stack);
            fillBarrier(postBarriers.get(0), dstColor,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            fillBarrier(postBarriers.get(1), internalColorImage,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            if (copyDepth) {
                fillBarrier(postBarriers.get(2), dstDepth,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                fillBarrier(postBarriers.get(3), internalDepthImage,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                        VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                        VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }
            VulkanSync2.cmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(postBarriers));
        }
    }

    private static void fillBarrier(
            VkImageMemoryBarrier2 b, long image,
            long srcStage, long srcAccess, long dstStage, long dstAccess,
            int oldLayout, int newLayout) {
        b.sType$Default()
                .srcStageMask(srcStage).srcAccessMask(srcAccess)
                .dstStageMask(dstStage).dstAccessMask(dstAccess)
                .oldLayout(oldLayout).newLayout(newLayout)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(r -> r.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1));
    }

    /** Returns the unwrapped {@code VkImage} handle for {@code overlayColor}, or {@code 0L}. */
    public long overlayColorImageHandle() {
        return overlayColorTex instanceof VulkanGpuTexture vk ? vk.vkImage() : 0L;
    }

    /** Returns the unwrapped {@code VkImageView} handle for {@code overlayColor}, or {@code 0L}. */
    public long overlayColorViewHandle() {
        return overlayColorView instanceof VulkanGpuTextureView vk ? vk.vkImageView() : 0L;
    }

    /** Returns the unwrapped {@code VkImage} handle for {@code overlayDepth}, or {@code 0L}. */
    public long overlayDepthImageHandle() {
        return overlayDepthTex instanceof VulkanGpuTexture vk ? vk.vkImage() : 0L;
    }

    /** Returns the unwrapped {@code VkImageView} handle for {@code overlayDepth}, or {@code 0L}. */
    public long overlayDepthViewHandle() {
        return overlayDepthView instanceof VulkanGpuTextureView vk ? vk.vkImageView() : 0L;
    }

    @Override
    public void close() {
        destroyPipelines();
        destroyTargets();
    }

    private void destroyTargets() {
        if (overlayColorView != null) {
            overlayColorView.close();
            overlayColorView = null;
        }
        if (overlayColorTex != null) {
            overlayColorTex.close();
            overlayColorTex = null;
        }
        if (overlayDepthView != null) {
            overlayDepthView.close();
            overlayDepthView = null;
        }
        if (overlayDepthTex != null) {
            overlayDepthTex.close();
            overlayDepthTex = null;
        }
        if (vanillaColorView != null) {
            vanillaColorView.close();
            vanillaColorView = null;
        }
        if (vanillaColorTex != null) {
            vanillaColorTex.close();
            vanillaColorTex = null;
        }
        currentWidth = 0;
        currentHeight = 0;
        cachedDirectLdrTarget = null;
        lastAcquiredDirectWrite = false;
        targetState.reset();
        retiredTargets.close();
    }

    private void destroyPipelines() {
        if (debugOverlayPipeline != null) {
            debugOverlayPipeline.close();
            debugOverlayPipeline = null;
        }
        if (shadedWriteDepthPipeline != null) {
            shadedWriteDepthPipeline.close();
            shadedWriteDepthPipeline = null;
        }
        if (diffComparePipeline != null) {
            diffComparePipeline.close();
            diffComparePipeline = null;
        }
    }

    private record InMemoryShaderSource(
            String vertexGlsl,
            String overlayFragGlsl,
            String depthFragGlsl,
            String diffFragGlsl
    ) implements ShaderSource {

        @Override
        public String getShader(Identifier id, ShaderType type) {
            if (type == ShaderType.VERTEX && VERTEX_ID.equals(id)) {
                return vertexGlsl;
            }
            if (type == ShaderType.FRAGMENT) {
                if (FRAG_OVERLAY_ID.equals(id)) {
                    return overlayFragGlsl;
                }
                if (FRAG_DEPTH_ID.equals(id)) {
                    return depthFragGlsl;
                }
                if (FRAG_DIFF_ID.equals(id)) {
                    return diffFragGlsl;
                }
            }
            return null;
        }

        @Override
        public CachedIncludeSource getInclude(Identifier id) {
            return null;
        }

        @Override
        public void close() {
        }
    }
}
