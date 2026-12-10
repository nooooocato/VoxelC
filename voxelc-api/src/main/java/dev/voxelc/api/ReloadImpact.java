package dev.voxelc.api;

/** Reload severity required when one or more {@link ConfigKey} values change. */
public enum ReloadImpact {
    NONE,
    POLICY,
    SAMPLER,
    REMESH,
    ARENA
}
