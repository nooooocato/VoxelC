package dev.voxelc.adapter.backend.vulkan;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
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
import java.util.Objects;
import java.util.Optional;
import net.minecraft.resources.Identifier;

/**
 * Owns Renderpearl {@link CompiledRenderPipeline} compilation, source-change caching, and
 * teardown for {@link RenderpearlResolveBridge} so the bridge stays focused and under 600 lines.
 */
final class RenderpearlResolvePipelines implements AutoCloseable {

    private static final Identifier VERTEX_ID = Identifier.fromNamespaceAndPath("voxelc", "resolve_vertex");
    private static final Identifier FRAG_OVERLAY_ID = Identifier.fromNamespaceAndPath("voxelc", "resolve_frag_overlay");
    private static final Identifier FRAG_DEPTH_ID = Identifier.fromNamespaceAndPath("voxelc", "resolve_frag_depth");
    private static final Identifier FRAG_DIFF_ID = Identifier.fromNamespaceAndPath("voxelc", "resolve_frag_diff");

    private CompiledRenderPipeline debugOverlayPipeline;
    private CompiledRenderPipeline shadedWriteDepthPipeline;
    private CompiledRenderPipeline diffComparePipeline;
    private CompiledRenderPipeline handDiffComparePipeline;
    private String compiledVertexGlsl;
    private String compiledOverlayFragGlsl;
    private String compiledDepthFragGlsl;
    private String compiledDiffFragGlsl;

    void ensurePipelines(
            String vertexGlsl,
            String overlayFragGlsl,
            String depthFragGlsl,
            String diffFragGlsl
    ) {
        Objects.requireNonNull(vertexGlsl, "vertexGlsl");
        Objects.requireNonNull(overlayFragGlsl, "overlayFragGlsl");
        Objects.requireNonNull(depthFragGlsl, "depthFragGlsl");
        String safeDiff = diffFragGlsl != null ? diffFragGlsl : "";

        if (debugOverlayPipeline != null
                && shadedWriteDepthPipeline != null
                && (safeDiff.isEmpty() || (diffComparePipeline != null && handDiffComparePipeline != null))
                && vertexGlsl.equals(compiledVertexGlsl)
                && overlayFragGlsl.equals(compiledOverlayFragGlsl)
                && depthFragGlsl.equals(compiledDepthFragGlsl)
                && safeDiff.equals(compiledDiffFragGlsl)) {
            return;
        }

        close();
        GpuDevice device = RenderSystem.getDevice();
        ShaderSource source = new RenderpearlResolveShaderSource(
                VERTEX_ID, FRAG_OVERLAY_ID, FRAG_DEPTH_ID, FRAG_DIFF_ID,
                vertexGlsl, overlayFragGlsl, depthFragGlsl, safeDiff);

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

        this.debugOverlayPipeline = device.compilePipeline(overlaySpec, source, Runnable::run).join().finishCompile();
        this.shadedWriteDepthPipeline = device.compilePipeline(depthSpec, source, Runnable::run).join().finishCompile();

        if (!safeDiff.isEmpty()) {
            BindGroupLayout diffLayout = BindGroupLayout.builder()
                    .withUniform("InColorSampler", UniformType.COMBINED_IMAGE_SAMPLER)
                    .withUniform("VanillaColorSampler", UniformType.COMBINED_IMAGE_SAMPLER)
                    .build();
            RenderPipeline diffSpec = buildDiffPipeline("voxelc/resolve_diff", diffLayout, Optional.empty());
            RenderPipeline handDiffSpec = buildDiffPipeline(
                    "voxelc/resolve_diff_hand", diffLayout, Optional.of(BlendFunction.TRANSLUCENT));
            this.diffComparePipeline = device.compilePipeline(diffSpec, source, Runnable::run).join().finishCompile();
            this.handDiffComparePipeline = device.compilePipeline(handDiffSpec, source, Runnable::run).join().finishCompile();
        }
        this.compiledVertexGlsl = vertexGlsl;
        this.compiledOverlayFragGlsl = overlayFragGlsl;
        this.compiledDepthFragGlsl = depthFragGlsl;
        this.compiledDiffFragGlsl = safeDiff;
    }

    private static RenderPipeline buildDiffPipeline(
            String location,
            BindGroupLayout diffLayout,
            Optional<BlendFunction> blend
    ) {
        return RenderPipeline.builder()
                .withLocation(location)
                .withVertexShader(VERTEX_ID)
                .withFragmentShader(FRAG_DIFF_ID)
                .withBindGroupLayout(diffLayout)
                .withColorTargetState(new ColorTargetState(blend, GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_COLOR))
                .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withCull(false)
                .build();
    }

    CompiledRenderPipeline debugOverlayPipeline() {
        return debugOverlayPipeline;
    }

    CompiledRenderPipeline shadedWriteDepthPipeline() {
        return shadedWriteDepthPipeline;
    }

    CompiledRenderPipeline diffComparePipeline() {
        return diffComparePipeline;
    }

    CompiledRenderPipeline handDiffComparePipeline() {
        return handDiffComparePipeline;
    }

    @Override
    public void close() {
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
        if (handDiffComparePipeline != null) {
            handDiffComparePipeline.close();
            handDiffComparePipeline = null;
        }
    }
}
