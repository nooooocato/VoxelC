package dev.voxelc.core.lod;

/**
 * Global perceptual Micro-LOD transition-curve and solidify-shading tuning parameters
 * injected into {@code common/lod_profile_table.slang} at compile time.
 *
 * @param elevGainMin              minimum world-Y elevation distance multiplier ({@code > 0}, default {@code 0.90})
 * @param elevGainMax              maximum world-Y elevation distance multiplier ({@code >= elevGainMin}, default {@code 1.30})
 * @param elevSlope                smoothstep slope over {@code |dy|/d} ({@code >= 0}, default {@code 1.60})
 * @param octaveRatio              geometric inverse-distance transition octave ratio ({@code >= 1.0}, default {@code 1.38})
 * @param ditherHalfBand           default minimum transition half-band width in meters ({@code 0..255}, default {@code 4})
 * @param solidifyFogWeight        dimmed fog tint multiplier during opaque solidification ({@code 0..2}, default {@code 0.45})
 * @param solidifyAlphaBoost       alpha saturation boost during solidify pre-blend ({@code > 0}, default {@code 1.40})
 * @param foliageHoleBlurNearDist  foliage alpha-hole RGB fallback blur start distance in meters ({@code >= 1}, default {@code 40})
 * @param foliageHoleBlurFarDist   foliage alpha-hole RGB fallback blur end distance in meters ({@code >= near}, default {@code 150})
 */
public record LodGlobalTuning(
        float elevGainMin,
        float elevGainMax,
        float elevSlope,
        float octaveRatio,
        int ditherHalfBand,
        float solidifyFogWeight,
        float solidifyAlphaBoost,
        float foliageHoleBlurNearDist,
        float foliageHoleBlurFarDist
) {
    /** Built-in baseline perceptual Micro-LOD tuning constants. */
    public static final LodGlobalTuning DEFAULTS = new LodGlobalTuning(
            0.90f,
            1.30f,
            1.60f,
            1.38f,
            4,
            0.45f,
            1.40f,
            40.0f,
            150.0f
    );

    /**
     * Validates bounds on all global tuning curves and thresholds.
     *
     * @throws IllegalArgumentException if any parameter is non-finite or out of valid bounds
     */
    public LodGlobalTuning {
        requireFinitePositive("elevGainMin", elevGainMin, 0.01f);
        if (!Float.isFinite(elevGainMax) || elevGainMax < elevGainMin) {
            throw new IllegalArgumentException(
                    "elevGainMax must be finite and >= elevGainMin, got " + elevGainMax);
        }
        if (!Float.isFinite(elevSlope) || elevSlope < 0.0f) {
            throw new IllegalArgumentException("elevSlope must be finite and >= 0, got " + elevSlope);
        }
        if (!Float.isFinite(octaveRatio) || octaveRatio < 1.0f) {
            throw new IllegalArgumentException("octaveRatio must be finite and >= 1.0, got " + octaveRatio);
        }
        if (ditherHalfBand < 0 || ditherHalfBand > 255) {
            throw new IllegalArgumentException("ditherHalfBand must be in [0, 255], got " + ditherHalfBand);
        }
        if (!Float.isFinite(solidifyFogWeight) || solidifyFogWeight < 0.0f || solidifyFogWeight > 2.0f) {
            throw new IllegalArgumentException(
                    "solidifyFogWeight must be in [0, 2], got " + solidifyFogWeight);
        }
        requireFinitePositive("solidifyAlphaBoost", solidifyAlphaBoost, 0.01f);
        requireFinitePositive("foliageHoleBlurNearDist", foliageHoleBlurNearDist, 1.0f);
        if (!Float.isFinite(foliageHoleBlurFarDist) || foliageHoleBlurFarDist < foliageHoleBlurNearDist) {
            throw new IllegalArgumentException(
                    "foliageHoleBlurFarDist must be >= foliageHoleBlurNearDist, got " + foliageHoleBlurFarDist);
        }
    }

    /**
     * Sparse JSON overlay patch modifying only explicitly provided {@link LodGlobalTuning} fields.
     *
     * @param elevGainMin              optional override for {@link LodGlobalTuning#elevGainMin()}
     * @param elevGainMax              optional override for {@link LodGlobalTuning#elevGainMax()}
     * @param elevSlope                optional override for {@link LodGlobalTuning#elevSlope()}
     * @param octaveRatio              optional override for {@link LodGlobalTuning#octaveRatio()}
     * @param ditherHalfBand           optional override for {@link LodGlobalTuning#ditherHalfBand()}
     * @param solidifyFogWeight        optional override for {@link LodGlobalTuning#solidifyFogWeight()}
     * @param solidifyAlphaBoost       optional override for {@link LodGlobalTuning#solidifyAlphaBoost()}
     * @param foliageHoleBlurNearDist  optional override for {@link LodGlobalTuning#foliageHoleBlurNearDist()}
     * @param foliageHoleBlurFarDist   optional override for {@link LodGlobalTuning#foliageHoleBlurFarDist()}
     */
    public record Patch(
            Float elevGainMin,
            Float elevGainMax,
            Float elevSlope,
            Float octaveRatio,
            Integer ditherHalfBand,
            Float solidifyFogWeight,
            Float solidifyAlphaBoost,
            Float foliageHoleBlurNearDist,
            Float foliageHoleBlurFarDist
    ) {
        /** Empty no-op tuning patch. */
        public static final Patch EMPTY = new Patch(null, null, null, null, null, null, null, null, null);
    }

    /**
     * Returns a new {@link LodGlobalTuning} with non-null fields from {@code patch} applied.
     *
     * @param patch sparse tuning patch (nullable)
     * @return updated tuning record
     */
    public LodGlobalTuning applyPatch(Patch patch) {
        if (patch == null || patch.equals(Patch.EMPTY)) {
            return this;
        }
        return new LodGlobalTuning(
                patch.elevGainMin() != null ? patch.elevGainMin() : elevGainMin,
                patch.elevGainMax() != null ? patch.elevGainMax() : elevGainMax,
                patch.elevSlope() != null ? patch.elevSlope() : elevSlope,
                patch.octaveRatio() != null ? patch.octaveRatio() : octaveRatio,
                patch.ditherHalfBand() != null ? Math.clamp(patch.ditherHalfBand(), 0, 255) : ditherHalfBand,
                patch.solidifyFogWeight() != null ? patch.solidifyFogWeight() : solidifyFogWeight,
                patch.solidifyAlphaBoost() != null ? patch.solidifyAlphaBoost() : solidifyAlphaBoost,
                patch.foliageHoleBlurNearDist() != null ? patch.foliageHoleBlurNearDist() : foliageHoleBlurNearDist,
                patch.foliageHoleBlurFarDist() != null ? patch.foliageHoleBlurFarDist() : foliageHoleBlurFarDist
        );
    }

    private static void requireFinitePositive(String name, float value, float minValue) {
        if (!Float.isFinite(value) || value < minValue) {
            throw new IllegalArgumentException(name + " must be finite and >= " + minValue + ", got " + value);
        }
    }
}
