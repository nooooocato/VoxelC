package dev.voxelc.core.lod;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.layout.SectionMetaLayout;
import java.util.Objects;

/**
 * 2D XZ cylindrical full-height Clipmap Voxel LOD manager ({@code LOD 0..3}, {@code FR-5}).
 *
 * <p>Covers every world section vertically across {@code [minSecY..maxSecY]} within the 2D XZ
 * horizon {@code R_max}, selecting each section's Clipmap ring via 3D Euclidean distance with a
 * {@code >= 2}-chunk ({@code 32}-block) hysteresis band driven by {@link LodParameterSolver}.
 * High-altitude flight ({@code Y = 320..1000}) smoothly shifts ground below to {@code LOD 1..3}
 * without ever evicting the ground beneath the player.
 */
public final class ClipmapLodManager {

    /** Number of Clipmap LOD cascades ({@code 0..3}). */
    public static final int CASCADE_COUNT = LodParameterSolver.CLIPMAP_CASCADE_COUNT;

    /** Minimum hysteresis band in blocks ({@code 2} chunks = {@code 32} blocks) preventing ring thrashing. */
    public static final float HYSTERESIS_BLOCKS = 32.0f;

    private final CompiledLodPolicyTable policyTable = CompiledLodPolicyTable.u3Default();
    private final float[] ringRadiiBlocks = new float[CASCADE_COUNT];
    private double camX;
    private double camY;
    private double camZ;
    private int maxLod = CASCADE_COUNT - 1;
    private float maxHorizontalRadiusBlocks = 128.0f * 16.0f;
    private int terrainMinY = -64;
    private int terrainMaxY = 320;
    private volatile boolean subterraneanMode;

    public ClipmapLodManager() {
        LodParameterSolver.solveClipmapRingRadiiBlocks(
                ConfigTable.defaults(), 1440, 1.428148f, ringRadiiBlocks);
    }

    /**
     * Re-solves optical Clipmap ring radii {@code R_0..R_5} from {@link ConfigTable} and camera
     * projection parameters and updates camera position and terrain vertical envelope.
     */
    public void updateFrame(
            ConfigTable config,
            int viewportHeight,
            float absProjM11,
            double camX,
            double camY,
            double camZ,
            int observedTerrainMinY,
            int observedTerrainMaxY
    ) {
        updateFrame(config, viewportHeight, absProjM11, camX, camY, camZ,
                observedTerrainMinY, observedTerrainMaxY, 12);
    }

    /**
     * Re-solves optical Clipmap ring radii {@code R_0..R_3} with an explicit Vanilla render
     * distance floor in chunks.
     */
    public void updateFrame(
            ConfigTable config,
            int viewportHeight,
            float absProjM11,
            double camX,
            double camY,
            double camZ,
            int observedTerrainMinY,
            int observedTerrainMaxY,
            int vanillaRenderDistanceChunks
    ) {
        Objects.requireNonNull(config, "config");
        this.camX = camX;
        this.camY = camY;
        this.camZ = camZ;
        this.maxLod = Math.clamp(config.getInt(ConfigKey.CLIPMAP_MAX_LOD), 0, CASCADE_COUNT - 1);
        this.maxHorizontalRadiusBlocks = Math.max(
                32.0f, LodParameterSolver.effectiveHorizonDistanceChunks(config) * 16.0f);
        if (observedTerrainMaxY >= observedTerrainMinY) {
            this.terrainMinY = observedTerrainMinY;
            this.terrainMaxY = observedTerrainMaxY;
        }
        float vanillaRdBlocks = vanillaRenderDistanceChunks > 0
                ? LodParameterSolver.solveEffectiveLiveLod0RadiusBlocks(config, vanillaRenderDistanceChunks)
                : 0.0f;
        LodParameterSolver.solveClipmapRingRadiiBlocks(
                config, viewportHeight, absProjM11, vanillaRdBlocks, ringRadiiBlocks);
    }

    /** Returns the solved outer radius (in blocks) for Clipmap ring {@code lod ∈ [0..5]}. */
    public float ringOuterRadiusBlocks(int lod) {
        return ringRadiiBlocks[Math.clamp(lod, 0, CASCADE_COUNT - 1)];
    }

    /**
     * Returns {@code true} if {@code dist3dBlocks} lies within the fixed {@code R_1} translucent
     * optical transition radius (driving {@code ITranslucentOperator -> MAT_CLASS_WATER} handoff
     * independently of Vanilla's live render distance).
     */
    public boolean isWithinTranslucentOpticalRadius(double dist3dBlocks) {
        return dist3dBlocks <= ringRadiiBlocks[1];
    }

    /** Copies the 6 solved Clipmap ring radii into {@code out6} without allocating. */
    public void copyRingRadiiBlocks(float[] out6) {
        System.arraycopy(ringRadiiBlocks, 0, out6, 0, CASCADE_COUNT);
    }

    public int maxLod() {
        return maxLod;
    }

    public float maxHorizontalRadiusBlocks() {
        return maxHorizontalRadiusBlocks;
    }

    /** Returns the compiled Track {@code U1} 8-row LOD policy table backing this clipmap manager. */
    public CompiledLodPolicyTable policyTable() {
        return policyTable;
    }

    public int terrainMinY() {
        return terrainMinY;
    }

    public int terrainMaxY() {
        return terrainMaxY;
    }

    /** Enables or disables subterranean 3D Euclidean Clipmap ring evaluation ({@code U3.1 Task 5.4}). */
    public void setSubterraneanMode(boolean subterraneanMode) {
        this.subterraneanMode = subterraneanMode;
    }

