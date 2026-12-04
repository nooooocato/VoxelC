package dev.voxelc.adapter.dynamic;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.SamplerCache;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.voxelc.adapter.mixin.RenderSetupAccessor;
import dev.voxelc.adapter.mixin.RenderTypeAccessor;
import dev.voxelc.adapter.port.DynamicSubmissionPort;
import dev.voxelc.adapter.render.VoxelCRegistrySync;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.material.BindlessTextureRegistry;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.feature.FeatureRenderer;
import net.minecraft.client.renderer.feature.FlameFeatureRenderer;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.feature.ShadowFeatureRenderer;
import net.minecraft.client.renderer.feature.TextFeatureRenderer;
import net.minecraft.client.renderer.rendertype.LayeringTransform;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.Identifier;

/**
 * Coordinates Minecraft 26.3 Stream 2 dynamic geometry capture from {@code RenderTypeFeatureRenderer}
 * (entities, mobs, block entities, dropped/held items, flames, shadows, moving blocks) and
 * {@code QuadParticleFeatureRenderer} (all quad particles) with zero entity/block ID hardcoding.
 *
 * <p>Kept strictly outside Mixin classes so Mixins declare zero non-private static methods.
 */
public final class Stream2FeatureCapture {

    /**
     * Pure classification of a dynamic batch's shading &amp; rasterization parameters derived
     * directly from {@link RenderPipeline} and {@link PreparedRenderType} texture bindings.
     */
    public record BatchConfig(
            int renderLayer,
            int alphaCutoffMode,
            boolean doubleSided,
            boolean disableDirShade,
            boolean forceFullBright,
            int textureSlot,
            int depthBiasTier
    ) {
    }

    /** Active Stream 2 collection phase. */
    private enum CapturePhase {
        NONE,
        WORLD_3D,
        FIRST_PERSON_HAND
    }

    /** Sub-range of {@link dev.voxelc.core.arena.DynamicQuadRingBuffer} captured during hand rendering. */
    public record HandCaptureRange(int quadOffset, int quadCount) {
        /** Empty hand capture range. */
        public static final HandCaptureRange EMPTY = new HandCaptureRange(0, 0);
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    private static volatile VoxelCRegistrySync activeSync;
    private static volatile CapturePhase capturePhase = CapturePhase.NONE;
    private static volatile boolean suppressVanillaDraws;
    private static volatile int handStartQuadOffset;
    private static volatile long lastWorldBeginFrameIndex = -1L;
    private static final List<MinecraftDynamicVertexConsumer> consumerPool = new ArrayList<>();
    private static final Map<RenderType, MinecraftDynamicVertexConsumer> activeByRenderType = new IdentityHashMap<>();
    private static final Map<RenderType, BatchConfig> renderTypeConfigCache = new IdentityHashMap<>();
    private static final Set<String> loggedPipelineDecisions = new HashSet<>();
    private static final BatchConfig UNSUPPORTED_RENDER_TYPE = new BatchConfig(-1, 0, false, false, false, -1, 0);
    private static long cachedBindlessGeneration = -1L;
    private static MinecraftDynamicVertexConsumer particleConsumer;
    private static int usedConsumersThisFrame;

    private Stream2FeatureCapture() {
    }

    /**
     * Opens the per-frame Stream 2 3D world capture window (called at {@code LevelRenderer.render} HEAD).
     *
     * @param sync            active registry sync owning {@code DynamicQuadRingBuffer} and bindless registry
     * @param frameIndex      monotonic frame index
     * @param suppressVanilla {@code true} to skip vanilla draws for captured quads; {@code false} to tee
     */
    public static void beginFrame(VoxelCRegistrySync sync, long frameIndex, boolean suppressVanilla) {
        if (sync == null || !sync.isBindlessBackendAttached()) {
            capturePhase = CapturePhase.NONE;
            suppressVanillaDraws = false;
            return;
        }
        syncCachesAndResetConsumers(sync);
        suppressVanillaDraws = suppressVanilla;
        activeByRenderType.clear();
        usedConsumersThisFrame = 0;
        handStartQuadOffset = 0;
        sync.beginDynamicFrame(frameIndex);
        lastWorldBeginFrameIndex = frameIndex;
        capturePhase = CapturePhase.WORLD_3D;
    }

