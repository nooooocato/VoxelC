package dev.voxelc.api;

import java.util.List;

/**
 * Single-source cross-module catalog of all 22 GPU profiler pass ordinals shared across
 * {@code voxelc-api}, {@code voxelc-core}, {@code voxelc-adapter}, {@code voxelc-agent},
 * and the Web Inspector UI.
 *
 * <p>Ordinals {@code 0..21} match {@link FrameTelemetryRecord#passTimingsMs()} and
 * {@link FrameTelemetryRecord#measuredPassesMask()} bit positions ({@code 1 << ordinal()}).
 * Nineteen disjoint passes sum into {@code gpuTotalMs}; {@link #HIZ_BUILD} (nested inside Phase 1),
 * {@link #FRAME_SPAN} (enclosing World frame), and {@link #HAND_SUBFRAME} (post-span HUD render)
 * are excluded from {@code gpuTotalMs}.
 */
public enum GpuPassId {
    CLEAR(true, true, "Clear", "CLEAR"),
    QUAD_SETUP(true, true, "QuadSetup", "QUAD_SETUP"),
    TILE_PREFIX_SUM(true, true, "PrefixSum", "TILE_PREFIX_SUM"),
    TILE_SCATTER(true, true, "Scatter", "TILE_SCATTER"),
    RASTER_LARRABEE(true, true, "Larrabee", "RASTER_LARRABEE", "RASTER_LARRABEE_CUTOUT"),
    HIZ_BUILD(true, false, "HiZ", "HIZ_BUILD", "HIZ_BUILD_PASS_A", "HIZ_BUILD_PASS_B"),
    PHASE2(true, true, "Phase2", "PHASE2"),
    BLIT_VOXEL(true, true, "BlitVoxel", "BLIT_VOXEL"),
    BLIT_GENERAL(true, true, "BlitGeneral", "BLIT_GENERAL"),
    TRANSLUCENT(true, true, "Translucent", "RASTER_TRANSLUCENT"),
    RESOLVE(true, true, "Resolve", "RESOLVE"),
    DEBUG_BLIT(true, true, "DebugBlit", "DEBUG_BLIT"),
    FRAME_SPAN(true, false, "FrameSpan"),
    QUAD_SETUP_DYNAMIC(true, true, "QsDyn", "QUAD_SETUP_DYNAMIC"),
    TRANSFER(true, true, "Transfer", "TRANSFER"),
    QUAD_SETUP_GENERAL(true, true, "QsGen", "QUAD_SETUP_GENERAL"),
    POST_PROCESS(false, true, "PostProcess"),
    ENV_SKY_CLOUDS(true, true, "Sky", "ENV_SKY_CLOUDS"),
    HAND_SUBFRAME(true, false, "Hand", "HAND_SUBFRAME"),
    SEED_VANILLA_SOLID(true, true, "SeedVanilla", "SEED_VANILLA_SOLID"),
    TILE_CLASSIFY(true, true, "TileClassify", "TILE_CLASSIFY"),
    RASTER_MICRO_CUTOUT(true, true, "MicroCutout", "RASTER_MICRO_CUTOUT");

    /** Total number of tracked GPU profiler pass ordinals ({@code 22}). */
    public static final int COUNT = values().length;

    private final boolean hasHardwareQueries;
    private final boolean includedInGpuTotal;
    private final String displayName;
    private final List<String> shaderPassNames;

    GpuPassId(
            boolean hasHardwareQueries,
            boolean includedInGpuTotal,
            String displayName,
            String... shaderPassNames
    ) {
        this.hasHardwareQueries = hasHardwareQueries;
        this.includedInGpuTotal = includedInGpuTotal;
        this.displayName = displayName;
        this.shaderPassNames = List.of(shaderPassNames);
    }

    /** Returns whether this pass allocates a dedicated start/end hardware timestamp query pair. */
    public boolean hasHardwareQueries() {
        return hasHardwareQueries;
    }

    /** Returns whether this pass is a disjoint pass summed into {@code gpuTotalMs}. */
    public boolean includedInGpuTotal() {
        return includedInGpuTotal;
    }

    /** Returns the short human-readable HUD/UI display label for this pass. */
    public String displayName() {
        return displayName;
    }

    /**
     * Returns the canonical shader/profiler pass names mapped to this ordinal in
     * {@code GpuMicroarchAdvisor} and Web Inspector {@code passOrdinals} payloads.
     */
    public List<String> shaderPassNames() {
        return shaderPassNames;
    }

    /** Returns the bitmask bit for this pass ordinal ({@code 1 << ordinal()}). */
    public int bit() {
        return 1 << ordinal();
    }
}
