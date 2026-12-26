package dev.voxelc.lod;

import java.util.Objects;

/**
 * Eight-row Unified LOD Policy Table ({@code LOD 0..7}, {@code §1.7} SSOT) separating orthogonal
 * geometric scale, optical evaluation tier, representation, and octree node shift ({@code
 * [DEC-20261210-01]}), plus {@code K3b} foliage shell and safety invariants (FR-4).
 */
public final class CompiledLodPolicyTable {

    /** Total number of LOD tiers in the canonical {@code 0..7} table. */
    public static final int TIER_COUNT = 8;

    /** Default K3b foliage shell solidify distance in meters. */
    public static final float DEFAULT_SOLIDIFY_DIST_METERS = 36.0f;

    /**
     * Default K3b foliage inner shell cull distance in meters ({@code solidifyDist <=
     * innerCullDist}).
     */
    public static final float DEFAULT_INNER_CULL_DIST_METERS = 44.0f;

    /**
     * Default Phase 4b K3b unscaled Spyglass frontier holeFill4 start fraction ({@code 0.72 *
     * R_live}).
     */
    public static final float DEFAULT_HOLE_FILL_START_FRACTION = 0.72f;

    /**
     * Default Phase 4b K3b unscaled Spyglass frontier holeFill4 end fraction ({@code 0.85 *
     * R_live}).
     */
    public static final float DEFAULT_HOLE_FILL_END_FRACTION = 0.85f;

    /**
     * Default Phase 4b K3b Shell-1 backplate cull fraction ({@code 0.88 * R_live}, strictly after
     * holeFill4).
     */
    public static final float DEFAULT_SHELL1_CULL_FRACTION = 0.88f;

    /**
     * Default Phase 4b canopy solidify far distance in meters ({@code tuningParams.w[23:16]},
     * matching {@code 84c26fc8}).
     */
    public static final float DEFAULT_SOLIDIFY_FAR_METERS = 84.0f;

    /** Default live {@code LOD 0} max radius in chunks when opt-in cap is enabled. */
    public static final int DEFAULT_LIVE_LOD0_MAX_RADIUS_CHUNKS = 16;

    /** Canonical LOD tier indices {@code 0..7}. */
    public enum LodTier {
        LOD0(0),
        LOD1(1),
        LOD2(2),
        LOD3(3),
        LOD4(4),
        LOD5(5),
        LOD6(6),
        LOD7(7);

        private final int level;

        LodTier(int level) {
            this.level = level;
        }

        public int level() {
            return level;
        }
    }

    /** Orthogonal voxel/sample geometric resolution column. */
    public enum GeomLevel {
        G0_1M(0, 1),
        G1_2M(1, 2),
        G2_4M(2, 4),
        G3_8M(3, 8),
        G4_16M(4, 16),
        G5_32M(5, 32);

        private final int geomIndex;
        private final int cellMeters;

        GeomLevel(int geomIndex, int cellMeters) {
            this.geomIndex = geomIndex;
            this.cellMeters = cellMeters;
        }

        public int geomIndex() {
            return geomIndex;
        }

        public int cellMeters() {
            return cellMeters;
        }

        public static GeomLevel forShift(int cellShift) {
            for (GeomLevel lvl : values()) {
                if (lvl.geomIndex == cellShift) {
                    return lvl;
                }
            }
            return values()[Math.clamp(cellShift, 0, values().length - 1)];
        }
    }

    /** Orthogonal optical shading/transport evaluation tier. */
    public enum OpticalTier {
        O0_LIVE,
        O1_BAKED,
        O2_UNIFIED_TERRAIN
    }

    /** Orthogonal geometry representation bucket. */
    public enum Representation {
        LIVE_HYBRID,
        BAKED_VOXEL,
        SUPER_NODE,
        FAR_HEIGHTFIELD,
        INACTIVE
    }

    /** Immutable per-tier policy row. */
    public record TierPolicy(
            LodTier tier,
            boolean activeInRuntime,
            GeomLevel geomLevel,
            OpticalTier opticalTier,
            Representation representation,
            int nodeShift,
            int cellsPerAxis,
            int cellDimMeters) {
        public TierPolicy {
            Objects.requireNonNull(tier, "tier");
            Objects.requireNonNull(geomLevel, "geomLevel");
            Objects.requireNonNull(opticalTier, "opticalTier");
            Objects.requireNonNull(representation, "representation");
            if (nodeShift < 0 || nodeShift > 4) {
                throw new IllegalArgumentException("nodeShift must be in [0, 4], got " + nodeShift);
            }
        }

        /** Returns the world-space edge extent (in blocks) of a section/node at this tier. */
        public int nodeExtentMeters() {
            return 16 << nodeShift;
        }
    }