    /** Returns {@code true} when subterranean 3D Euclidean Clipmap ring selection is active. */
    public boolean isSubterraneanMode() {
        return subterraneanMode;
    }

    /**
     * Returns {@code true} when the camera has no direct sky access and lies at least {@code 16 m}
     * beneath the column's solid roof heightmap (preventing false triggers under open canopies/awnings).
     */
    public static boolean isCameraUnderSolidRoof(
            boolean hasDirectSkyAbove, int camBlockY, int solidRoofTopY) {
        return !hasDirectSkyAbove
                && solidRoofTopY != Integer.MIN_VALUE
                && solidRoofTopY >= camBlockY + 16;
    }

    /**
     * Returns {@code true} if section {@code (sx, sy, sz)} lies inside the 2D XZ cylindrical
     * full-height coverage volume {@code [minSecY..maxSecY]} regardless of {@code camY} altitude.
     */
    public boolean isWithinCylindricalCoverage(int sx, int sy, int sz, int minSecY, int maxSecY) {
        if (sy < minSecY || sy > maxSecY) {
            return false;
        }
        double centerX = (sx << 4) + 8.0;
        double centerZ = (sz << 4) + 8.0;
        double dx = centerX - camX;
        double dz = centerZ - camZ;
        double horizDistSq = dx * dx + dz * dz;
        double maxR = maxHorizontalRadiusBlocks + HYSTERESIS_BLOCKS;
        return horizDistSq <= maxR * maxR;
    }

    /**
     * 2D XZ cylindrical concentric-ring LOD selector with {@code >= 32m} hysteresis:
     * <ul>
     *   <li>Inside {@code horizDistBlocks <= R0_xz}, strictly enforces {@code LOD 0} regardless of altitude.</li>
     *   <li>Outward {@code LOD 0 -> 1} transition occurs only after {@code horizDistBlocks > R0_xz + 32m},
     *       giving a full 2-chunk hysteresis band without ever placing {@code LOD >= 1} inside Vanilla RD.</li>
     *   <li>Outside Vanilla RD, {@code LOD 1 <-> LOD 2 <-> LOD 3} also use 2D XZ cylindrical distance
     *       with {@code >= 32m} hysteresis so high-altitude flight never collapses {@code LOD 1} or causes
     *       elevation-dependent green/yellow jagged bands across mountains and valleys.</li>
     * </ul>
     */
    public int selectLodWithHysteresis(double horizDistBlocks, double dist3dBlocks, int currentLod) {
        return selectLodWithHysteresis(horizDistBlocks, dist3dBlocks, currentLod, subterraneanMode);
    }

    /**
     * Selects target Clipmap LOD with {@code >= 32m} hysteresis using 3D Euclidean distance when
     * {@code subterranean} is {@code true}, or 2D XZ cylindrical distance on/above the surface.
     */
    public int selectLodWithHysteresis(
            double horizDistBlocks, double dist3dBlocks, int currentLod, boolean subterranean) {
        int activeMaxLod = effectiveActiveMaxLod();
        if (activeMaxLod <= 0) {
            return 0;
        }
        double r0 = ringRadiiBlocks[0];
        double ringDist = subterranean ? Math.max(0.0, dist3dBlocks) : horizDistBlocks;
        int clampedCurrent = currentLod >= 0 ? Math.clamp(currentLod, 0, activeMaxLod) : -1;
        if (clampedCurrent < 0) {
            return selectBaseLod(ringDist, ringRadiiBlocks, activeMaxLod);
        }

        if (ringDist <= r0) {
            return 0;
        }

        int target = clampedCurrent;
        if (target == 0) {
            if (ringDist <= r0 + HYSTERESIS_BLOCKS) {
                return 0;
            }
            target = 1;
            while (target < activeMaxLod && ringDist > (ringRadiiBlocks[target] + HYSTERESIS_BLOCKS)) {
                target++;
            }
            return target;
        }

        while (target < activeMaxLod && ringDist > (ringRadiiBlocks[target] + HYSTERESIS_BLOCKS)) {
            target++;
        }
        while (target > 1 && ringDist < Math.max(0.0f, ringRadiiBlocks[target - 1] - HYSTERESIS_BLOCKS)) {
            target--;
        }
        return target;
    }

    public int selectLodWithHysteresis(double dist3dBlocks, int currentLod) {
        return selectLodWithHysteresis(dist3dBlocks, dist3dBlocks, currentLod);
    }

    /**
     * Stateless base Clipmap ring selection ({@code [0..maxActiveLod]}) without hysteresis.
     * Shared SSOT between {@link #selectLodWithHysteresis} and debug telemetry snapshotters.
     */
    public static int selectBaseLod(double ringDist, float[] ringRadiiBlocks, int maxActiveLod) {
        int cap = Math.clamp(maxActiveLod, 0, CASCADE_COUNT - 1);
        if (cap <= 0 || ringRadiiBlocks == null || ringRadiiBlocks.length == 0) {
            return 0;
        }
        int limit = Math.min(cap, ringRadiiBlocks.length);
        for (int lod = 0; lod < limit; lod++) {
            if (ringDist <= ringRadiiBlocks[lod]) {
                return lod;
            }
        }
        return limit;
    }

    /** Returns the highest distinct Clipmap ring before {@code ringRadiiBlocks} saturates at {@code rMax}. */
    public int effectiveActiveMaxLod() {
        int limit = Math.clamp(maxLod, 0, CASCADE_COUNT - 1);
        for (int lod = 0; lod < limit; lod++) {
            if (ringRadiiBlocks[lod] >= maxHorizontalRadiusBlocks - 1e-3f) {
                return lod;
            }
        }
        return limit;
    }
}
