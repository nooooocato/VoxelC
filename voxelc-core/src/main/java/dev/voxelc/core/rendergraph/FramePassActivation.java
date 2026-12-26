package dev.voxelc.core.rendergraph;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.visibility.RenderDebugFilter;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.util.Objects;

/**
 * Exhaustive, {@code default}-free Java 25 pass-activation evaluator computing a 64-bit {@code
 * activePassMask} over all {@link ComputePassId} constants plus {@link #PHASE2_STAGE_BIT}.
 *
 * <p>Adding a new {@link ComputePassId} constant fails {@code javac} compilation until its exact
 * World/Hand activation condition is specified here.
 */
public final class FramePassActivation {

    /** Bit flag in {@code activePassMask} enabling the {@code HIZ_PHASE2} stage passes. */
    public static final long PHASE2_STAGE_BIT = 1L << 63;

    private static final ComputePassId[] PASSES = ComputePassId.values();

    private FramePassActivation() {}

    /** Computes the {@code activePassMask} for a World frame dispatch. */
    public static long worldMask(
            DebugViewMode mode,
            boolean hasStaticGeneralQuads,
            int dynamicQuadCount,
            boolean runPhase2,
            boolean dispatchSkyClouds,
            boolean hasVanillaSolidSeed) {
        return computeMask(
                mode,
                false,
                hasStaticGeneralQuads,
                dynamicQuadCount,
                runPhase2,
                dispatchSkyClouds,
                hasVanillaSolidSeed,
                true,
                true);
    }

    /**
     * Computes the {@code activePassMask} for a World frame dispatch gated by {@link
     * RenderDebugFilter}.
     */
    public static long worldMask(
            DebugViewMode mode,
            boolean hasStaticGeneralQuads,
            int dynamicQuadCount,
            boolean runPhase2,
            boolean dispatchSkyClouds,
            boolean hasVanillaSolidSeed,
            RenderDebugFilter renderFilter) {
        RenderDebugFilter effective = renderFilter != null ? renderFilter : RenderDebugFilter.ALL;
        return computeMask(
                mode,
                false,
                hasStaticGeneralQuads,
                dynamicQuadCount,
                runPhase2,
                dispatchSkyClouds,
                hasVanillaSolidSeed,
                effective.allowStream0Voxel(),
                effective.allowStream1General());
    }

    /** Computes the {@code activePassMask} for an isolated First-Person Hand sub-frame. */
    public static long handMask(DebugViewMode mode, int dynamicQuadCount) {
        return computeMask(mode, true, false, dynamicQuadCount, false, false, false, true, true);
    }

    /**
     * Evaluates every {@link ComputePassId} via a single {@code default}-free exhaustive {@code
     * switch} expression and returns the combined 64-bit activation mask.
     */
    public static long computeMask(
            DebugViewMode mode,
            boolean isHand,
            boolean hasStaticGeneralQuads,
            int dynamicQuadCount,
            boolean runPhase2,
            boolean dispatchSkyClouds,
            boolean hasVanillaSolidSeed) {
        return computeMask(
                mode,
                isHand,
                hasStaticGeneralQuads,
                dynamicQuadCount,
                runPhase2,
                dispatchSkyClouds,
                hasVanillaSolidSeed,
                true,
                true);
    }

    /**
     * Evaluates every {@link ComputePassId} via a single {@code default}-free exhaustive {@code
     * switch} expression with orthogonal Stream 0/1 pass gating.
     */
    public static long computeMask(
            DebugViewMode mode,
            boolean isHand,
            boolean hasStaticGeneralQuads,
            int dynamicQuadCount,
            boolean runPhase2,
            boolean dispatchSkyClouds,
            boolean hasVanillaSolidSeed,
            boolean allowStream0Voxel,
            boolean allowStream1General) {
        Objects.requireNonNull(mode, "mode");
        if (!mode.isEnabled()) {
            return 0L;
        }
        long mask = (!isHand && runPhase2) ? PHASE2_STAGE_BIT : 0L;
        for (ComputePassId passId : PASSES) {
            boolean active =
                    switch (passId) {
                        case CLEAR -> true;
                        case QUAD_SETUP -> !isHand && allowStream0Voxel;
                        case QUAD_SETUP_GENERAL ->
                                !isHand && hasStaticGeneralQuads && allowStream1General;
                        case RASTER_MICRO_CUTOUT ->
                                !isHand && hasStaticGeneralQuads && allowStream1General;
                        case QUAD_SETUP_DYNAMIC -> dynamicQuadCount > 0;
                        case TILE_PREFIX_SUM -> true;
                        case TILE_SCATTER -> true;
                        case RASTER_LARRABEE -> true;
                        case RASTER_LARRABEE_CUTOUT -> true;
                        case HIZ_BUILD_PASS_A -> !isHand;
                        case HIZ_BUILD_PASS_B -> !isHand;
                        case SEED_VANILLA_SOLID ->
                                !isHand && mode.isShaded() && hasVanillaSolidSeed;
                        case TILE_CLASSIFY -> !isHand && mode.isShaded();
                        case BLIT_VOXEL -> !isHand && mode.isShaded() && allowStream0Voxel;
                        case BLIT_GENERAL ->
                                mode.isShaded()
                                        && (isHand
                                                || (hasStaticGeneralQuads && allowStream1General)
                                                || dynamicQuadCount > 0);
                        case ENV_SKY_CLOUDS -> !isHand && mode.isShaded() && dispatchSkyClouds;
                        case DEBUG_BLIT -> !mode.isShaded() && mode.isOverlay();
                        case RASTER_TRANSLUCENT -> mode.dispatchesTranslucent();
                    };
            if (active) {
                mask |= 1L << passId.ordinal();
            }
        }
        return mask;
    }

    /** Returns {@code true} if {@code passId} is enabled in {@code activePassMask}. */
    public static boolean isActive(long activePassMask, ComputePassId passId) {
        return (activePassMask & (1L << passId.ordinal())) != 0L;
    }

    /**
     * Returns {@code true} if the {@code HIZ_PHASE2} stage is enabled in {@code activePassMask}.
     */
    public static boolean isPhase2Active(long activePassMask) {
        return (activePassMask & PHASE2_STAGE_BIT) != 0L;
    }
}
