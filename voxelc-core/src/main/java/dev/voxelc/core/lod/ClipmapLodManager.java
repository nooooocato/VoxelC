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
 * without ever evicting the ground beneath the player, and feeds terrain-anchored vertical bounds
 * into {@link ClipmapVolume3DManager}.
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
     * projection parameters, updates camera position and terrain vertical envelope, and syncs
     * {@link ClipmapVolume3DManager} if provided.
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
            ClipmapVolume3DManager volume3D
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
        LodParameterSolver.solveClipmapRingRadiiBlocks(config, viewportHeight, absProjM11, ringRadiiBlocks);
        if (volume3D != null) {
            volume3D.updateCamera(
                    (int) Math.floor(camX),
                    (int) Math.floor(camY),
                    (int) Math.floor(camZ),
                    this.terrainMinY,
                    this.terrainMaxY);
        }
    }

    /** Returns the solved outer radius (in blocks) for Clipmap ring {@code lod ∈ [0..5]}. */
    public float ringOuterRadiusBlocks(int lod) {
        return ringRadiiBlocks[Math.clamp(lod, 0, CASCADE_COUNT - 1)];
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
        double dist3d = Math.sqrt(dx * dx + dy * dy + dz * dz);
        return selectLodWithHysteresis(dist3d, currentLod);
    }

    /**
     * Pure distance-to-LOD selector enforcing a {@code >= 2}-chunk ({@code 32}-block) hysteresis
     * band around {@code currentLod} ({@code < 0} for stateless initial selection).
     *
     * <p>Never jumps over collapsed rings whose outer radius already saturated {@code rMax}
     * (e.g. at 16-chunk render distance where {@code R_1 == R_2 == ... == R_5 == 256m}, sections
     * at {@code 260m} stay at {@code LOD 1} rather than jumping straight to {@code LOD 5}).
     */
    public int selectLodWithHysteresis(double dist3dBlocks, int currentLod) {
        int activeMaxLod = effectiveActiveMaxLod();
        if (activeMaxLod <= 0) {
            return 0;
        }
        int clampedCurrent = currentLod >= 0 ? Math.clamp(currentLod, 0, activeMaxLod) : -1;
        if (clampedCurrent < 0) {
            for (int lod = 0; lod < activeMaxLod; lod++) {
                if (dist3dBlocks <= ringRadiiBlocks[lod]) {
                    return lod;
                }
            }
            return activeMaxLod;
        }

        // Coarsen only after exceeding R_{current} + HYSTERESIS_BLOCKS
        int target = clampedCurrent;
        while (target < activeMaxLod && dist3dBlocks > (ringRadiiBlocks[target] + HYSTERESIS_BLOCKS)) {
            target++;
        }
        // Refine only after dropping below R_{target-1} - HYSTERESIS_BLOCKS
        while (target > 0 && dist3dBlocks < Math.max(0.0f, ringRadiiBlocks[target - 1] - HYSTERESIS_BLOCKS)) {
            target--;
        }
        return target;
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