    /**
     * Opens the post-world First-Person Hand capture sub-window in {@code GameRenderer.renderItemInHand}
     * without clearing world Stream 2 quads recorded earlier in the same frame. Refuses to open if
     * {@link #beginFrame} did not run for the same {@code frameIndex}.
     */
    public static int beginHandFrame(VoxelCRegistrySync sync, long frameIndex, boolean suppressVanilla) {
        if (sync == null || !sync.isBindlessBackendAttached() || particleConsumer == null
                || activeSync != sync || lastWorldBeginFrameIndex != frameIndex) {
            capturePhase = CapturePhase.NONE;
            suppressVanillaDraws = false;
            return 0;
        }
        syncCachesAndResetConsumers(sync);
        suppressVanillaDraws = suppressVanilla;
        activeByRenderType.clear();
        usedConsumersThisFrame = 0;
        handStartQuadOffset = sync.beginFirstPersonHand();
        capturePhase = CapturePhase.FIRST_PERSON_HAND;
        return handStartQuadOffset;
    }

    private static void syncCachesAndResetConsumers(VoxelCRegistrySync sync) {
        if (activeSync != sync || sync.bindlessGeneration() != cachedBindlessGeneration) {
            if (activeSync != sync) {
                consumerPool.clear();
                particleConsumer = null;
            }
            renderTypeConfigCache.clear();
            cachedBindlessGeneration = sync.bindlessGeneration();
        }
        activeSync = sync;
        if (particleConsumer == null) {
            particleConsumer = new MinecraftDynamicVertexConsumer(sync.dynamicQuadRing());
        }
    }

    /**
     * Flushes trailing buffered vertices and closes the active capture window before GPU execution.
     */
    public static void finishCaptureForFrame() {
        capturePhase = CapturePhase.NONE;
        flushAndResetActiveConsumers();
    }

    /**
     * Flushes trailing hand vertices, uploads {@code [offset .. offset + count)} to the GPU ring,
     * and closes the hand capture window so {@code ScreenEffectRenderer} afterward runs untouched.
     */
    public static HandCaptureRange finishHandCaptureAndUpload() {
        if (capturePhase != CapturePhase.FIRST_PERSON_HAND) {
            return HandCaptureRange.EMPTY;
        }
        capturePhase = CapturePhase.NONE;
        flushAndResetActiveConsumers();
        VoxelCRegistrySync sync = activeSync;
        if (sync == null) {
            return HandCaptureRange.EMPTY;
        }
        int start = handStartQuadOffset;
        sync.endFirstPersonHandAndUpload(start);
        int count = Math.max(0, sync.dynamicQuadRing().quadCount() - start);
        return new HandCaptureRange(start, count);
    }

    private static void flushAndResetActiveConsumers() {
        for (int i = 0; i < usedConsumersThisFrame && i < consumerPool.size(); i++) {
            consumerPool.get(i).endFrame();
        }
        activeByRenderType.clear();
        usedConsumersThisFrame = 0;
        if (particleConsumer != null) {
            particleConsumer.endFrame();
        }
    }

    /** Invalidates cached {@link RenderType} classifications (e.g. on world switch or resource reload). */
    public static void invalidateRenderTypeCache() {
        renderTypeConfigCache.clear();
        loggedPipelineDecisions.clear();
        cachedBindlessGeneration = -1L;
    }

    /** Resets cached consumer state on renderer teardown. */
    public static void reset() {
        finishCaptureForFrame();
        activeSync = null;
        consumerPool.clear();
        invalidateRenderTypeCache();
        particleConsumer = null;
        suppressVanillaDraws = false;
        handStartQuadOffset = 0;
        lastWorldBeginFrameIndex = -1L;
    }

    /** @return {@code true} if Stream 2 capture is currently active inside 3D world or hand rendering. */
    public static boolean isCaptureActive() {
        return capturePhase != CapturePhase.NONE && activeSync != null && particleConsumer != null;
    }

    /** @return {@code true} when captured Stream 2 draws should suppress vanilla rendering. */
    public static boolean shouldSuppressVanillaDraws() {
        return capturePhase != CapturePhase.NONE && suppressVanillaDraws;
    }

    /**
     * Attempts to intercept a {@code RenderTypeFeatureRenderer.getVertexBuilder(RenderType)} call
     * when vanilla suppression is active (no vanilla delegate allocated).
     *
     * @param renderer   calling {@link FeatureRenderer}
     * @param renderType requested {@link RenderType}
     * @return VoxelC {@link VertexConsumer} if captured &amp; suppressed, or {@code null} to let vanilla run
     */
    public static VertexConsumer tryCaptureSuppressed(FeatureRenderer<?> renderer, RenderType renderType) {
        if (!isCaptureActive() || !suppressVanillaDraws) {
            return null;
        }
        BatchConfig config = classifyRenderType(renderer, renderType);
        if (config == null) {
            return null;
        }
        return acquireConsumerForRenderType(renderType, config, null);
    }

