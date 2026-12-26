package dev.voxelc.adapter.backend.vulkan;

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
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.DeferredCloseQueue;
import dev.voxelc.core.vulkan.runtime.FrameDispatchRequest;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Consumer;
import net.minecraft.resources.Identifier;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bridges VoxelC's compute-rendered {@code overlayColor} ({@code RGBA8_UNORM}) and {@code
 * overlayDepth} ({@code R32_SFLOAT}) images into Renderpearl's graphics pipeline, compiling and
 * executing the 3-vertex fullscreen {@code resolve} pass onto Minecraft's main {@link RenderTarget}
 * (Spec Sections 3.4, 3.7 &amp; 4.4 Pass 6).
 */
public final class RenderpearlResolveBridge implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    private static final Identifier VERTEX_ID =
            Identifier.fromNamespaceAndPath("voxelc", "resolve_vertex");
    private static final Identifier FRAG_OVERLAY_ID =
            Identifier.fromNamespaceAndPath("voxelc", "resolve_frag_overlay");
    private static final Identifier FRAG_DEPTH_ID =
            Identifier.fromNamespaceAndPath("voxelc", "resolve_frag_depth");
    private static final Identifier FRAG_DIFF_ID =
            Identifier.fromNamespaceAndPath("voxelc", "resolve_frag_diff");

    private final DeferredCloseQueue<AutoCloseable> retiredTargets = new DeferredCloseQueue<>(3);
    private final TargetState targetState = new TargetState();

    private CompiledRenderPipeline debugOverlayPipeline;
    private CompiledRenderPipeline shadedWriteDepthPipeline;
    private CompiledRenderPipeline diffComparePipeline;
    private CompiledRenderPipeline handDiffComparePipeline;
    private String compiledVertexGlsl;
    private String compiledOverlayFragGlsl;
    private String compiledDepthFragGlsl;
    private String compiledDiffFragGlsl;

    private int currentWidth;
    private int currentHeight;
    private GpuTexture overlayColorTex;
    private GpuTextureView overlayColorView;
    private GpuTexture overlayDepthTex;
    private GpuTextureView overlayDepthView;
    private GpuTexture vanillaColorTex;
    private GpuTextureView vanillaColorView;

    private boolean loggedFirstResolve;
    private ComputeOutputTarget cachedDirectLdrTarget;
    private volatile boolean directDepthStorageSupported = true;
    private boolean lastAcquiredDirectWrite;
    private boolean loggedMissingTargetWarning;
    private volatile boolean debugCopySrcEnabled;

    /**
     * Enables or disables {@code GpuTexture.USAGE_COPY_SRC} on this bridge's overlay targets (dev
     * debug harness only).
     */
    public void setDebugCopySrcEnabled(boolean enabled) {
        this.debugCopySrcEnabled = enabled;
    }

    int resolveOverlayTargetUsage(boolean storageSupported) {
        return resolveOverlayTargetUsage(storageSupported, debugCopySrcEnabled);
    }

    static int resolveOverlayTargetUsage(boolean storageSupported, boolean copySrcEnabled) {
        return GpuTexture.USAGE_TEXTURE_BINDING
                | GpuTexture.USAGE_COPY_DST
                | (copySrcEnabled ? GpuTexture.USAGE_COPY_SRC : 0)
                | (storageSupported ? HostGraphicsPort.CUSTOM_STORAGE_IMAGE_USAGE_BIT : 0);
    }

    static boolean shouldUseDirectLdrWrite(
            boolean requiresHdrSceneColor,
            boolean directDepthStorageSupported,
            ComputeOutputTarget cachedDirectLdrTarget) {
        return !requiresHdrSceneColor
                && directDepthStorageSupported
                && cachedDirectLdrTarget != null;
    }

    static ComputeOutputTarget createDirectLdrTarget(
            long colorImg, long colorView, long depthImg, long depthView) {
        return ComputeOutputTarget.externalDirect(
                colorImg,
                colorView,
                depthImg,
                depthView,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
    }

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
        private boolean overlayCopySrcEnabled;

        void ensureTargets(
                int reqWidth,
                int reqHeight,
                boolean diffCompareActive,
                long frameIndex,
                TargetAllocationOps ops) {
            ensureTargets(reqWidth, reqHeight, diffCompareActive, false, frameIndex, ops);
        }

        void ensureTargets(
                int reqWidth,
                int reqHeight,
                boolean diffCompareActive,
                boolean copySrcEnabled,
                long frameIndex,
                TargetAllocationOps ops) {
            if (reqWidth <= 0 || reqHeight <= 0) {
                throw new IllegalArgumentException(
                        "Viewport must be positive, got " + reqWidth + "x" + reqHeight);
            }
            ops.drainExpired(frameIndex);
            boolean overlayChanged =
                    !hasOverlay
                            || width != reqWidth
                            || height != reqHeight
                            || overlayCopySrcEnabled != copySrcEnabled;
            boolean sizeChanged = !hasOverlay || width != reqWidth || height != reqHeight;
            if (overlayChanged) {
                if (hasOverlay) {
                    ops.retireOverlayTargets(frameIndex);
                    hasOverlay = false;
                }
                if (sizeChanged && hasVanillaDiff) {
                    ops.retireVanillaDiffTarget(frameIndex);
                    hasVanillaDiff = false;
                }
                ops.createOverlayTargets(reqWidth, reqHeight);
                hasOverlay = true;
                width = reqWidth;
                height = reqHeight;
                overlayCopySrcEnabled = copySrcEnabled;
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
            overlayCopySrcEnabled = false;
        }
    }

    private final TargetAllocationOps liveTargetOps =
            new TargetAllocationOps() {
                @Override
                public void createOverlayTargets(int width, int height) {
                    GpuDevice device = RenderSystem.getDevice();
                    boolean depthStorage = directDepthStorageSupported;
                    int colorUsage = resolveOverlayTargetUsage(true);
                    int depthUsage = resolveOverlayTargetUsage(depthStorage);
                    overlayColorTex =
                            device.createTexture(
                                    "voxelc_overlay_color",
                                    colorUsage,
                                    GpuFormat.RGBA8_UNORM,
                                    width,
                                    height,
                                    1,
                                    1);
                    overlayColorView = device.createTextureView(overlayColorTex);
                    overlayDepthTex =
                            device.createTexture(
                                    "voxelc_overlay_depth",
                                    depthUsage,
                                    GpuFormat.R32_FLOAT,
                                    width,
                                    height,
                                    1,
                                    1);
                    overlayDepthView = device.createTextureView(overlayDepthTex);
                    currentWidth = width;
                    currentHeight = height;
                    long colorImg = overlayColorImageHandle();
                    long colorView = overlayColorViewHandle();
                    long depthImg = overlayDepthImageHandle();
                    long depthView = overlayDepthViewHandle();
                    cachedDirectLdrTarget =
                            (depthStorage
                                            && colorImg != 0L
                                            && colorView != 0L
                                            && depthImg != 0L
                                            && depthView != 0L)
                                    ? createDirectLdrTarget(
                                            colorImg, colorView, depthImg, depthView)
                                    : null;
                    lastAcquiredDirectWrite = false;
                }

                @Override
                public void createVanillaDiffTarget(int width, int height) {
                    GpuDevice device = RenderSystem.getDevice();
                    vanillaColorTex =
                            device.createTexture(
                                    "voxelc_vanilla_color",
                                    GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
                                    GpuFormat.RGBA8_UNORM,
                                    width,
                                    height,
                                    1,
                                    1);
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
                    retiredTargets.retire(
                            () -> {
                                closeQuietly(oldCv);
                                closeQuietly(oldCt);
                                closeQuietly(oldDv);
                                closeQuietly(oldDt);
                            },
                            frameIndex);
                }

                @Override
                public void retireVanillaDiffTarget(long frameIndex) {
                    GpuTextureView oldVv = vanillaColorView;
                    GpuTexture oldVt = vanillaColorTex;
                    vanillaColorView = null;
                    vanillaColorTex = null;
                    retiredTargets.retire(
                            () -> {
                                closeQuietly(oldVv);
                                closeQuietly(oldVt);
                            },
                            frameIndex);
                }

                @Override
                public void drainExpired(long frameIndex) {
                    retiredTargets.drainExpired(frameIndex);
                }
            };

    /**
     * Ensures Renderpearl-owned storage-enabled {@code overlayColor} and {@code overlayDepth}
     * textures exist.
     */
    public void ensureTargets(int width, int height) {
        ensureTargets(width, height, false, 0L);
    }

    /** Ensures resolve targets exist for {@code width x height}, allocating diff target lazily. */
    public void ensureTargets(int width, int height, boolean diffCompareActive, long frameIndex) {
        targetState.ensureTargets(
                width, height, diffCompareActive, debugCopySrcEnabled, frameIndex, liveTargetOps);
    }

    private static void closeQuietly(AutoCloseable res) {
        if (res != null) {
            try {
                res.close();
            } catch (Exception _) {
                // Best-effort resource cleanup on teardown
            }
        }
    }

    /** Compiles or updates the cached Renderpearl resolve graphics pipelines. */
    public void ensurePipelines(String vertexGlsl, String overlayFragGlsl, String depthFragGlsl) {
        ensurePipelines(vertexGlsl, overlayFragGlsl, depthFragGlsl, "");
    }

    /**
     * Compiles or updates the cached Renderpearl resolve graphics pipelines including diff-compare.
     */
    public void ensurePipelines(
            String vertexGlsl, String overlayFragGlsl, String depthFragGlsl, String diffFragGlsl) {
        Objects.requireNonNull(vertexGlsl, "vertexGlsl");
        Objects.requireNonNull(overlayFragGlsl, "overlayFragGlsl");
        Objects.requireNonNull(depthFragGlsl, "depthFragGlsl");
        String safeDiff = diffFragGlsl != null ? diffFragGlsl : "";

        if (debugOverlayPipeline != null
                && shadedWriteDepthPipeline != null
                && (safeDiff.isEmpty()
                        || (diffComparePipeline != null && handDiffComparePipeline != null))
                && vertexGlsl.equals(compiledVertexGlsl)
                && overlayFragGlsl.equals(compiledOverlayFragGlsl)
                && depthFragGlsl.equals(compiledDepthFragGlsl)
                && safeDiff.equals(compiledDiffFragGlsl)) {
            return;
        }

        closePipelines();
        GpuDevice device = RenderSystem.getDevice();
        ShaderSource source =
                new RenderpearlResolveShaderSource(
                        VERTEX_ID,
                        FRAG_OVERLAY_ID,
                        FRAG_DEPTH_ID,
                        FRAG_DIFF_ID,
                        vertexGlsl,
                        overlayFragGlsl,
                        depthFragGlsl,
                        safeDiff);

        RenderPipeline overlaySpec =
                RenderPipeline.builder()
                        .withLocation("voxelc/resolve_overlay")
                        .withVertexShader(VERTEX_ID)
                        .withFragmentShader(FRAG_OVERLAY_ID)
                        .withBindGroupLayout(
                                BindGroupLayout.builder()
                                        .withUniform(
                                                "InColorSampler",
                                                UniformType.COMBINED_IMAGE_SAMPLER)
                                        .build())
                        .withColorTargetState(
                                new ColorTargetState(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA))
                        .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
                        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                        .withCull(false)
                        .build();

        RenderPipeline depthSpec =
                RenderPipeline.builder()
                        .withLocation("voxelc/resolve_shaded")
                        .withVertexShader(VERTEX_ID)
                        .withFragmentShader(FRAG_DEPTH_ID)
                        .withBindGroupLayout(
                                BindGroupLayout.builder()
                                        .withUniform(
                                                "InColorSampler",
                                                UniformType.COMBINED_IMAGE_SAMPLER)
                                        .withUniform(
                                                "InDepthSampler",
                                                UniformType.COMBINED_IMAGE_SAMPLER)
                                        .build())
                        .withColorTargetState(
                                new ColorTargetState(
                                        Optional.of(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA),
                                        GpuFormat.RGBA8_UNORM,
                                        ColorTargetState.WRITE_ALL))
                        .withDepthStencilState(
                                new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
                        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                        .withCull(false)
                        .build();

        this.debugOverlayPipeline =
                device.compilePipeline(overlaySpec, source, Runnable::run).join().finishCompile();
        this.shadedWriteDepthPipeline =
                device.compilePipeline(depthSpec, source, Runnable::run).join().finishCompile();

        if (!safeDiff.isEmpty()) {
            BindGroupLayout diffLayout =
                    BindGroupLayout.builder()
                            .withUniform("InColorSampler", UniformType.COMBINED_IMAGE_SAMPLER)
                            .withUniform("VanillaColorSampler", UniformType.COMBINED_IMAGE_SAMPLER)
                            .build();
            RenderPipeline diffSpec =
                    buildDiffPipeline("voxelc/resolve_diff", diffLayout, Optional.empty());
            RenderPipeline handDiffSpec =
                    buildDiffPipeline(
                            "voxelc/resolve_diff_hand",
                            diffLayout,
                            Optional.of(BlendFunction.TRANSLUCENT));
            this.diffComparePipeline =
                    device.compilePipeline(diffSpec, source, Runnable::run).join().finishCompile();
            this.handDiffComparePipeline =
                    device.compilePipeline(handDiffSpec, source, Runnable::run)
                            .join()
                            .finishCompile();
        }
        this.compiledVertexGlsl = vertexGlsl;
        this.compiledOverlayFragGlsl = overlayFragGlsl;
        this.compiledDepthFragGlsl = depthFragGlsl;
        this.compiledDiffFragGlsl = safeDiff;
    }

    private static RenderPipeline buildDiffPipeline(
            String location, BindGroupLayout diffLayout, Optional<BlendFunction> blend) {
        return RenderPipeline.builder()
                .withLocation(location)
                .withVertexShader(VERTEX_ID)
                .withFragmentShader(FRAG_DIFF_ID)
                .withBindGroupLayout(diffLayout)
                .withColorTargetState(
                        new ColorTargetState(
                                blend, GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_COLOR))
                .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withCull(false)
                .build();
    }

    /**
     * Copies {@code mainTarget}'s Vanilla color buffer and runs the pixel-diff heatmap resolve
     * pass.
     */
    public void resolveDiffToMainTarget(RenderTarget mainTarget) {
        resolveDiffInternal(mainTarget, diffComparePipeline, "VoxelC Diff Compare");
    }

    /** Runs the F10 vanilla diff-compare heatmap for First-Person Hand pixels only. */
    public void resolveHandDiffToMainTarget(RenderTarget mainTarget) {
        resolveDiffInternal(mainTarget, handDiffComparePipeline, "VoxelC Hand Diff Compare");
    }

    private void resolveDiffInternal(
            RenderTarget mainTarget, CompiledRenderPipeline pipeline, String passName) {
        Objects.requireNonNull(mainTarget, "mainTarget");
        if (overlayColorView == null
                || vanillaColorView == null
                || vanillaColorTex == null
                || pipeline == null
                || pipeline.isClosed()
                || mainTarget.getColorTexture() == null) {
            return;
        }
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        encoder.copyTextureToTexture(
                mainTarget.getColorTexture(),
                vanillaColorTex,
                0,
                0,
                0,
                0,
                0,
                currentWidth,
                currentHeight);
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        try (RenderPass pass =
                encoder.createRenderPass(
                        () -> passName,
                        mainTarget.getColorTextureView(),
                        Optional.empty(),
                        mainTarget.getDepthTextureView(),
                        OptionalDouble.empty())) {
            pass.setPipeline(pipeline);
            pass.setUniform("InColorSampler", overlayColorView, nearest);
            pass.setUniform("VanillaColorSampler", vanillaColorView, nearest);
            pass.draw(3, 1, 0, 0);
        }
    }

    /**
     * Resolves the First-Person Hand sub-frame onto {@code mainTarget} without world depth
     * rejection.
     */
    public void resolveHandToMainTarget(DebugViewMode viewMode, RenderTarget mainTarget) {
        Objects.requireNonNull(viewMode, "viewMode");
        Objects.requireNonNull(mainTarget, "mainTarget");
        CompiledRenderPipeline debugPipeline = debugOverlayPipeline;
        if (!viewMode.isEnabled()
                || overlayColorView == null
                || debugPipeline == null
                || debugPipeline.isClosed()) {
            return;
        }
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        try (RenderPass pass =
                RenderSystem.getDevice()
                        .createCommandEncoder()
                        .createRenderPass(
                                () -> "VoxelC Hand Resolve",
                                mainTarget.getColorTextureView(),
                                Optional.empty(),
                                mainTarget.getDepthTextureView(),
                                OptionalDouble.empty())) {
            pass.setPipeline(debugPipeline);
            pass.setUniform("InColorSampler", overlayColorView, nearest);
            pass.draw(3, 1, 0, 0);
        }
    }

    /** Executes the 3-vertex fullscreen {@code resolve} draw pass into {@code mainTarget}. */
    public void resolveToMainTarget(DebugViewMode viewMode, RenderTarget mainTarget) {
        Objects.requireNonNull(viewMode, "viewMode");
        Objects.requireNonNull(mainTarget, "mainTarget");
        if (!viewMode.isEnabled() || overlayColorView == null || overlayDepthView == null) {
            return;
        }
        boolean writeDepth = viewMode.writesDepth();
        CompiledRenderPipeline pipeline =
                writeDepth ? shadedWriteDepthPipeline : debugOverlayPipeline;
        if (pipeline == null || pipeline.isClosed()) {
            return;
        }

        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        try (RenderPass pass =
                RenderSystem.getDevice()
                        .createCommandEncoder()
                        .createRenderPass(
                                () -> "VoxelC Resolve",
                                mainTarget.getColorTextureView(),
                                Optional.empty(),
                                mainTarget.getDepthTextureView(),
                                OptionalDouble.empty())) {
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
                        currentWidth,
                        currentHeight,
                        viewMode.name(),
                        writeDepth);
            }
        }
    }

    /**
     * Executes Vanilla's un-captured {@code executeSolid} fallback features (e.g., End Portal, End
     * Gateway, custom mod solid BlockEntities) into {@code mainTarget} before VoxelC compute
     * dispatch, then synchronizes {@code mainTarget} color/depth for compute sampling by {@code
     * SEED_VANILLA_SOLID}.
     *
     * @return unwrapped {@link FrameDispatchRequest.VanillaSolidSeedInput}, or {@link
     *     FrameDispatchRequest.VanillaSolidSeedInput#NONE} if {@code mainTarget} handles are
     *     unavailable
     */
    public FrameDispatchRequest.VanillaSolidSeedInput executeVanillaSolidPrepass(
            VkCommandBuffer cmd, RenderTarget mainTarget, Consumer<RenderPass> solidDrawer) {
        Objects.requireNonNull(cmd, "cmd");
        Objects.requireNonNull(solidDrawer, "solidDrawer");
        if (mainTarget == null
                || mainTarget.getColorTexture() == null
                || mainTarget.getColorTextureView() == null
                || mainTarget.getDepthTexture() == null
                || mainTarget.getDepthTextureView() == null) {
            return FrameDispatchRequest.VanillaSolidSeedInput.NONE;
        }
        long mainColorImg = RenderpearlHandleUnwrapper.unwrapImage(mainTarget.getColorTexture());
        long mainColorView =
                RenderpearlHandleUnwrapper.unwrapView(mainTarget.getColorTextureView());
        long mainDepthImg = RenderpearlHandleUnwrapper.unwrapImage(mainTarget.getDepthTexture());
        long mainDepthView =
                RenderpearlHandleUnwrapper.unwrapView(mainTarget.getDepthTextureView());
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        long samplerHandle = RenderpearlHandleUnwrapper.unwrapSampler(nearest);
        if (mainColorImg == 0L
                || mainColorView == 0L
                || mainDepthImg == 0L
                || mainDepthView == 0L
                || samplerHandle == 0L) {
            return FrameDispatchRequest.VanillaSolidSeedInput.NONE;
        }

        try (RenderPass pass =
                RenderSystem.getDevice()
                        .createCommandEncoder()
                        .createRenderPass(
                                () -> "VoxelC Vanilla Solid Prepass",
                                mainTarget.getColorTextureView(),
                                Optional.empty(),
                                mainTarget.getDepthTextureView(),
                                OptionalDouble.empty())) {
            RenderSystem.bindDefaultUniforms(pass);
            solidDrawer.accept(pass);
        }

        RenderpearlResolveOverlayCopier.emitVanillaSolidToComputeBarriers(
                cmd,
                mainColorImg,
                mainDepthImg,
                resolveDepthAspectMask(mainTarget.getDepthTexture()));
        return new FrameDispatchRequest.VanillaSolidSeedInput(
                mainColorView, mainDepthView, samplerHandle);
    }

    /**
     * Emits the WAR Synchronization2 barrier after {@code SEED_VANILLA_SOLID} finishes reading
     * {@code mainTarget} color/depth and before VoxelC's fullscreen resolve pass writes back to
     * {@code mainTarget}.
     */
    public void emitPostVanillaSolidReadBarrier(VkCommandBuffer cmd, RenderTarget mainTarget) {
        if (cmd == null
                || mainTarget == null
                || mainTarget.getColorTexture() == null
                || mainTarget.getDepthTexture() == null) {
            return;
        }
        long mainColorImg = RenderpearlHandleUnwrapper.unwrapImage(mainTarget.getColorTexture());
        long mainDepthImg = RenderpearlHandleUnwrapper.unwrapImage(mainTarget.getDepthTexture());
        if (mainColorImg == 0L || mainDepthImg == 0L) {
            return;
        }
        RenderpearlResolveOverlayCopier.emitComputeToMainTargetBarriers(
                cmd,
                mainColorImg,
                mainDepthImg,
                resolveDepthAspectMask(mainTarget.getDepthTexture()));
    }

    static int resolveDepthAspectMask(GpuTexture depthTexture) {
        return VK10.VK_IMAGE_ASPECT_DEPTH_BIT
                | (depthTexture != null
                                && depthTexture.getFormat() != null
                                && depthTexture.getFormat().hasStencilAspect()
                        ? VK10.VK_IMAGE_ASPECT_STENCIL_BIT
                        : 0);
    }

    /**
     * @return {@code true} when a direct-write LDR target is cached and ready.
     */
    public boolean hasDirectLdrTarget() {
        return directDepthStorageSupported && cachedDirectLdrTarget != null;
    }

    /** Configures whether host {@code R32_SFLOAT} textures support {@code STORAGE_IMAGE_BIT}. */
    public void setDirectDepthStorageSupported(boolean supported) {
        this.directDepthStorageSupported = supported;
    }

    /** Acquires direct-write LDR target or falls back to internal VMA targets. */
    public ComputeOutputTarget acquireComputeOutputTarget(
            boolean requiresHdrSceneColor,
            ViewportResourceSet fallbackResources,
            boolean internalImagesInitialized) {
        if (shouldUseDirectLdrWrite(
                requiresHdrSceneColor, directDepthStorageSupported, cachedDirectLdrTarget)) {
            lastAcquiredDirectWrite = true;
            return cachedDirectLdrTarget;
        }
        lastAcquiredDirectWrite = false;
        return fallbackResources.toComputeOutputTarget(
                internalImagesInitialized,
                requiresHdrSceneColor
                        ? ComputeOutputTarget.ColorPrecision.HDR_RGBA16F
                        : ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
    }

    /**
     * Copies internal VMA overlay targets into host resolve targets if direct-write was inactive.
     */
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
        RenderpearlResolveOverlayCopier.copyToHostTargets(
                cmd,
                internalColorImage,
                internalDepthImage,
                dstColor,
                dstDepth,
                width,
                height,
                copyDepth);
    }

    /** Returns the descriptor of the currently allocated host resolve targets. */
    public HostGraphicsPort.HostResolveTargetDesc activeResolveTarget() {
        long colorImg = overlayColorImageHandle();
        long colorView = overlayColorViewHandle();
        long depthImg = overlayDepthImageHandle();
        long depthView = overlayDepthViewHandle();
        if (currentWidth <= 0
                || currentHeight <= 0
                || colorImg == 0L
                || colorView == 0L
                || depthImg == 0L
                || depthView == 0L) {
            return HostGraphicsPort.HostResolveTargetDesc.EMPTY;
        }
        boolean direct = hasDirectLdrTarget();
        return new HostGraphicsPort.HostResolveTargetDesc(
                colorImg,
                colorView,
                depthImg,
                depthView,
                currentWidth,
                currentHeight,
                direct,
                direct);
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
        closePipelines();
        destroyTargets();
    }

    private void closePipelines() {
        closeQuietly(debugOverlayPipeline);
        debugOverlayPipeline = null;
        closeQuietly(shadedWriteDepthPipeline);
        shadedWriteDepthPipeline = null;
        closeQuietly(diffComparePipeline);
        diffComparePipeline = null;
        closeQuietly(handDiffComparePipeline);
        handDiffComparePipeline = null;
    }

    private void destroyTargets() {
        closeQuietly(overlayColorView);
        overlayColorView = null;
        closeQuietly(overlayColorTex);
        overlayColorTex = null;
        closeQuietly(overlayDepthView);
        overlayDepthView = null;
        closeQuietly(overlayDepthTex);
        overlayDepthTex = null;
        closeQuietly(vanillaColorView);
        vanillaColorView = null;
        closeQuietly(vanillaColorTex);
        vanillaColorTex = null;
        currentWidth = 0;
        currentHeight = 0;
        cachedDirectLdrTarget = null;
        lastAcquiredDirectWrite = false;
        targetState.reset();
        retiredTargets.close();
    }
}
