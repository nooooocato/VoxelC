package dev.voxelc.adapter.dynamic;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.SamplerCache;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import dev.voxelc.adapter.backend.vulkan.RenderpearlHandleUnwrapper;
import dev.voxelc.adapter.mixin.accessor.RenderSetupAccessor;
import dev.voxelc.adapter.mixin.accessor.RenderTypeAccessor;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.feature.FeatureRenderer;
import net.minecraft.client.renderer.feature.FlameFeatureRenderer;
import net.minecraft.client.renderer.feature.ShadowFeatureRenderer;
import net.minecraft.client.renderer.feature.TextFeatureRenderer;
import net.minecraft.client.renderer.rendertype.LayeringTransform;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Classifies Minecraft 26.3 {@link RenderType} pipelines and renderer overrides into immutable
 * {@link BatchConfig} descriptors with zero-allocation per-frame {@code (RenderType,
 * RendererOverrideKind)} caching so entity shadows and flames never re-allocate temporary texture
 * lists or log keys.
 */
public final class Stream2PipelineClassifier {

    /**
     * Pure classification of a dynamic batch's shading &amp; rasterization parameters derived
     * directly from {@link RenderPipeline} and {@link PreparedRenderType} texture bindings.
     *
     * @param renderLayer target Stream 2 render layer ({@code LAYER_OPAQUE / CUTOUT / TRANSLUCENT})
     * @param alphaCutoffMode encoded alpha test cutoff mode
     * @param doubleSided whether back-face culling is disabled
     * @param disableDirShade whether cardinal directional lighting is bypassed
     * @param forceFullBright whether lightmap sampling is overridden to full brightness
     * @param textureSlot bound bindless {@code Sampler0} texture slot
     * @param depthBiasTier layering / polygon-offset depth bias tier
     */
    public record BatchConfig(
            int renderLayer,
            int alphaCutoffMode,
            boolean doubleSided,
            boolean disableDirShade,
            boolean forceFullBright,
            int textureSlot,
            int depthBiasTier) {}

    /**
     * Renderer-specific pipeline override kind keyed alongside {@link RenderType} for zero-alloc
     * lookup.
     */
    public enum RendererOverrideKind {
        DEFAULT,
        FLAME,
        SHADOW;