    /**
     * Wraps a vanilla {@link VertexConsumer} in tee mode (when {@code suppressVanillaDraws == false},
     * e.g. {@code F10} Diff Heatmap or overlay modes) so both Vanilla and VoxelC receive vertices.
     *
     * @param renderer        calling {@link FeatureRenderer}
     * @param renderType      requested {@link RenderType}
     * @param vanillaDelegate vanilla vertex consumer returned by {@code RenderTypeFeatureRenderer}
     * @return tee consumer if captured, or {@code vanillaDelegate} untouched
     */
    public static VertexConsumer wrapTeeIfActive(
            FeatureRenderer<?> renderer,
            RenderType renderType,
            VertexConsumer vanillaDelegate) {
        if (!isCaptureActive() || suppressVanillaDraws || vanillaDelegate == null) {
            return vanillaDelegate;
        }
        BatchConfig config = classifyRenderType(renderer, renderType);
        if (config == null) {
            return vanillaDelegate;
        }
        return acquireConsumerForRenderType(renderType, config, vanillaDelegate);
    }

    private static MinecraftDynamicVertexConsumer acquireConsumerForRenderType(
            RenderType renderType,
            BatchConfig config,
            VertexConsumer vanillaDelegate) {
        MinecraftDynamicVertexConsumer consumer = activeByRenderType.get(renderType);
        if (consumer == null) {
            if (usedConsumersThisFrame < consumerPool.size()) {
                consumer = consumerPool.get(usedConsumersThisFrame);
            } else {
                consumer = new MinecraftDynamicVertexConsumer(activeSync.dynamicQuadRing());
                consumerPool.add(consumer);
            }
            usedConsumersThisFrame++;
            activeByRenderType.put(renderType, consumer);
        }
        return consumer.beginBatch(
                config.renderLayer(),
                config.alphaCutoffMode(),
                config.doubleSided(),
                config.disableDirShade(),
                config.textureSlot(),
                config.depthBiasTier(),
                0,
                config.forceFullBright(),
                vanillaDelegate);
    }

    /**
     * Flushes any trailing buffered vertex across all active consumers at the end of a
     * {@code RenderTypeFeatureRenderer.prepareGroup}.
     */
    public static void flushCurrentBatch() {
        for (int i = 0; i < usedConsumersThisFrame && i < consumerPool.size(); i++) {
            consumerPool.get(i).flushPendingVertex();
        }
    }

    /**
     * Captures all particle quad layers from {@code QuadParticleFeatureRenderer.prepareGroup}.
     *
     * @param submits submitted particle groups for the current phase
     * @return {@code true} if all non-empty particle layers were captured and vanilla should be suppressed
     */
    public static boolean captureParticles(List<QuadParticleFeatureRenderer.Submit> submits) {
        if (capturePhase != CapturePhase.WORLD_3D || activeSync == null || particleConsumer == null
                || submits == null || submits.isEmpty()) {
            return false;
        }
        VoxelCRegistrySync sync = activeSync;
        if (!sync.dynamicCollectionController().shouldIntercept(DynamicSubmissionPort.Category.PARTICLE)) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getTextureManager() == null) {
            return false;
        }
        boolean capturedAny = false;
        boolean missedAnyLayer = false;
        for (QuadParticleFeatureRenderer.Submit submit : submits) {
            if (submit == null) {
                continue;
            }
            QuadParticleRenderState state = submit.particles();
            if (state == null || state.isEmpty()) {
                continue;
            }
            for (SingleQuadParticle.Layer layer : state.layers()) {
                if (layer == null || layer.translucent() != submit.translucent()) {
                    continue;
                }
                int texSlot = resolveTextureIdentifierSlot(mc, sync, layer.textureAtlasLocation());
                if (texSlot < 0) {
                    missedAnyLayer = true;
                    continue;
                }
                int renderLayer = layer.translucent()
                        ? GeneralQuadLayout.LAYER_TRANSLUCENT
                        : GeneralQuadLayout.LAYER_CUTOUT;
                // MC 26.3 particle.fsh unconditionally discards fragments with alpha < 0.1.
                int cutoffMode = GeneralQuadLayout.ALPHA_CUTOFF_0_1;
                particleConsumer.beginBatch(
                        renderLayer,
                        cutoffMode,
                        true,  // particles are camera-facing billboards
                        true,  // particles do not apply entity dual-light directional shading
                        texSlot,
                        0,
                        0,
                        null);
                state.buildLayer(layer, particleConsumer);
                particleConsumer.flushPendingVertex();
                capturedAny = true;
            }
        }
        return capturedAny && !missedAnyLayer && suppressVanillaDraws;
    }

