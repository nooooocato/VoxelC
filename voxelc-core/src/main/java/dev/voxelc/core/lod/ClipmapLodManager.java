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

    /** Default cross-fade duration in seconds when transitioning between adjacent Clipmap rings. */
    public static final float DEFAULT_CROSSFADE_SECONDS = 0.25f;

    private final float[] ringRadiiBlocks = new float[CASCADE_COUNT];
    private double camX;
    private double camY;
    private double camZ;
    private int maxLod = CASCADE_COUNT - 1;
    private float maxHorizontalRadiusBlocks = 128.0f * 16.0f;
    private int terrainMinY = -64;
    private int terrainMaxY = 320;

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
        this.maxHorizontalRadiusBlocks = Math.max(32.0f, config.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE) * 16.0f);
        if (observedTerrainMaxY >= observedTerrainMinY) {
            this.terrainMinY = observedTerrainMinY;
            this.terrainMaxY = observedTerrainMaxY;
        }
        float vanillaRdBlocks = Math.max(0, vanillaRenderDistanceChunks) * 16.0f;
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

    public int terrainMinY() {
        return terrainMinY;
    }

    public int terrainMaxY() {
        return terrainMaxY;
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
     * Selects the target Clipmap LOD {@code [0..maxLod]} for section {@code (sx, sy, sz)} using
     * 3D Euclidean distance from the camera with {@code >= 2}-chunk ({@code 32}-block) hysteresis
     * around {@code currentLod} ({@code < 0} for initial selection without hysteresis).
     *
     * <p>Because coverage is 2D XZ cylindrical while LOD selection uses 3D Euclidean distance,
     * flying at {@code Y = 400..1000} smoothly coarsens ground below to {@code LOD 1/2} instead of
     * evicting ground sections.
     */
    public int selectSectionLod(int sx, int sy, int sz, int currentLod) {
        double centerX = (sx << 4) + 8.0;
        double centerY = (sy << 4) + 8.0;
        double centerZ = (sz << 4) + 8.0;
        double dx = centerX - camX;
        double dy = centerY - camY;
        double dz = centerZ - camZ;
        double horizDist = Math.hypot(dx, dz);
        double dist3d = Math.sqrt(dx * dx + dy * dy + dz * dz);
        return selectLodWithHysteresis(horizDist, dist3d, currentLod);
    }

    /**
     * Cylindrical-floor + 3D-horizon LOD selector:
     * <ul>
     *   <li>Inside {@code horizDistBlocks <= R0_xz}, strictly enforces {@code LOD 0} regardless of altitude.</li>
     *   <li>Outward {@code LOD 0 -> 1} transition occurs only after {@code horizDistBlocks > R0_xz + 32m},
     *       giving a full 2-chunk hysteresis band without ever placing {@code LOD >= 1} inside Vanilla RD.</li>
     *   <li>Outside Vanilla RD, {@code LOD 1 <-> LOD 2 <-> LOD 3} select by 3D Euclidean distance
     *       with {@code >= 32m} hysteresis.</li>
     * </ul>
     */
    public int selectLodWithHysteresis(double horizDistBlocks, double dist3dBlocks, int currentLod) {
        int activeMaxLod = effectiveActiveMaxLod();
        if (activeMaxLod <= 0) {
            return 0;
        }
        double r0 = ringRadiiBlocks[0];
        int clampedCurrent = currentLod >= 0 ? Math.clamp(currentLod, 0, activeMaxLod) : -1;
        if (clampedCurrent < 0) {
            if (horizDistBlocks <= r0) {
                return 0;
            }
            for (int lod = 1; lod < activeMaxLod; lod++) {
                if (dist3dBlocks <= ringRadiiBlocks[lod]) {
                    return lod;
                }
            }
            return activeMaxLod;
        }

        if (horizDistBlocks <= r0) {
            return 0;
        }

        int target = clampedCurrent;
        if (target == 0) {
            if (horizDistBlocks <= r0 + HYSTERESIS_BLOCKS) {
                return 0;
            }
            target = 1;
            while (target < activeMaxLod && dist3dBlocks > (ringRadiiBlocks[target] + HYSTERESIS_BLOCKS)) {
                target++;
            }
            return target;
        }

        while (target < activeMaxLod && dist3dBlocks > (ringRadiiBlocks[target] + HYSTERESIS_BLOCKS)) {
            target++;
        }
        while (target > 1 && dist3dBlocks < Math.max(0.0f, ringRadiiBlocks[target - 1] - HYSTERESIS_BLOCKS)) {
            target--;
        }
        return target;
    }

    public int selectLodWithHysteresis(double dist3dBlocks, int currentLod) {
        return selectLodWithHysteresis(dist3dBlocks, dist3dBlocks, currentLod);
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

    /**
     * Computes packed {@code SectionMetaLayout} fade bits ({@code fadePhase8} in {@code [0..255]}
     * + {@code fadeIn} flag) for smooth IGN blue-noise Clipmap ring transitions.
     */
    public static int packTransitionFade(float elapsedSeconds, float durationSeconds, boolean fadeIn) {
        float dur = Math.max(1e-3f, durationSeconds);
        float t = Math.clamp(elapsedSeconds / dur, 0.0f, 1.0f);
        int phase8 = Math.round(t * 255.0f);
        return ((phase8 & SectionMetaLayout.FADE_PHASE_MASK) << SectionMetaLayout.FADE_PHASE_SHIFT)
                | (fadeIn ? SectionMetaLayout.FLAG_FADE_IN : 0);
    }
}
