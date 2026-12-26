package dev.voxelc.lod;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Compiles parsed cold-reload {@code lod_policy.json} specifications into immutable {@link
 * CompiledLodPolicyTable} instances (Track U2 FR-4 / K3b).
 *
 * <p>Enforces hard safety invariants by clamping/rejecting illegal overrides:
 *
 * <ul>
 *   <li>{@code K3b}: {@code solidifyDistMeters <= innerCullDistMeters} (e.g. {@code 36 / 44 m})
 *   <li>Monotonic non-decreasing {@code cellShift}, {@code nodeShift}, and outer radii across
 *       {@code LOD 0..7}
 *   <li>{@code LIVE_HYBRID} radius strictly bounded to {@code <= vanillaRdChunks}
 *   <li>Nether / ceiling heightfield always disabled
 *   <li>Watertight and atomic swap invariants always enforced
 * </ul>
 */
public final class LodPolicyCompiler {

    /** Parsed per-tier override from {@code lod_policy.json}. */
    public record TierOverride(
            int lod,
            boolean activeInRuntime,
            int cellShift,
            int nodeShift,
            float maxRadiusBlocks,
            CompiledLodPolicyTable.Representation representation) {
        public TierOverride {
            Objects.requireNonNull(representation, "representation");
        }
    }

    /** Parsed cold-reload policy specification (JSON-library-agnostic DTO). */
    public record PolicySpec(
            float solidifyDistMeters,
            float innerCullDistMeters,
            int liveLod0MaxRadiusChunks,
            boolean allowNetherHeightfield,
            boolean disableWatertight,
            boolean disableAtomicSwap,
            List<TierOverride> tierOverrides,
            float holeFillStartFraction,
            float holeFillEndFraction,
            float shell1CullFraction,
            float solidifyFarMeters,
            Stream1LodConfig.VineRetractionMode vineRetractionMode) {
        /** Backward-compatible constructor defaulting Phase 4b {@code K3b} frontier fractions. */
        public PolicySpec(
                float solidifyDistMeters,
                float innerCullDistMeters,
                int liveLod0MaxRadiusChunks,
                boolean allowNetherHeightfield,
                boolean disableWatertight,
                boolean disableAtomicSwap,
                List<TierOverride> tierOverrides) {
            this(
                    solidifyDistMeters,
                    innerCullDistMeters,
                    liveLod0MaxRadiusChunks,
                    allowNetherHeightfield,
                    disableWatertight,
                    disableAtomicSwap,
                    tierOverrides,
                    CompiledLodPolicyTable.DEFAULT_HOLE_FILL_START_FRACTION,
                    CompiledLodPolicyTable.DEFAULT_HOLE_FILL_END_FRACTION,
                    CompiledLodPolicyTable.DEFAULT_SHELL1_CULL_FRACTION,
                    CompiledLodPolicyTable.DEFAULT_SOLIDIFY_FAR_METERS,
                    Stream1LodConfig.VineRetractionMode.PHASE4C_MERGE_TILING);
        }

        public PolicySpec {
            tierOverrides = tierOverrides != null ? List.copyOf(tierOverrides) : List.of();
            vineRetractionMode =
                    vineRetractionMode != null
                            ? vineRetractionMode
                            : Stream1LodConfig.VineRetractionMode.PHASE4C_MERGE_TILING;
        }
    }

    /** Immutable compilation result with resolved table and any clamp/rejection warnings. */
    public record CompileResult(
            CompiledLodPolicyTable table, List<String> warnings, boolean hadRejections) {
        public CompileResult {
            Objects.requireNonNull(table, "table");
            warnings = List.copyOf(Objects.requireNonNull(warnings, "warnings"));
        }
    }

    private LodPolicyCompiler() {}