    /**
     * Classifies a Minecraft 26.3 {@link RenderType} purely from its {@link RenderPipeline} state
     * and {@code Sampler0} texture binding, returning {@code null} for unsupported topologies
     * (lines, triangles, outlines, depth-only masks, or text).
     */
    static BatchConfig classifyRenderType(FeatureRenderer<?> renderer, RenderType renderType) {
        if (renderType == null || renderer instanceof TextFeatureRenderer) {
            return null;
        }
        VoxelCRegistrySync sync = activeSync;
        DynamicSubmissionPort.Category category = capturePhase == CapturePhase.FIRST_PERSON_HAND
                ? DynamicSubmissionPort.Category.FIRST_PERSON_HAND
                : DynamicSubmissionPort.Category.ENTITY;
        if (sync == null || !sync.dynamicCollectionController().shouldIntercept(category)) {
            return null;
        }
        if (sync.bindlessGeneration() != cachedBindlessGeneration) {
            renderTypeConfigCache.clear();
            cachedBindlessGeneration = sync.bindlessGeneration();
        }
        boolean rendererSpecificOverride = (renderer instanceof FlameFeatureRenderer)
                || (renderer instanceof ShadowFeatureRenderer);
        BatchConfig cached = renderTypeConfigCache.get(renderType);
        if (cached != null && !rendererSpecificOverride) {
            return cached == UNSUPPORTED_RENDER_TYPE ? null : cached;
        }
        BatchConfig computed = computeRenderTypeConfig(sync, renderer, renderType);
        if (!rendererSpecificOverride) {
            renderTypeConfigCache.put(renderType, computed != null ? computed : UNSUPPORTED_RENDER_TYPE);
        }
        return computed;
    }

