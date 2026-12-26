package dev.voxelc.schema.layout;

/**
 * Shared FOV focal-gain constants used by both GPU frame uniform packing ({@code voxelc-core}) and
 * pure-JDK LOD distance solvers ({@code voxelc-lod}).
 */
public final class LodFocalConstants {

    /**
     * Reference Y-axis focal length {@code P[1][1] = 1 / tan(70 deg / 2)} at vanilla 70 deg FOV.
     */
    public static final float REFERENCE_FOCAL_P11 = (float) (1.0 / Math.tan(Math.toRadians(35.0)));

    /** Minimum FOV focal-length gain clamp (prevents foot-level clutter culling at wide FOV). */
    public static final float MIN_LOD_FOCAL_GAIN = 0.125f;

    /** Maximum FOV focal-length gain clamp (covers spyglass ~10x-16x zoom cleanly). */
    public static final float MAX_LOD_FOCAL_GAIN = 16.0f;

    private LodFocalConstants() {}
}
