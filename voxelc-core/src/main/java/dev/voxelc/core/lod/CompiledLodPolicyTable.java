package dev.voxelc.core.lod;

import java.util.Objects;

/**
 * Eight-row Unified LOD Policy Table ({@code LOD 0..7}, {@code §1.7} SSOT) separating orthogonal
 * geometric scale, optical evaluation tier, representation, and octree node shift
 * ({@code [DEC-20261210-01]}).
 *
 * <p>Track {@code U1} activates strictly {@link LodTier#LOD0} ({@code 1 m LIVE_HYBRID}) and
 * {@link LodTier#LOD1} ({@code 2 m BAKED_VOXEL}, {@code 16 m^3}); tiers {@code LOD 2..7} remain
 * declared as schema slots with {@code activeInRuntime = false} until Tracks {@code U3}/{@code U3.5}.
 */
public final class CompiledLodPolicyTable {

    /** Total number of LOD tiers in the canonical {@code 0..7} table. */
    public static final int TIER_COUNT = 8;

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
            int cellDimMeters
    ) {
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

    private final TierPolicy[] tiers;
    private final int maxActiveLod;

    private CompiledLodPolicyTable(TierPolicy[] tiers) {
        this.tiers = tiers.clone();
        int maxActive = 0;
        for (int i = 0; i < this.tiers.length; i++) {
            if (this.tiers[i].activeInRuntime()) {
                maxActive = i;
            }
        }
        this.maxActiveLod = maxActive;
    }

    private static CompiledLodPolicyTable createU1Default() {
        TierPolicy[] rows = new TierPolicy[TIER_COUNT];
        rows[0] = new TierPolicy(LodTier.LOD0, true, GeomLevel.G0_1M, OpticalTier.O0_LIVE,
                Representation.LIVE_HYBRID, 0, 16, 1);
        rows[1] = new TierPolicy(LodTier.LOD1, true, GeomLevel.G1_2M, OpticalTier.O1_BAKED,
                Representation.BAKED_VOXEL, 0, 8, 2);
        rows[2] = new TierPolicy(LodTier.LOD2, false, GeomLevel.G2_4M, OpticalTier.O1_BAKED,
                Representation.INACTIVE, 0, 4, 4);
        rows[3] = new TierPolicy(LodTier.LOD3, false, GeomLevel.G3_8M, OpticalTier.O1_BAKED,
                Representation.INACTIVE, 0, 2, 8);
        rows[4] = new TierPolicy(LodTier.LOD4, false, GeomLevel.G4_16M, OpticalTier.O1_BAKED,
                Representation.INACTIVE, 2, 4, 16);
        rows[5] = new TierPolicy(LodTier.LOD5, false, GeomLevel.G4_16M, OpticalTier.O2_UNIFIED_TERRAIN,
                Representation.INACTIVE, 2, 4, 16);
        rows[6] = new TierPolicy(LodTier.LOD6, false, GeomLevel.G5_32M, OpticalTier.O2_UNIFIED_TERRAIN,
                Representation.INACTIVE, 4, 8, 32);
        rows[7] = new TierPolicy(LodTier.LOD7, false, GeomLevel.G5_32M, OpticalTier.O2_UNIFIED_TERRAIN,
                Representation.INACTIVE, 4, 8, 32);
        return new CompiledLodPolicyTable(rows);
    }

    /** Returns the canonical Track {@code U1} 8-row policy table ({@code LOD 0..1} active). */
    public static CompiledLodPolicyTable u1Default() {
        return U1_DEFAULT;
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

    public boolean isActive(int lod) {
        return lod >= 0 && lod < TIER_COUNT && tiers[lod].activeInRuntime();
    }

    public int clampActiveLod(int requestedLod) {
        return Math.clamp(requestedLod, 0, maxActiveLod);
    }
}
