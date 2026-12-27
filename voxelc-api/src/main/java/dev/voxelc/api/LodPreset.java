package dev.voxelc.api;

/**
 * Closed catalog of Band-1/Band-2 LOD presets (Track U2 FR-4).
 *
 * <p>{@link #PERFORMANCE} is the sole preset enabling the {@code 16c} live {@code LOD 0} radius cap
 * ({@code liveLod0MaxRadius = 16}) by default; higher presets keep {@code R_live} tied strictly to
 * Vanilla Render Distance ({@code K3c}). {@link #CUSTOM} represents any user-tuned deviation from
 * the 4 curated presets.
 */
public enum LodPreset {
    PERFORMANCE(0, 128, 2.0f, 0, 16),
    BALANCED_256(1, 256, 1.5f, 1, 0),
    EPIC_1024(2, 1024, 1.25f, 2, 0),
    VISTA_2048(3, 2048, 1.0f, 2, 0),
    CUSTOM(4, 256, 1.5f, 1, 0);

    private final int configOrdinal;
    private final int horizonDistanceChunks;
    private final float qualityErrorPx;
    private final int vegetationQuality;
    private final int liveLod0MaxRadiusChunks;

    LodPreset(
            int configOrdinal,
            int horizonDistanceChunks,
            float qualityErrorPx,
            int vegetationQuality,
            int liveLod0MaxRadiusChunks) {
        this.configOrdinal = configOrdinal;
        this.horizonDistanceChunks = horizonDistanceChunks;
        this.qualityErrorPx = qualityErrorPx;
        this.vegetationQuality = vegetationQuality;
        this.liveLod0MaxRadiusChunks = liveLod0MaxRadiusChunks;
    }

    public int configOrdinal() {
        return configOrdinal;
    }

    public int horizonDistanceChunks() {
        return horizonDistanceChunks;
    }

    public float qualityErrorPx() {
        return qualityErrorPx;
    }

    public int vegetationQuality() {
        return vegetationQuality;
    }

    /**
     * Optional live {@code LOD 0} cap in chunks ({@code 16} for {@link #PERFORMANCE}, {@code 0} =
     * uncapped).
     */
    public int liveLod0MaxRadiusChunks() {
        return liveLod0MaxRadiusChunks;
    }

    private static final LodPreset[] VALUES = values();

    public static LodPreset fromOrdinal(int ordinal) {
        for (LodPreset preset : VALUES) {
            if (preset.configOrdinal == ordinal) {
                return preset;
            }
        }
        return BALANCED_256;
    }
}