    private static BatchConfig computeRenderTypeConfig(
            VoxelCRegistrySync sync, FeatureRenderer<?> renderer, RenderType renderType) {
        if (renderType.isOutline()) {
            logPipelineDecisionOnce(renderer, renderType, "REJECTED(outline)", null);
            return null;
        }
        RenderPipeline pipeline = renderType.pipeline();
        if (pipeline == null || pipeline.getPrimitiveTopology() != PrimitiveTopology.QUADS) {
            logPipelineDecisionOnce(renderer, renderType, "REJECTED(topology="
                    + (pipeline != null ? pipeline.getPrimitiveTopology() : "null") + ")", null);
            return null;
        }
        List<VertexFormat> vertexFormats = pipeline.getVertexFormatBindings();
        if (vertexFormats == null || vertexFormats.isEmpty()
                || vertexFormats.getFirst() == null
                || !vertexFormats.getFirst().contains(DefaultVertexFormat.UV0_SEMANTIC_NAME)) {
            // Keep procedural / non-UV shaders (e.g. End Portal, End Gateway, untextured effects) on vanilla.
            logPipelineDecisionOnce(renderer, renderType, "REJECTED(noUV0)", null);
            return null;
        }
        List<ColorTargetState> targets = pipeline.getColorTargetStates();
        if (targets == null || targets.isEmpty()) {
            logPipelineDecisionOnce(renderer, renderType, "REJECTED(noColorTarget)", null);
            return null;
        }
        ColorTargetState primaryTarget = targets.getFirst();
        if (primaryTarget == null || primaryTarget.writeMask() == ColorTargetState.WRITE_NONE) {
            logPipelineDecisionOnce(renderer, renderType, "REJECTED(writeNone)", null);
            return null;
        }
        BlendFunction blendFn = primaryTarget.blendFunction().orElse(null);
        boolean blended = renderType.hasBlending() || blendFn != null;
        if (blended && blendFn != null && !BlendFunction.TRANSLUCENT.equals(blendFn)) {
            // Keep additive / glint / lightning / custom blend pipelines on vanilla.
            logPipelineDecisionOnce(renderer, renderType, "REJECTED(blend=" + blendFn + ")", null);
            return null;
        }

        net.minecraft.client.renderer.ShaderDefines defines = pipeline.getShaderDefines();
        Set<String> defineFlags = defines != null ? defines.flags() : Set.of();
        Map<String, String> defineValues = defines != null ? defines.values() : Map.of();
        if (defineFlags.contains("DISSOLVE")
                || defineFlags.contains("APPLY_TEXTURE_MATRIX")
                || defineFlags.contains("GLINT")) {
            // Keep animated UV-matrix glint/swirl and multi-texture dissolve effects on vanilla.
            logPipelineDecisionOnce(renderer, renderType, "REJECTED(defines=" + defineFlags + ")", null);
            return null;
        }

        int texSlot = resolveRenderTypeSampler0Slot(sync, renderType);
        if (texSlot < 0) {
            logPipelineDecisionOnce(renderer, renderType, "REJECTED(sampler0=-1)", null);
            return null;
        }

        String cutoutValue = defineValues.get("ALPHA_CUTOUT");
        boolean hasAlphaCutout = cutoutValue != null || defineFlags.contains("ALPHA_CUTOUT");
        int cutoutModeForDefines = resolveAlphaCutoffMode(cutoutValue);

        int renderLayer;
        int alphaCutoffMode;
        if (blended) {
            renderLayer = GeneralQuadLayout.LAYER_TRANSLUCENT;
            alphaCutoffMode = hasAlphaCutout
                    ? cutoutModeForDefines
                    : GeneralQuadLayout.ALPHA_CUTOFF_NONE;
        } else if (hasAlphaCutout) {
            renderLayer = GeneralQuadLayout.LAYER_CUTOUT;
            alphaCutoffMode = cutoutModeForDefines;
        } else {
            renderLayer = GeneralQuadLayout.LAYER_OPAQUE;
            alphaCutoffMode = GeneralQuadLayout.ALPHA_CUTOFF_NONE;
        }

        boolean doubleSided = !pipeline.isCull();
        boolean emissive = (renderer instanceof FlameFeatureRenderer)
                || defineFlags.contains("EMISSIVE")
                || defineValues.containsKey("EMISSIVE");
        boolean hasNormalAttribute = vertexFormats.getFirst().contains(DefaultVertexFormat.NORMAL_SEMANTIC_NAME);
        boolean hasLightingBindGroup = pipeline.getBindGroupLayouts()
                .contains(net.minecraft.client.renderer.BindGroupLayouts.LIGHTING);
        boolean disableDirShade = shouldDisableDirectionalShading(
                emissive, defineFlags, hasNormalAttribute, hasLightingBindGroup);
        DepthStencilState depthState = pipeline.getDepthStencilState();
        RenderSetup setup = ((RenderTypeAccessor) (Object) renderType).voxelc$getState();
        LayeringTransform layering = setup != null
                ? ((RenderSetupAccessor) (Object) setup).voxelc$getLayeringTransform()
                : LayeringTransform.NO_LAYERING;
        boolean hasLayeringOffset = layering != null && layering != LayeringTransform.NO_LAYERING;
        boolean hasPolygonOffset = depthState != null
                && (depthState.depthBiasConstant() != 0.0f || depthState.depthBiasScaleFactor() != 0.0f);
        boolean isDecalNoDepthWrite = blended && depthState != null && !depthState.writeDepth();
        int depthBiasTier;
        if (renderer instanceof ShadowFeatureRenderer || hasLayeringOffset) {
            depthBiasTier = 2;
        } else if (hasPolygonOffset || isDecalNoDepthWrite) {
            depthBiasTier = 1;
        } else {
            depthBiasTier = 0;
        }

        BatchConfig cfg = new BatchConfig(
                renderLayer,
                alphaCutoffMode,
                doubleSided,
                disableDirShade,
                emissive,
                texSlot,
                depthBiasTier);
        logPipelineDecisionOnce(renderer, renderType, "CAPTURED", cfg);
        return cfg;
    }

    private static void logPipelineDecisionOnce(
            FeatureRenderer<?> renderer, RenderType renderType, String decision, BatchConfig cfg) {
        String rendererName = renderer != null ? renderer.getClass().getSimpleName() : "null";
        RenderPipeline pipeline = renderType != null ? renderType.pipeline() : null;
        String pipeLoc = pipeline != null && pipeline.getLocation() != null
                ? pipeline.getLocation().toString() : "null";
        String key = capturePhase.name() + "|" + rendererName + "|" + pipeLoc + "|" + decision;
        if (loggedPipelineDecisions.add(key)) {
            if (cfg != null) {
                LOGGER.info(
                        "VoxelC Stream 2 [{}] {} + {} -> CAPTURED (layer={}, cutoff={}, doubleSided={}, slot={}, bias={}).",
                        capturePhase.name(), rendererName, pipeLoc,
                        cfg.renderLayer(), cfg.alphaCutoffMode(), cfg.doubleSided(),
                        cfg.textureSlot(), cfg.depthBiasTier());
            } else {
                LOGGER.info(
                        "VoxelC Stream 2 [{}] {} + {} -> {}.",
                        capturePhase.name(), rendererName, pipeLoc, decision);
            }
        }
    }