        /** Resolves the override kind for a calling {@link FeatureRenderer}. */
        public static RendererOverrideKind of(FeatureRenderer<?> renderer) {
            if (renderer instanceof FlameFeatureRenderer) {
                return FLAME;
            }
            if (renderer instanceof ShadowFeatureRenderer) {
                return SHADOW;
            }
            return DEFAULT;
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    private static final BatchConfig UNSUPPORTED_RENDER_TYPE =
            new BatchConfig(-1, 0, false, false, false, -1, 0);

    @SuppressWarnings("unchecked")
    private final IdentityHashMap<RenderType, BatchConfig>[] cachesByKind =
            new IdentityHashMap[RendererOverrideKind.values().length];

    private final Set<String> loggedPipelineDecisions = new HashSet<>();
    private long cachedBindlessGeneration = -1L;

    /** Creates an empty classifier with per-override identity caches. */
    public Stream2PipelineClassifier() {
        for (int i = 0; i < cachesByKind.length; i++) {
            cachesByKind[i] = new IdentityHashMap<>();
        }
    }

    /**
     * Classifies {@code renderType} for {@code renderer}, hitting zero-alloc cache across frames.
     */
    public BatchConfig classify(
            DynamicCaptureRegistry sync,
            DynamicCategory category,
            FeatureRenderer<?> renderer,
            RenderType renderType,
            String phaseName) {
        if (renderType == null || renderer instanceof TextFeatureRenderer) {
            return null;
        }
        if (sync == null || !sync.dynamicCollectionController().shouldIntercept(category)) {
            return null;
        }
        RendererOverrideKind kind = RendererOverrideKind.of(renderer);
        return classifyCached(
                sync.bindlessGeneration(),
                kind,
                renderType,
                rt -> computeRenderTypeConfig(sync, renderer, rt, phaseName));
    }

    /**
     * Looks up or populates the {@code (RenderType, RendererOverrideKind)} cache, invalidating
     * cleanly whenever {@code bindlessGeneration} advances.
     */
    BatchConfig classifyCached(
            long bindlessGeneration,
            RendererOverrideKind overrideKind,
            RenderType renderType,
            Function<RenderType, BatchConfig> computer) {
        Objects.requireNonNull(overrideKind, "overrideKind");
        Objects.requireNonNull(renderType, "renderType");
        Objects.requireNonNull(computer, "computer");
        if (bindlessGeneration != cachedBindlessGeneration) {
            clearCachesOnly();
            cachedBindlessGeneration = bindlessGeneration;
        }
        IdentityHashMap<RenderType, BatchConfig> map = cachesByKind[overrideKind.ordinal()];
        BatchConfig cached = map.get(renderType);
        if (cached != null) {
            return cached == UNSUPPORTED_RENDER_TYPE ? null : cached;
        }
        BatchConfig computed = computer.apply(renderType);
        map.put(renderType, computed != null ? computed : UNSUPPORTED_RENDER_TYPE);
        return computed;
    }

    /**
     * Clears all cached classifications and decision logs (e.g. on world switch or resource
     * reload).
     */
    public void invalidateCache() {
        clearCachesOnly();
        loggedPipelineDecisions.clear();
        cachedBindlessGeneration = -1L;
    }

    private void clearCachesOnly() {
        for (IdentityHashMap<RenderType, BatchConfig> map : cachesByKind) {
            map.clear();
        }
    }

    private BatchConfig computeRenderTypeConfig(
            DynamicCaptureRegistry sync,
            FeatureRenderer<?> renderer,
            RenderType renderType,
            String phaseName) {
        if (renderType.isOutline()) {
            logPipelineDecisionOnce(phaseName, renderer, renderType, "REJECTED(outline)", null);
            return null;
        }
        RenderPipeline pipeline = renderType.pipeline();
        if (pipeline == null || pipeline.getPrimitiveTopology() != PrimitiveTopology.QUADS) {
            logPipelineDecisionOnce(
                    phaseName,
                    renderer,
                    renderType,
                    "REJECTED(topology="
                            + (pipeline != null ? pipeline.getPrimitiveTopology() : "null")
                            + ")",
                    null);
            return null;
        }
        List<VertexFormat> vertexFormats = pipeline.getVertexFormatBindings();
        if (vertexFormats == null
                || vertexFormats.isEmpty()
                || vertexFormats.getFirst() == null
                || !vertexFormats.getFirst().contains(DefaultVertexFormat.UV0_SEMANTIC_NAME)) {
            logPipelineDecisionOnce(phaseName, renderer, renderType, "REJECTED(noUV0)", null);
            return null;
        }
        List<ColorTargetState> targets = pipeline.getColorTargetStates();
        if (targets == null || targets.isEmpty()) {
            logPipelineDecisionOnce(
                    phaseName, renderer, renderType, "REJECTED(noColorTarget)", null);
            return null;
        }
        ColorTargetState primaryTarget = targets.getFirst();
        if (primaryTarget == null || primaryTarget.writeMask() == ColorTargetState.WRITE_NONE) {
            logPipelineDecisionOnce(phaseName, renderer, renderType, "REJECTED(writeNone)", null);
            return null;
        }
        BlendFunction blendFn = primaryTarget.blendFunction().orElse(null);
        boolean blended = renderType.hasBlending() || blendFn != null;
        if (blended && blendFn != null && !BlendFunction.TRANSLUCENT.equals(blendFn)) {
            logPipelineDecisionOnce(
                    phaseName, renderer, renderType, "REJECTED(blend=" + blendFn + ")", null);
            return null;
        }

        ShaderDefines defines = pipeline.getShaderDefines();
        Set<String> defineFlags = defines != null ? defines.flags() : Set.of();
        Map<String, String> defineValues = defines != null ? defines.values() : Map.of();
        if (defineFlags.contains("DISSOLVE")
                || defineFlags.contains("APPLY_TEXTURE_MATRIX")
                || defineFlags.contains("GLINT")) {
            logPipelineDecisionOnce(
                    phaseName, renderer, renderType, "REJECTED(defines=" + defineFlags + ")", null);
            return null;
        }

        int texSlot = resolveRenderTypeSampler0Slot(sync, renderType);
        if (texSlot < 0) {
            logPipelineDecisionOnce(phaseName, renderer, renderType, "REJECTED(sampler0=-1)", null);
            return null;
        }

        String cutoutValue = defineValues.get("ALPHA_CUTOUT");
        boolean hasAlphaCutout = cutoutValue != null || defineFlags.contains("ALPHA_CUTOUT");
        int cutoutModeForDefines = resolveAlphaCutoffMode(cutoutValue);

        int renderLayer;
        int alphaCutoffMode;
        if (blended) {
            renderLayer = GeneralQuadLayout.LAYER_TRANSLUCENT;
            alphaCutoffMode =
                    hasAlphaCutout ? cutoutModeForDefines : GeneralQuadLayout.ALPHA_CUTOFF_NONE;
        } else if (hasAlphaCutout) {
            renderLayer = GeneralQuadLayout.LAYER_CUTOUT;
            alphaCutoffMode = cutoutModeForDefines;
        } else {
            renderLayer = GeneralQuadLayout.LAYER_OPAQUE;
            alphaCutoffMode = GeneralQuadLayout.ALPHA_CUTOFF_NONE;
        }

        boolean doubleSided = !pipeline.isCull();
        boolean emissive =
                (renderer instanceof FlameFeatureRenderer)
                        || defineFlags.contains("EMISSIVE")
                        || defineValues.containsKey("EMISSIVE");
        boolean hasNormalAttribute =
                vertexFormats.getFirst().contains(DefaultVertexFormat.NORMAL_SEMANTIC_NAME);
        boolean hasLightingBindGroup =
                pipeline.getBindGroupLayouts().contains(BindGroupLayouts.LIGHTING);
        boolean disableDirShade =
                shouldDisableDirectionalShading(
                        emissive, defineFlags, hasNormalAttribute, hasLightingBindGroup);
        DepthStencilState depthState = pipeline.getDepthStencilState();
        RenderSetup setup = ((RenderTypeAccessor) (Object) renderType).voxelc$getState();
        LayeringTransform layering =
                setup != null
                        ? ((RenderSetupAccessor) (Object) setup).voxelc$getLayeringTransform()
                        : LayeringTransform.NO_LAYERING;
        boolean hasLayeringOffset = layering != null && layering != LayeringTransform.NO_LAYERING;
        boolean hasPolygonOffset =
                depthState != null
                        && (depthState.depthBiasConstant() != 0.0f
                                || depthState.depthBiasScaleFactor() != 0.0f);
        int depthBiasTier =
                resolveDepthBiasTier(
                        renderer instanceof ShadowFeatureRenderer,
                        hasLayeringOffset,
                        hasPolygonOffset,
                        blended);

        BatchConfig cfg =
                new BatchConfig(
                        renderLayer,
                        alphaCutoffMode,
                        doubleSided,
                        disableDirShade,
                        emissive,
                        texSlot,
                        depthBiasTier);
        logPipelineDecisionOnce(phaseName, renderer, renderType, "CAPTURED", cfg);
        return cfg;
    }

    /**
     * Resolves the Stream 2 depth-bias tier for a dynamic batch:
     *
     * <ul>
     *   <li>{@code 2}: ground shadows and explicit {@link LayeringTransform} overlays.
     *   <li>{@code 1}: polygon-offset decals and blended ({@code LAYER_TRANSLUCENT}) entity
     *       overlays such as {@code HorseMarkingLayer} ({@code entity_translucent}, {@code
     *       writeDepth=true}), preventing coplanar z-fighting against 24-bit quantized {@code
     *       VisBuffer64} depths.
     *   <li>{@code 0}: opaque/cutout base geometry.
     * </ul>
     */
    static int resolveDepthBiasTier(
            boolean isShadowRenderer,
            boolean hasLayeringOffset,
            boolean hasPolygonOffset,
            boolean blended) {
        if (isShadowRenderer || hasLayeringOffset) {
            return 2;
        }
        if (hasPolygonOffset || blended) {
            return 1;
        }
        return 0;
    }

    private void logPipelineDecisionOnce(
            String phaseName,
            FeatureRenderer<?> renderer,
            RenderType renderType,
            String decision,
            BatchConfig cfg) {
        String rendererName = renderer != null ? renderer.getClass().getSimpleName() : "null";
        RenderPipeline pipeline = renderType != null ? renderType.pipeline() : null;
        String pipeLoc =
                pipeline != null && pipeline.getLocation() != null
                        ? pipeline.getLocation().toString()
                        : "null";
        String key = phaseName + "|" + rendererName + "|" + pipeLoc + "|" + decision;
        if (loggedPipelineDecisions.add(key)) {
            if (cfg != null) {
                LOGGER.info(
                        "VoxelC Stream 2 [{}] {} + {} -> CAPTURED (layer={}, cutoff={}, doubleSided={}, slot={}, bias={}).",
                        phaseName,
                        rendererName,
                        pipeLoc,
                        cfg.renderLayer(),
                        cfg.alphaCutoffMode(),
                        cfg.doubleSided(),
                        cfg.textureSlot(),
                        cfg.depthBiasTier());
            } else {
                LOGGER.info(
                        "VoxelC Stream 2 [{}] {} + {} -> {}.",
                        phaseName,
                        rendererName,
                        pipeLoc,
                        decision);
            }
        }
    }

    /**
     * Returns whether {@code renderType}'s primary color target writes any color channels
     * (excluding depth-only masks such as boat {@code WATER_MASK} with {@link
     * ColorTargetState#WRITE_NONE}).
     *
     * @param renderType render type to inspect
     * @return {@code true} if the pipeline defines a primary color target with a non-zero write
     *     mask
     */
    public static boolean writesColor(RenderType renderType) {
        if (renderType == null) {
            return false;
        }
        RenderPipeline pipeline = renderType.pipeline();
        if (pipeline == null) {
            return false;
        }
        List<ColorTargetState> targets = pipeline.getColorTargetStates();
        if (targets == null || targets.isEmpty()) {
            return false;
        }
        ColorTargetState primaryTarget = targets.getFirst();
        return primaryTarget != null && primaryTarget.writeMask() != ColorTargetState.WRITE_NONE;
    }

    /**
     * Returns whether directional shading should be bypassed based on pipeline attributes and
     * defines.
     */
    public static boolean shouldDisableDirectionalShading(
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
            } catch (NumberFormatException _) {
                // Fall back to standard entity cutout threshold 0.1.
            }
        }
        return GeneralQuadLayout.ALPHA_CUTOFF_0_1;
    }