    private static final CompiledLodPolicyTable U1_DEFAULT = createU1Default();
    private static final CompiledLodPolicyTable U3_DEFAULT = createU3Default();

    private final TierPolicy[] tiers;
    private final float[] tierMaxRadiiBlocks;
    private final float solidifyDistMeters;
    private final float innerCullDistMeters;
    private final float holeFillStartFraction;
    private final float holeFillEndFraction;
    private final float shell1CullFraction;
    private final float solidifyFarMeters;
    private final Stream1LodConfig.VineRetractionMode vineRetractionMode;
    private final int liveLod0MaxRadiusChunks;
    private final boolean netherHeightfieldEnabled;
    private final boolean watertightEnforced;
    private final boolean atomicSwapEnforced;
    private final int maxActiveLod;

    private CompiledLodPolicyTable(
            TierPolicy[] tiers,
            float[] tierMaxRadiiBlocks,
            float solidifyDistMeters,
            float innerCullDistMeters,
            float holeFillStartFraction,
            float holeFillEndFraction,
            float shell1CullFraction,
            float solidifyFarMeters,
            Stream1LodConfig.VineRetractionMode vineRetractionMode,
            int liveLod0MaxRadiusChunks,
            boolean netherHeightfieldEnabled,
            boolean watertightEnforced,
            boolean atomicSwapEnforced) {
        this.tiers = tiers.clone();
        this.tierMaxRadiiBlocks = tierMaxRadiiBlocks.clone();
        this.solidifyDistMeters = solidifyDistMeters;
        this.innerCullDistMeters = innerCullDistMeters;
        this.holeFillStartFraction = holeFillStartFraction;
        this.holeFillEndFraction = holeFillEndFraction;
        this.shell1CullFraction = shell1CullFraction;
        this.solidifyFarMeters = solidifyFarMeters;
        this.vineRetractionMode = Objects.requireNonNull(vineRetractionMode, "vineRetractionMode");
        this.liveLod0MaxRadiusChunks = liveLod0MaxRadiusChunks;
        this.netherHeightfieldEnabled = netherHeightfieldEnabled;
        this.watertightEnforced = watertightEnforced;
        this.atomicSwapEnforced = atomicSwapEnforced;
        int maxActive = 0;
        for (int i = 0; i < this.tiers.length; i++) {
            if (this.tiers[i].activeInRuntime()) {
                maxActive = i;
            }
        }
        this.maxActiveLod = maxActive;
    }

    /** Creates an immutable compiled policy table (enforcing valid array lengths). */
    public static CompiledLodPolicyTable of(
            TierPolicy[] tiers,
            float[] tierMaxRadiiBlocks,
            float solidifyDistMeters,
            float innerCullDistMeters,
            int liveLod0MaxRadiusChunks,
            boolean netherHeightfieldEnabled,
            boolean watertightEnforced,
            boolean atomicSwapEnforced) {
        return of(
                tiers,
                tierMaxRadiiBlocks,
                solidifyDistMeters,
                innerCullDistMeters,
                DEFAULT_HOLE_FILL_START_FRACTION,
                DEFAULT_HOLE_FILL_END_FRACTION,
                DEFAULT_SHELL1_CULL_FRACTION,
                DEFAULT_SOLIDIFY_FAR_METERS,
                Stream1LodConfig.VineRetractionMode.PHASE4C_MERGE_TILING,
                liveLod0MaxRadiusChunks,
                netherHeightfieldEnabled,
                watertightEnforced,
                atomicSwapEnforced);
    }

    /**
     * Creates an immutable compiled policy table with explicit Phase 4b {@code K3b} frontier
     * fields.
     */
    public static CompiledLodPolicyTable of(
            TierPolicy[] tiers,
            float[] tierMaxRadiiBlocks,
            float solidifyDistMeters,
            float innerCullDistMeters,
            float holeFillStartFraction,
            float holeFillEndFraction,
            float shell1CullFraction,
            float solidifyFarMeters,
            Stream1LodConfig.VineRetractionMode vineRetractionMode,
            int liveLod0MaxRadiusChunks,
            boolean netherHeightfieldEnabled,
            boolean watertightEnforced,
            boolean atomicSwapEnforced) {
        Objects.requireNonNull(tiers, "tiers");
        Objects.requireNonNull(tierMaxRadiiBlocks, "tierMaxRadiiBlocks");
        if (tiers.length != TIER_COUNT || tierMaxRadiiBlocks.length != TIER_COUNT) {
            throw new IllegalArgumentException("Expected " + TIER_COUNT + " tier rows and radii");
        }
        return new CompiledLodPolicyTable(
                tiers,
                tierMaxRadiiBlocks,
                solidifyDistMeters,
                innerCullDistMeters,
                holeFillStartFraction,
                holeFillEndFraction,
                shell1CullFraction,
                solidifyFarMeters,
                vineRetractionMode,
                liveLod0MaxRadiusChunks,
                netherHeightfieldEnabled,
                watertightEnforced,
                atomicSwapEnforced);
    }

