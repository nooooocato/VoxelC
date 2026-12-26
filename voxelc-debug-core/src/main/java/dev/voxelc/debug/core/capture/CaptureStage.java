package dev.voxelc.debug.core.capture;

/** Canonical pre-composite color/depth capture stages across World + Hand execution. */
public enum CaptureStage {
    AFTER_SEED("1_after_seed"),
    AFTER_BLIT_OPAQUE("2_after_blit_opaque"),
    AFTER_SKY_CLOUDS("3_after_sky_clouds"),
    AFTER_TRANSLUCENT("4_after_translucent"),
    AFTER_HAND("5_after_hand");

    private final String fileStem;

    CaptureStage(String fileStem) {
        this.fileStem = fileStem;
    }

    /**
     * @return canonical file stem (e.g. {@code "1_after_seed"}).
     */
    public String fileStem() {
        return fileStem;
    }
}
