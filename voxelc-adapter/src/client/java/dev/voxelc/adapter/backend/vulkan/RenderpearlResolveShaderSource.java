package dev.voxelc.adapter.backend.vulkan;

import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.resources.Identifier;

/**
 * In-memory Renderpearl {@link ShaderSource} feeding precompiled resolve GLSL 460 sources.
 */
record RenderpearlResolveShaderSource(
        Identifier vertexId,
        Identifier fragOverlayId,
        Identifier fragDepthId,
        Identifier fragDiffId,
        String vertexGlsl,
        String overlayFragGlsl,
        String depthFragGlsl,
        String diffFragGlsl
) implements ShaderSource {

    @Override
    public String getShader(Identifier id, ShaderType type) {
        if (type == ShaderType.VERTEX && vertexId.equals(id)) {
            return vertexGlsl;
        }
        if (type == ShaderType.FRAGMENT) {
            if (fragOverlayId.equals(id)) {
                return overlayFragGlsl;
            }
            if (fragDepthId.equals(id)) {
                return depthFragGlsl;
            }
            if (fragDiffId.equals(id)) {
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