    private static CompiledLodPolicyTable createU1Default() {
        TierPolicy[] rows = new TierPolicy[TIER_COUNT];
        rows[0] =
                new TierPolicy(
                        LodTier.LOD0,
                        true,
                        GeomLevel.G0_1M,
                        OpticalTier.O0_LIVE,
                        Representation.LIVE_HYBRID,
                        0,
                        16,
                        1);
        rows[1] =
                new TierPolicy(
                        LodTier.LOD1,
                        true,
                        GeomLevel.G1_2M,
                        OpticalTier.O1_BAKED,
                        Representation.BAKED_VOXEL,
                        0,
                        8,
                        2);
        rows[2] =
                new TierPolicy(
                        LodTier.LOD2,
                        false,
                        GeomLevel.G2_4M,
                        OpticalTier.O1_BAKED,
                        Representation.INACTIVE,
                        0,
                        4,
                        4);
        rows[3] =
                new TierPolicy(
                        LodTier.LOD3,
                        false,
                        GeomLevel.G3_8M,
                        OpticalTier.O1_BAKED,
                        Representation.INACTIVE,
                        0,
                        2,
                        8);
        rows[4] =
                new TierPolicy(
                        LodTier.LOD4,
                        false,
                        GeomLevel.G4_16M,
                        OpticalTier.O1_BAKED,
                        Representation.INACTIVE,
                        2,
                        4,
                        16);
        rows[5] =
                new TierPolicy(
                        LodTier.LOD5,
                        false,
                        GeomLevel.G4_16M,
                        OpticalTier.O2_UNIFIED_TERRAIN,
                        Representation.INACTIVE,
                        2,
                        4,
                        16);
        rows[6] =
                new TierPolicy(
                        LodTier.LOD6,
                        false,
                        GeomLevel.G5_32M,
                        OpticalTier.O2_UNIFIED_TERRAIN,
                        Representation.INACTIVE,
                        4,
                        8,
                        32);
        rows[7] =
                new TierPolicy(
                        LodTier.LOD7,
                        false,
                        GeomLevel.G5_32M,
                        OpticalTier.O2_UNIFIED_TERRAIN,
                        Representation.INACTIVE,
                        4,
                        8,
                        32);
        float[] radii = {192.0f, 4096.0f, 4096.0f, 4096.0f, 8192.0f, 16384.0f, 32768.0f, 32768.0f};
        return new CompiledLodPolicyTable(
                rows,
                radii,
                DEFAULT_SOLIDIFY_DIST_METERS,
                DEFAULT_INNER_CULL_DIST_METERS,
                DEFAULT_HOLE_FILL_START_FRACTION,
                DEFAULT_HOLE_FILL_END_FRACTION,
                DEFAULT_SHELL1_CULL_FRACTION,
                DEFAULT_SOLIDIFY_FAR_METERS,
                Stream1LodConfig.VineRetractionMode.PHASE4C_MERGE_TILING,
                DEFAULT_LIVE_LOD0_MAX_RADIUS_CHUNKS,
                false,
                true,
                true);
    }