    /** Compiles {@code spec} against live Vanilla RD and dimension ceiling constraints. */
    public static CompileResult compile(
            PolicySpec spec, int vanillaRdChunks, boolean isCeilingDimension) {
        CompiledLodPolicyTable base = CompiledLodPolicyTable.u1Default();
        int clampedVanillaRd = Math.max(2, vanillaRdChunks);
        if (spec == null) {
            return new CompileResult(base, List.of(), false);
        }

        List<String> warnings = new ArrayList<>();
        boolean[] rejected = {false};

        float innerCull = spec.innerCullDistMeters();
        if (!Float.isFinite(innerCull) || innerCull <= 0.0f) {
            warn(
                    warnings,
                    rejected,
                    "Invalid innerCullDistMeters=" + innerCull + "; reset to 44.0m");
            innerCull = CompiledLodPolicyTable.DEFAULT_INNER_CULL_DIST_METERS;
        }
        float solidify = spec.solidifyDistMeters();
        if (!Float.isFinite(solidify) || solidify <= 0.0f) {
            warn(
                    warnings,
                    rejected,
                    "Invalid solidifyDistMeters=" + solidify + "; reset to min(36.0, innerCull)");
            solidify = Math.min(CompiledLodPolicyTable.DEFAULT_SOLIDIFY_DIST_METERS, innerCull);
        }
        if (solidify > innerCull) {
            warn(
                    warnings,
                    rejected,
                    "K3b violation: solidifyDistMeters ("
                            + solidify
                            + "m) > innerCullDistMeters ("
                            + innerCull
                            + "m); clamped to "
                            + innerCull
                            + "m");
            solidify = innerCull;
        }

        float shell1CullFrac = spec.shell1CullFraction();
        if (!Float.isFinite(shell1CullFrac) || shell1CullFrac < 0.50f || shell1CullFrac > 0.98f) {
            warn(
                    warnings,
                    rejected,
                    "Invalid shell1CullFraction=" + shell1CullFrac + "; reset to 0.88");
            shell1CullFrac = CompiledLodPolicyTable.DEFAULT_SHELL1_CULL_FRACTION;
        }
        float holeFillEndFrac = spec.holeFillEndFraction();
        if (!Float.isFinite(holeFillEndFrac) || holeFillEndFrac <= 0.10f) {
            warn(
                    warnings,
                    rejected,
                    "Invalid holeFillEndFraction=" + holeFillEndFrac + "; reset to 0.85");
            holeFillEndFrac =
                    Math.min(
                            CompiledLodPolicyTable.DEFAULT_HOLE_FILL_END_FRACTION,
                            shell1CullFrac - 0.03f);
        }
        if (holeFillEndFrac >= shell1CullFrac) {
            float clampedEnd = Math.max(0.30f, shell1CullFrac - 0.03f);
            warn(
                    warnings,
                    rejected,
                    "K3b violation: holeFillEndFraction ("
                            + holeFillEndFrac
                            + ") >= shell1CullFraction ("
                            + shell1CullFrac
                            + "); clamped strictly before Shell-1 cull to "
                            + clampedEnd);
            holeFillEndFrac = clampedEnd;
        }
        float holeFillStartFrac = spec.holeFillStartFraction();
        if (!Float.isFinite(holeFillStartFrac)
                || holeFillStartFrac < 0.10f
                || holeFillStartFrac >= holeFillEndFrac) {
            float clampedStart =
                    Math.max(
                            0.10f,
                            Math.min(
                                    CompiledLodPolicyTable.DEFAULT_HOLE_FILL_START_FRACTION,
                                    holeFillEndFrac - 0.05f));
            warn(
                    warnings,
                    rejected,
                    "K3b violation: holeFillStartFraction ("
                            + holeFillStartFrac
                            + ") >= holeFillEndFraction ("
                            + holeFillEndFrac
                            + "); clamped to "
                            + clampedStart);
            holeFillStartFrac = clampedStart;
        }
        float solidifyFarM = spec.solidifyFarMeters();
        if (!Float.isFinite(solidifyFarM) || solidifyFarM < 16.0f || solidifyFarM > 255.0f) {
            warn(
                    warnings,
                    rejected,
                    "Invalid solidifyFarMeters=" + solidifyFarM + "; reset to 84.0m");
            solidifyFarM = CompiledLodPolicyTable.DEFAULT_SOLIDIFY_FAR_METERS;
        }

        int liveRadius = spec.liveLod0MaxRadiusChunks();
        if (liveRadius <= 0) {
            liveRadius =
                    Math.min(
                            CompiledLodPolicyTable.DEFAULT_LIVE_LOD0_MAX_RADIUS_CHUNKS,
                            clampedVanillaRd);
        } else if (liveRadius > clampedVanillaRd) {
            warn(
                    warnings,
                    rejected,
                    "LIVE_HYBRID radius ("
                            + liveRadius
                            + "c) > Vanilla RD ("
                            + clampedVanillaRd
                            + "c); clamped to "
                            + clampedVanillaRd
                            + "c");
            liveRadius = clampedVanillaRd;
        } else if (liveRadius < 2) {
            warn(
                    warnings,
                    rejected,
                    "liveLod0MaxRadiusChunks (" + liveRadius + ") < 2; clamped to 2c");
            liveRadius = 2;
        }

        if (spec.allowNetherHeightfield()) {
            warn(
                    warnings,
                    rejected,
                    "Rejected attempt to enable heightfield in Nether/ceiling dimensions");
        }
        if (spec.disableWatertight()) {
            warn(warnings, rejected, "Rejected attempt to disable watertight geometry invariants");
        }
        if (spec.disableAtomicSwap()) {
            warn(
                    warnings,
                    rejected,
                    "Rejected attempt to disable atomic CommitNodeSwap invariants");
        }

        CompiledLodPolicyTable.TierPolicy[] rows =
                new CompiledLodPolicyTable.TierPolicy[CompiledLodPolicyTable.TIER_COUNT];
        float[] radii = new float[CompiledLodPolicyTable.TIER_COUNT];
        for (int i = 0; i < CompiledLodPolicyTable.TIER_COUNT; i++) {
            rows[i] = base.tier(i);
            radii[i] = base.tierMaxRadiusBlocks(i);
        }

        for (TierOverride ov : spec.tierOverrides()) {
            if (ov == null || ov.lod() < 0 || ov.lod() >= CompiledLodPolicyTable.TIER_COUNT) {
                warn(warnings, rejected, "Ignored out-of-range tier override: " + ov);
                continue;
            }
            int lod = ov.lod();
            if (lod == 0
                    && ov.representation() != CompiledLodPolicyTable.Representation.LIVE_HYBRID) {
                warn(
                        warnings,
                        rejected,
                        "LOD 0 representation locked to LIVE_HYBRID; rejected "
                                + ov.representation());
            }
            if (isCeilingDimension
                    && ov.representation()
                            == CompiledLodPolicyTable.Representation.FAR_HEIGHTFIELD) {
                warn(
                        warnings,
                        rejected,
                        "Rejected FAR_HEIGHTFIELD tier " + lod + " in ceiling/Nether dimension");
                rows[lod] =
                        new CompiledLodPolicyTable.TierPolicy(
                                rows[lod].tier(),
                                false,
                                rows[lod].geomLevel(),
                                rows[lod].opticalTier(),
                                CompiledLodPolicyTable.Representation.INACTIVE,
                                rows[lod].nodeShift(),
                                rows[lod].cellsPerAxis(),
                                rows[lod].cellDimMeters());
                continue;
            }
            int prevShift = lod > 0 ? rows[lod - 1].geomLevel().geomIndex() : 0;
            int prevNodeShift = lod > 0 ? rows[lod - 1].nodeShift() : 0;
            int minRequiredShift = lod == 0 ? 0 : Math.max(prevShift, lod == 1 ? 1 : 0);
            int targetShift = Math.clamp(ov.cellShift(), 0, 5);
            if (targetShift < minRequiredShift) {
                warn(
                        warnings,
                        rejected,
                        "Non-monotonic cellShift on LOD "
                                + lod
                                + ": "
                                + targetShift
                                + " < "
                                + minRequiredShift
                                + "; clamped");
                targetShift = minRequiredShift;
            }
            int targetNodeShift = Math.clamp(ov.nodeShift(), 0, 4);
            if (targetNodeShift < prevNodeShift) {
                warn(
                        warnings,
                        rejected,
                        "Non-monotonic nodeShift on LOD "
                                + lod
                                + ": "
                                + targetNodeShift
                                + " < "
                                + prevNodeShift
                                + "; clamped");
                targetNodeShift = prevNodeShift;
            }
            float targetR =
                    Float.isFinite(ov.maxRadiusBlocks()) && ov.maxRadiusBlocks() > 0.0f
                            ? ov.maxRadiusBlocks()
                            : radii[lod];
            if (lod == 0) {
                float maxLiveBlocks = clampedVanillaRd * 16.0f;
                if (targetR > maxLiveBlocks) {
                    warn(
                            warnings,
                            rejected,
                            "LOD 0 radius "
                                    + targetR
                                    + "m > Vanilla RD "
                                    + maxLiveBlocks
                                    + "m; clamped");
                    targetR = maxLiveBlocks;
                }
            }
            if (lod > 0 && targetR < radii[lod - 1]) {
                warn(
                        warnings,
                        rejected,
                        "Non-monotonic radius on LOD "
                                + lod
                                + ": "
                                + targetR
                                + "m < LOD "
                                + (lod - 1)
                                + " ("
                                + radii[lod - 1]
                                + "m); clamped");
                targetR = radii[lod - 1];
            }
            CompiledLodPolicyTable.GeomLevel geom =
                    CompiledLodPolicyTable.GeomLevel.forShift(targetShift);
            int cellsPerAxis = Math.max(1, (16 << targetNodeShift) / geom.cellMeters());
            CompiledLodPolicyTable.Representation repr =
                    lod == 0
                            ? CompiledLodPolicyTable.Representation.LIVE_HYBRID
                            : ov.representation();
            boolean active = lod == 0 || ov.activeInRuntime();
            if (repr == CompiledLodPolicyTable.Representation.INACTIVE) {
                active = false;
            }
            rows[lod] =
                    new CompiledLodPolicyTable.TierPolicy(
                            rows[lod].tier(),
                            active,
                            geom,
                            rows[lod].opticalTier(),
                            repr,
                            targetNodeShift,
                            cellsPerAxis,
                            geom.cellMeters());
            radii[lod] = targetR;
        }

        // Trailing monotonicity sweep across all 8 rows & radii
        for (int i = 1; i < CompiledLodPolicyTable.TIER_COUNT; i++) {
            int curShift = rows[i].geomLevel().geomIndex();
            int prevShift = rows[i - 1].geomLevel().geomIndex();
            int curNode = rows[i].nodeShift();
            int prevNode = rows[i - 1].nodeShift();
            if (curShift < prevShift || curNode < prevNode) {
                warn(warnings, rejected, "Trailing monotonicity clamp on LOD " + i);
                int fixedShift = Math.max(curShift, prevShift);
                int fixedNode = Math.max(curNode, prevNode);
                CompiledLodPolicyTable.GeomLevel geom =
                        CompiledLodPolicyTable.GeomLevel.forShift(fixedShift);
                rows[i] =
                        new CompiledLodPolicyTable.TierPolicy(
                                rows[i].tier(),
                                rows[i].activeInRuntime(),
                                geom,
                                rows[i].opticalTier(),
                                rows[i].representation(),
                                fixedNode,
                                Math.max(1, (16 << fixedNode) / geom.cellMeters()),
                                geom.cellMeters());
            }
            if (radii[i] < radii[i - 1]) {
                warn(warnings, rejected, "Trailing radius monotonicity clamp on LOD " + i);
                radii[i] = radii[i - 1];
            }
        }

        CompiledLodPolicyTable compiled =
                CompiledLodPolicyTable.of(
                        rows,
                        radii,
                        solidify,
                        innerCull,
                        holeFillStartFrac,
                        holeFillEndFrac,
                        shell1CullFrac,
                        solidifyFarM,
                        spec.vineRetractionMode(),
                        liveRadius,
                        false,
                        true,
                        true);
        return new CompileResult(compiled, warnings, rejected[0]);
    }

    private static void warn(List<String> warnings, boolean[] rejected, String msg) {
        warnings.add(msg);
        rejected[0] = true;
    }
}