    static boolean shouldDisableDirectionalShading(
            boolean emissive,
            Set<String> defineFlags,
            boolean hasNormalAttribute,
            boolean hasLightingBindGroup) {
        return emissive
                || (defineFlags != null && defineFlags.contains("NO_CARDINAL_LIGHTING"))
                || !hasNormalAttribute
                || !hasLightingBindGroup;
    }

    private static int resolveAlphaCutoffMode(String cutoutValue) {
        if (cutoutValue != null) {
            try {
                float threshold = Float.parseFloat(cutoutValue);
                if (threshold >= 0.45f) {
                    return GeneralQuadLayout.ALPHA_CUTOFF_0_5;
                }
            } catch (NumberFormatException ignored) {
                // Fall back to standard entity cutout threshold 0.1.
            }
        }
        return GeneralQuadLayout.ALPHA_CUTOFF_0_1;
    }

    private static int resolveRenderTypeSampler0Slot(VoxelCRegistrySync sync, RenderType renderType) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getTextureManager() == null || mc.gameRenderer == null) {
            return -1;
        }
        RenderSetup setup = ((RenderTypeAccessor) (Object) renderType).voxelc$getState();
        SamplerCache samplerCache = RenderSystem.getSamplerCache();
        GpuTextureView lightmapView = mc.gameRenderer.levelLightmap();
        OverlayTexture overlayTex = mc.gameRenderer.overlayTexture();
        GpuTextureView overlayView = overlayTex != null ? overlayTex.getTextureView() : null;
        if (setup == null || samplerCache == null || lightmapView == null || overlayView == null) {
            return -1;
        }
        List<PreparedRenderType.Texture> prepared = setup.prepareTextures(
                mc.getTextureManager(),
                samplerCache,
                overlayView,
                lightmapView);
        if (prepared == null || prepared.isEmpty()) {
            return -1;
        }
        List<DynamicTextureResolver.SamplerBinding> bindings = new ArrayList<>(prepared.size());
        boolean foundSampler0 = false;
        for (PreparedRenderType.Texture tex : prepared) {
            if (tex == null || tex.name() == null) {
                continue;
            }
            long viewHandle = tex.textureView() instanceof VulkanGpuTextureView vkView ? vkView.vkImageView() : 0L;
            long samplerHandle = tex.sampler() instanceof VulkanGpuSampler vkSampler ? vkSampler.vkSampler() : 0L;
            if (DynamicTextureResolver.SAMPLER_0_NAME.equals(tex.name())) {
                if (viewHandle == 0L || samplerHandle == 0L) {
                    return -1;
                }
                foundSampler0 = true;
            }
            String key = tex.name() + "@" + Long.toHexString(viewHandle) + ":" + Long.toHexString(samplerHandle);
            bindings.add(new DynamicTextureResolver.SamplerBinding(tex.name(), key, viewHandle, samplerHandle));
        }
        if (!foundSampler0) {
            return -1;
        }
        return sync.dynamicTextureResolver().resolveSampler0Slot(bindings);
    }

    private static int resolveTextureIdentifierSlot(Minecraft mc, VoxelCRegistrySync sync, Identifier location) {
        if (location == null) {
            return -1;
        }
        AbstractTexture texture = mc.getTextureManager().getTexture(location);
        if (texture == null) {
            return -1;
        }
        GpuTextureView view = texture.getTextureView();
        GpuSampler sampler = texture.getSampler();
        long viewHandle = view instanceof VulkanGpuTextureView vkView ? vkView.vkImageView() : 0L;
        long samplerHandle = sampler instanceof VulkanGpuSampler vkSampler ? vkSampler.vkSampler() : 0L;
        if (viewHandle == 0L || samplerHandle == 0L) {
            return -1;
        }
        return sync.bindlessTextureRegistry().registerOrUpdate(location.toString(), viewHandle, samplerHandle);
    }
}