    private static CompiledLodPolicyTable createU3Default() {
        TierPolicy[] rows = new TierPolicy[TIER_COUNT];
        rows[0] =
                new TierPolicy(
                        LodTier.LOD0,
                        true,
                        GeomLevel.G0_1M,
                        OpticalTier.O0_LIVE,
                        Representation.LIVE_HYBRID,
                        0,
                        16,
                        1);
        rows[1] =
                new TierPolicy(
                        LodTier.LOD1,
                        true,
                        GeomLevel.G1_2M,
                        OpticalTier.O1_BAKED,
                        Representation.BAKED_VOXEL,
                        1,
                        16,
                        2);
        rows[2] =
                new TierPolicy(
                        LodTier.LOD2,
                        true,
                        GeomLevel.G2_4M,
                        OpticalTier.O1_BAKED,
                        Representation.SUPER_NODE,
                        2,
                        16,
                        4);
        rows[3] =
                new TierPolicy(
                        LodTier.LOD3,
                        true,
                        GeomLevel.G3_8M,
                        OpticalTier.O1_BAKED,
                        Representation.SUPER_NODE,
                        3,
                        16,
                        8);
        rows[4] =
                new TierPolicy(
                        LodTier.LOD4,
                        true,
                        GeomLevel.G4_16M,
                        OpticalTier.O1_BAKED,
                        Representation.SUPER_NODE,
                        4,
                        16,
                        16);
        rows[5] =
                new TierPolicy(
                        LodTier.LOD5,
                        false,
                        GeomLevel.G4_16M,
                        OpticalTier.O2_UNIFIED_TERRAIN,
                        Representation.INACTIVE,
                        4,
                        16,
                        16);
        rows[6] =
                new TierPolicy(
                        LodTier.LOD6,
                        false,
                        GeomLevel.G5_32M,
                        OpticalTier.O2_UNIFIED_TERRAIN,
                        Representation.INACTIVE,
                        4,
                        8,
                        32);
        rows[7] =
                new TierPolicy(
                        LodTier.LOD7,
                        false,
                        GeomLevel.G5_32M,
                        OpticalTier.O2_UNIFIED_TERRAIN,
                        Representation.INACTIVE,
                        4,
                        8,
                        32);
        float[] radii = {192.0f, 686.0f, 1372.0f, 2744.0f, 8192.0f, 16384.0f, 32768.0f, 32768.0f};
        return new CompiledLodPolicyTable(
                rows,
                radii,
                DEFAULT_SOLIDIFY_DIST_METERS,
                DEFAULT_INNER_CULL_DIST_METERS,
                DEFAULT_HOLE_FILL_START_FRACTION,
                DEFAULT_HOLE_FILL_END_FRACTION,
                DEFAULT_SHELL1_CULL_FRACTION,
                DEFAULT_SOLIDIFY_FAR_METERS,
                Stream1LodConfig.VineRetractionMode.PHASE4C_MERGE_TILING,
                DEFAULT_LIVE_LOD0_MAX_RADIUS_CHUNKS,
                false,
                true,
                true);
    }

    /** Returns the canonical Track {@code U1} 8-row policy table ({@code LOD 0..1} active). */
    public static CompiledLodPolicyTable u1Default() {
        return U1_DEFAULT;
    }

    /**
     * Returns the canonical Track {@code U3} 8-row policy table ({@code LOD 0..4} active, {@code
     * nodeShift 0..4} up to {@code 512c}).
     */
    public static CompiledLodPolicyTable u3Default() {
        return U3_DEFAULT;
    }

    public int tierCount() {
        return tiers.length;
    }

    public int maxActiveLod() {
        return maxActiveLod;
    }

    public TierPolicy tier(int lod) {
        return tiers[Math.clamp(lod, 0, TIER_COUNT - 1)];
    }

    public float tierMaxRadiusBlocks(int lod) {
        return tierMaxRadiiBlocks[Math.clamp(lod, 0, TIER_COUNT - 1)];
    }

    public float solidifyDistMeters() {
        return solidifyDistMeters;
    }

    public float innerCullDistMeters() {
        return innerCullDistMeters;
    }

    /**
     * Validated K3b unscaled Spyglass frontier holeFill4 start fraction (GPU shader enforces
     * compile-time-locked {@code 0.72}).
     */
    public float holeFillStartFraction() {
        return holeFillStartFraction;
    }

    /**
     * Validated K3b unscaled Spyglass frontier holeFill4 end fraction (GPU shader enforces
     * compile-time-locked {@code 0.85}).
     */
    public float holeFillEndFraction() {
        return holeFillEndFraction;
    }

    /**
     * Validated K3b Shell-1 cull fraction (GPU shader enforces compile-time-locked {@code 0.88}).
     */
    public float shell1CullFraction() {
        return shell1CullFraction;
    }

    public float solidifyFarMeters() {
        return solidifyFarMeters;
    }

    public Stream1LodConfig.VineRetractionMode vineRetractionMode() {
        return vineRetractionMode;
    }

    public int liveLod0MaxRadiusChunks() {
        return liveLod0MaxRadiusChunks;
    }

    public boolean netherHeightfieldEnabled() {
        return netherHeightfieldEnabled;
    }

    public boolean watertightEnforced() {
        return watertightEnforced;
    }

    public boolean atomicSwapEnforced() {
        return atomicSwapEnforced;
    }

    public boolean isActive(int lod) {
        return lod >= 0 && lod < TIER_COUNT && tiers[lod].activeInRuntime();
    }

    public int clampActiveLod(int requestedLod) {
        return Math.clamp(requestedLod, 0, maxActiveLod);
    }
}