    private static int resolveRenderTypeSampler0Slot(
            DynamicCaptureRegistry sync, RenderType renderType) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getTextureManager() == null || mc.gameRenderer == null) {
            return -1;
        }
        RenderSetup setup = ((RenderTypeAccessor) (Object) renderType).voxelc$getState();
        SamplerCache samplerCache = RenderSystem.getSamplerCache();
        GpuTextureView lightmapView = mc.gameRenderer.levelLightmap();
        var overlayTex = mc.gameRenderer.overlayTexture();
        GpuTextureView overlayView = overlayTex != null ? overlayTex.getTextureView() : null;
        if (setup == null || samplerCache == null || lightmapView == null || overlayView == null) {
            return -1;
        }
        List<PreparedRenderType.Texture> prepared =
                setup.prepareTextures(
                        mc.getTextureManager(), samplerCache, overlayView, lightmapView);
        if (prepared == null || prepared.isEmpty()) {
            return -1;
        }
        List<DynamicTextureResolver.SamplerBinding> bindings = new ArrayList<>(prepared.size());
        boolean foundSampler0 = false;
        for (PreparedRenderType.Texture tex : prepared) {
            if (tex == null || tex.name() == null) {
                continue;
            }
            long viewHandle = RenderpearlHandleUnwrapper.unwrapView(tex.textureView());
            long samplerHandle = RenderpearlHandleUnwrapper.unwrapSampler(tex.sampler());
            if (DynamicTextureResolver.SAMPLER_0_NAME.equals(tex.name())) {
                if (viewHandle == 0L || samplerHandle == 0L) {
                    return -1;
                }
                foundSampler0 = true;
            }
            String key =
                    tex.name()
                            + "@"
                            + Long.toHexString(viewHandle)
                            + ":"
                            + Long.toHexString(samplerHandle);
            bindings.add(
                    new DynamicTextureResolver.SamplerBinding(
                            tex.name(), key, viewHandle, samplerHandle));
        }
        if (!foundSampler0) {
            return -1;
        }
        return sync.dynamicTextureResolver().resolveSampler0Slot(bindings);
    }
}
