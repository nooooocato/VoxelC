package dev.voxelc.compiler.api;

/**
 * Logical shader pipeline stage for entry-point compilation.
 */
public enum ShaderStage {
    COMPUTE,
    VERTEX,
    FRAGMENT,
    GEOMETRY,
    TESSELLATION_CONTROL,
    TESSELLATION_EVALUATION,
    RAYGEN,
    INTERSECTION,
    ANY_HIT,
    CLOSEST_HIT,
    MISS,
    CALLABLE
}
