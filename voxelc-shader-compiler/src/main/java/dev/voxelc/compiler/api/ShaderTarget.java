package dev.voxelc.compiler.api;

/**
 * Output code target format produced by a {@link ShaderCompilerBackend}.
 */
public enum ShaderTarget {
    SPIRV,
    SPIRV_ASM,
    GLSL,
    HLSL,
    WGSL,
    METAL,
    DXIL,
    PTX
}
