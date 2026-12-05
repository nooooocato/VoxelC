package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * {@code SkyAndCloudUniforms} buffer layout (320 bytes = 20x {@code vec4}, 16-byte aligned,
 * {@code std430}) used exclusively by the dedicated GPU skybox and cloud raymarch compute pass.
 */
public final class SkyAndCloudUniformsLayout {

    /** Size in bytes of {@code SkyAndCloudUniforms}. */
    public static final int BYTE_SIZE = 320;
    /** Alignment in bytes of {@code SkyAndCloudUniforms}. */
    public static final int ALIGNMENT = 16;

    /** Sky mode 0: Nether / no skybox (uniform background fog color). */
    public static final int SKY_MODE_NONE = 0;
    /** Sky mode 1: Overworld (sky gradient, sunset fan, dark void disc, stars, sun, moon). */
    public static final int SKY_MODE_OVERWORLD = 1;
    /** Sky mode 2: End (tiled end sky + end flash starburst). */
    public static final int SKY_MODE_END = 2;
    /** Sky mode 3: Disabled (leave transparent sky pixels untouched for vanilla/debug). */
    public static final int SKY_MODE_DISABLED = 3;

    /** Bit 0: render dark void disc below Overworld horizon. */
    public static final int FLAG_DARK_DISC = 1 << 0;
    /** Bit 1: render 3D/2D clouds. */
    public static final int FLAG_CLOUDS_ENABLED = 1 << 1;
    /** Bit 2: render extruded 3D fancy clouds (unset = 2D flat clouds). */
    public static final int FLAG_CLOUDS_FANCY = 1 << 2;

    /** Sentinel bindless slot indicating no bound texture. */
    public static final int NO_TEX_SLOT = 0xFFFFFFFF;

    /** Default Overworld cloud cell size in world blocks. */
    public static final float DEFAULT_CLOUD_CELL_SIZE = 12.0f;
    /** Default Overworld fancy cloud thickness in world blocks. */
    public static final float DEFAULT_CLOUD_THICKNESS = 4.0f;
    /** Default sun half-extent ratio at unit celestial distance (30 / 100). */
    public static final float DEFAULT_SUN_HALF_EXTENT = 0.30f;
    /** Default moon half-extent ratio at unit celestial distance (20 / 100). */
    public static final float DEFAULT_MOON_HALF_EXTENT = 0.20f;

    public static final int OFFSET_INV_CAM_REL_VIEW_PROJ = 0;
    public static final int OFFSET_SKY_COLOR_AND_MODE = 64;
    public static final int OFFSET_SUNRISE_COLOR = 80;
    public static final int OFFSET_SUN_DIR_AND_RAIN = 96;
    public static final int OFFSET_MOON_DIR_AND_PHASE = 112;
    public static final int OFFSET_STAR_RIGHT_AND_BRIGHT = 128;
    public static final int OFFSET_STAR_UP_AND_HORIZON = 144;
    public static final int OFFSET_STAR_FWD_AND_FLAGS = 160;
    public static final int OFFSET_CLOUD_COLOR = 176;
    public static final int OFFSET_CLOUD_PARAMS = 192;
    public static final int OFFSET_CLOUD_GRID_AND_DIST = 208;
    public static final int OFFSET_END_FLASH_AND_SUN_ANGLE = 224;
    public static final int OFFSET_SUN_UV_RECT = 240;
    public static final int OFFSET_MOON_UV_RECT = 256;
    public static final int OFFSET_END_FLASH_UV_RECT = 272;
    public static final int OFFSET_TEX_SLOTS = 288;
    public static final int OFFSET_CLOUD_GEOM_PARAMS = 304;

    private static final float[] IDENTITY_4X4 = {
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
    };

    private SkyAndCloudUniformsLayout() {
    }

    /** Sky gradient, sunrise, horizon bias, mode, and feature flags. */
    public record SkyAtmosphere(
            float skyR, float skyG, float skyB, int skyMode,
            float sunriseR, float sunriseG, float sunriseB, float sunriseA,
            float horizonBias, int flags
    ) {
        public static final SkyAtmosphere DISABLED = new SkyAtmosphere(
                0f, 0f, 0f, SKY_MODE_DISABLED, 0f, 0f, 0f, 0f, 0f, 0);
    }

    /** Sun, moon, rain brightness, and End flash lighting directions. */
    public record CelestialLighting(
            float sunDirX, float sunDirY, float sunDirZ, float rainBrightness,
            float moonDirX, float moonDirY, float moonDirZ, int moonPhase,
            float sunAngleRad, float endFlashIntensity,
            float endFlashDirX, float endFlashDirY, float endFlashDirZ
    ) {
        public static final CelestialLighting DEFAULT = new CelestialLighting(
                0f, 1f, 0f, 0f, 0f, -1f, 0f, 0, 0f, 0f, 0f, 0f, 1f);
    }

    /** Orthonormal starfield basis and brightness scalar. */
    public record StarBasis(
            float rightX, float rightY, float rightZ, float brightness,
            float upX, float upY, float upZ,
            float fwdX, float fwdY, float fwdZ
    ) {
        public static final StarBasis DEFAULT = new StarBasis(
                1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f);
    }

    /** Cloud color, height, scrolling wrap, grid dimensions, distance, and 3D DDA geometry. */
    public record CloudConfig(
            float r, float g, float b, float a,
            float height, float camPosY, float wrapX, float wrapZ,
            float texW, float texH, float maxDistBlocks,
            float cellSize, float thickness
    ) {
        public static final CloudConfig DEFAULT = new CloudConfig(
                0f, 0f, 0f, 0f, 192f, 70f, 0f, 0f, 256f, 256f, 384f,
                DEFAULT_CLOUD_CELL_SIZE, DEFAULT_CLOUD_THICKNESS);
    }

    /** Celestial sprite UV rectangles, bindless texture slots, and celestial half-extents. */
    public record CelestialSprites(
            float sunU0, float sunV0, float sunU1, float sunV1,
            float moonU0, float moonV0, float moonU1, float moonV1,
            float endFlashU0, float endFlashV0, float endFlashU1, float endFlashV1,
            int celestialsSlot, int endSkySlot, int cloudsTexSlot, int reserved0,
            float sunHalfExtent, float moonHalfExtent
    ) {
        public static final CelestialSprites DEFAULT = new CelestialSprites(
                0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
                NO_TEX_SLOT, NO_TEX_SLOT, NO_TEX_SLOT, 0,
                DEFAULT_SUN_HALF_EXTENT, DEFAULT_MOON_HALF_EXTENT);
    }

    /**
     * Immutable CPU mirror of the 320-byte {@code SkyAndCloudUniforms} GPU uniform block,
     * decomposed into 5 cohesive domain sub-records.
     */
    public record SkyAndCloudUniforms(
            float[] invCamRelViewProj,
            SkyAtmosphere atmosphere,
            CelestialLighting lighting,
            StarBasis stars,
            CloudConfig clouds,
            CelestialSprites sprites
    ) {
        public SkyAndCloudUniforms {
            Objects.requireNonNull(invCamRelViewProj, "invCamRelViewProj");
            if (invCamRelViewProj.length != 16) {
                throw new IllegalArgumentException("invCamRelViewProj must have 16 floats");
            }
            invCamRelViewProj = Arrays.copyOf(invCamRelViewProj, 16);
            Objects.requireNonNull(atmosphere, "atmosphere");
            Objects.requireNonNull(lighting, "lighting");
            Objects.requireNonNull(stars, "stars");
            Objects.requireNonNull(clouds, "clouds");
            Objects.requireNonNull(sprites, "sprites");
        }

        @Override
        public float[] invCamRelViewProj() {
            return Arrays.copyOf(invCamRelViewProj, 16);
        }

        /** @deprecated Use {@link SkyAndCloudUniformsLayout#builder()} or grouped sub-record constructor. */
        @Deprecated(forRemoval = true)
        public SkyAndCloudUniforms(
                float[] invCamRelViewProj,
                float skyR, float skyG, float skyB, int skyMode,
                float sunriseR, float sunriseG, float sunriseB, float sunriseA,
                float sunDirX, float sunDirY, float sunDirZ, float rainBrightness,
                float moonDirX, float moonDirY, float moonDirZ, int moonPhase,
                float starRightX, float starRightY, float starRightZ, float starBrightness,
                float starUpX, float starUpY, float starUpZ, float horizonBias,
                float starFwdX, float starFwdY, float starFwdZ, int flags,
                float cloudR, float cloudG, float cloudB, float cloudA,
                float cloudHeight, float camPosY, float cloudWrapX, float cloudWrapZ,
                float cloudTexW, float cloudTexH, float cloudMaxDistBlocks, float endFlashIntensity,
                float endFlashDirX, float endFlashDirY, float endFlashDirZ, float sunAngleRad,
                float sunU0, float sunV0, float sunU1, float sunV1,
                float moonU0, float moonV0, float moonU1, float moonV1,
                float endFlashU0, float endFlashV0, float endFlashU1, float endFlashV1,
                int celestialsSlot, int endSkySlot, int cloudsTexSlot, int reserved0
        ) {
            this(invCamRelViewProj,
                    skyR, skyG, skyB, skyMode, sunriseR, sunriseG, sunriseB, sunriseA,
                    sunDirX, sunDirY, sunDirZ, rainBrightness, moonDirX, moonDirY, moonDirZ, moonPhase,
                    starRightX, starRightY, starRightZ, starBrightness, starUpX, starUpY, starUpZ, horizonBias,
                    starFwdX, starFwdY, starFwdZ, flags, cloudR, cloudG, cloudB, cloudA,
                    cloudHeight, camPosY, cloudWrapX, cloudWrapZ, cloudTexW, cloudTexH, cloudMaxDistBlocks,
                    endFlashIntensity, endFlashDirX, endFlashDirY, endFlashDirZ, sunAngleRad,
                    sunU0, sunV0, sunU1, sunV1, moonU0, moonV0, moonU1, moonV1,
                    endFlashU0, endFlashV0, endFlashU1, endFlashV1,
                    celestialsSlot, endSkySlot, cloudsTexSlot, reserved0,
                    DEFAULT_CLOUD_CELL_SIZE, DEFAULT_CLOUD_THICKNESS,
                    DEFAULT_SUN_HALF_EXTENT, DEFAULT_MOON_HALF_EXTENT);
        }

        /** @deprecated Use {@link SkyAndCloudUniformsLayout#builder()} or grouped sub-record constructor. */
        @Deprecated(forRemoval = true)
        public SkyAndCloudUniforms(
                float[] invCamRelViewProj,
                float skyR, float skyG, float skyB, int skyMode,
                float sunriseR, float sunriseG, float sunriseB, float sunriseA,
                float sunDirX, float sunDirY, float sunDirZ, float rainBrightness,
                float moonDirX, float moonDirY, float moonDirZ, int moonPhase,
                float starRightX, float starRightY, float starRightZ, float starBrightness,
                float starUpX, float starUpY, float starUpZ, float horizonBias,
                float starFwdX, float starFwdY, float starFwdZ, int flags,
                float cloudR, float cloudG, float cloudB, float cloudA,
                float cloudHeight, float camPosY, float cloudWrapX, float cloudWrapZ,
                float cloudTexW, float cloudTexH, float cloudMaxDistBlocks, float endFlashIntensity,
                float endFlashDirX, float endFlashDirY, float endFlashDirZ, float sunAngleRad,
                float sunU0, float sunV0, float sunU1, float sunV1,
                float moonU0, float moonV0, float moonU1, float moonV1,
                float endFlashU0, float endFlashV0, float endFlashU1, float endFlashV1,
                int celestialsSlot, int endSkySlot, int cloudsTexSlot, int reserved0,
                float cloudCellSize, float cloudThickness, float sunHalfExtent, float moonHalfExtent
        ) {
            this(invCamRelViewProj,
                    new SkyAtmosphere(skyR, skyG, skyB, skyMode, sunriseR, sunriseG, sunriseB, sunriseA, horizonBias, flags),
                    new CelestialLighting(sunDirX, sunDirY, sunDirZ, rainBrightness,
                            moonDirX, moonDirY, moonDirZ, moonPhase, sunAngleRad,
                            endFlashIntensity, endFlashDirX, endFlashDirY, endFlashDirZ),
                    new StarBasis(starRightX, starRightY, starRightZ, starBrightness,
                            starUpX, starUpY, starUpZ, starFwdX, starFwdY, starFwdZ),
                    new CloudConfig(cloudR, cloudG, cloudB, cloudA, cloudHeight, camPosY,
                            cloudWrapX, cloudWrapZ, cloudTexW, cloudTexH, cloudMaxDistBlocks,
                            cloudCellSize, cloudThickness),
                    new CelestialSprites(sunU0, sunV0, sunU1, sunV1, moonU0, moonV0, moonU1, moonV1,
                            endFlashU0, endFlashV0, endFlashU1, endFlashV1,
                            celestialsSlot, endSkySlot, cloudsTexSlot, reserved0,
                            sunHalfExtent, moonHalfExtent));
        }

        // ---- Transitional @Deprecated(forRemoval = true) flat getters until Track E ----
        @Deprecated(forRemoval = true) public float skyR() { return atmosphere.skyR(); }
        @Deprecated(forRemoval = true) public float skyG() { return atmosphere.skyG(); }
        @Deprecated(forRemoval = true) public float skyB() { return atmosphere.skyB(); }
        @Deprecated(forRemoval = true) public int skyMode() { return atmosphere.skyMode(); }
        @Deprecated(forRemoval = true) public float sunriseR() { return atmosphere.sunriseR(); }
        @Deprecated(forRemoval = true) public float sunriseG() { return atmosphere.sunriseG(); }
        @Deprecated(forRemoval = true) public float sunriseB() { return atmosphere.sunriseB(); }
        @Deprecated(forRemoval = true) public float sunriseA() { return atmosphere.sunriseA(); }
        @Deprecated(forRemoval = true) public float horizonBias() { return atmosphere.horizonBias(); }
        @Deprecated(forRemoval = true) public int flags() { return atmosphere.flags(); }
        @Deprecated(forRemoval = true) public float sunDirX() { return lighting.sunDirX(); }
        @Deprecated(forRemoval = true) public float sunDirY() { return lighting.sunDirY(); }
        @Deprecated(forRemoval = true) public float sunDirZ() { return lighting.sunDirZ(); }
        @Deprecated(forRemoval = true) public float rainBrightness() { return lighting.rainBrightness(); }
        @Deprecated(forRemoval = true) public float moonDirX() { return lighting.moonDirX(); }
        @Deprecated(forRemoval = true) public float moonDirY() { return lighting.moonDirY(); }
        @Deprecated(forRemoval = true) public float moonDirZ() { return lighting.moonDirZ(); }
        @Deprecated(forRemoval = true) public int moonPhase() { return lighting.moonPhase(); }
        @Deprecated(forRemoval = true) public float sunAngleRad() { return lighting.sunAngleRad(); }
        @Deprecated(forRemoval = true) public float endFlashIntensity() { return lighting.endFlashIntensity(); }
        @Deprecated(forRemoval = true) public float endFlashDirX() { return lighting.endFlashDirX(); }
        @Deprecated(forRemoval = true) public float endFlashDirY() { return lighting.endFlashDirY(); }
        @Deprecated(forRemoval = true) public float endFlashDirZ() { return lighting.endFlashDirZ(); }
        @Deprecated(forRemoval = true) public float starRightX() { return stars.rightX(); }
        @Deprecated(forRemoval = true) public float starRightY() { return stars.rightY(); }
        @Deprecated(forRemoval = true) public float starRightZ() { return stars.rightZ(); }
        @Deprecated(forRemoval = true) public float starBrightness() { return stars.brightness(); }
        @Deprecated(forRemoval = true) public float starUpX() { return stars.upX(); }
        @Deprecated(forRemoval = true) public float starUpY() { return stars.upY(); }
        @Deprecated(forRemoval = true) public float starUpZ() { return stars.upZ(); }
        @Deprecated(forRemoval = true) public float starFwdX() { return stars.fwdX(); }
        @Deprecated(forRemoval = true) public float starFwdY() { return stars.fwdY(); }
        @Deprecated(forRemoval = true) public float starFwdZ() { return stars.fwdZ(); }
        @Deprecated(forRemoval = true) public float cloudR() { return clouds.r(); }
        @Deprecated(forRemoval = true) public float cloudG() { return clouds.g(); }
        @Deprecated(forRemoval = true) public float cloudB() { return clouds.b(); }
        @Deprecated(forRemoval = true) public float cloudA() { return clouds.a(); }
        @Deprecated(forRemoval = true) public float cloudHeight() { return clouds.height(); }
        @Deprecated(forRemoval = true) public float camPosY() { return clouds.camPosY(); }
        @Deprecated(forRemoval = true) public float cloudWrapX() { return clouds.wrapX(); }
        @Deprecated(forRemoval = true) public float cloudWrapZ() { return clouds.wrapZ(); }
        @Deprecated(forRemoval = true) public float cloudTexW() { return clouds.texW(); }
        @Deprecated(forRemoval = true) public float cloudTexH() { return clouds.texH(); }
        @Deprecated(forRemoval = true) public float cloudMaxDistBlocks() { return clouds.maxDistBlocks(); }
        @Deprecated(forRemoval = true) public float cloudCellSize() { return clouds.cellSize(); }
        @Deprecated(forRemoval = true) public float cloudThickness() { return clouds.thickness(); }
        @Deprecated(forRemoval = true) public float sunU0() { return sprites.sunU0(); }
        @Deprecated(forRemoval = true) public float sunV0() { return sprites.sunV0(); }
        @Deprecated(forRemoval = true) public float sunU1() { return sprites.sunU1(); }
        @Deprecated(forRemoval = true) public float sunV1() { return sprites.sunV1(); }
        @Deprecated(forRemoval = true) public float moonU0() { return sprites.moonU0(); }
        @Deprecated(forRemoval = true) public float moonV0() { return sprites.moonV0(); }
        @Deprecated(forRemoval = true) public float moonU1() { return sprites.moonU1(); }
        @Deprecated(forRemoval = true) public float moonV1() { return sprites.moonV1(); }
        @Deprecated(forRemoval = true) public float endFlashU0() { return sprites.endFlashU0(); }
        @Deprecated(forRemoval = true) public float endFlashV0() { return sprites.endFlashV0(); }
        @Deprecated(forRemoval = true) public float endFlashU1() { return sprites.endFlashU1(); }
        @Deprecated(forRemoval = true) public float endFlashV1() { return sprites.endFlashV1(); }
        @Deprecated(forRemoval = true) public int celestialsSlot() { return sprites.celestialsSlot(); }
        @Deprecated(forRemoval = true) public int endSkySlot() { return sprites.endSkySlot(); }
        @Deprecated(forRemoval = true) public int cloudsTexSlot() { return sprites.cloudsTexSlot(); }
        @Deprecated(forRemoval = true) public int reserved0() { return sprites.reserved0(); }
        @Deprecated(forRemoval = true) public float sunHalfExtent() { return sprites.sunHalfExtent(); }
        @Deprecated(forRemoval = true) public float moonHalfExtent() { return sprites.moonHalfExtent(); }
    }

    /** Creates a fluent {@link Builder} initialized to {@link #disabledDefaults()}. */
    public static Builder builder() {
        return new Builder();
    }

    /** Fluent builder for {@link SkyAndCloudUniforms}. */
    public static final class Builder {
        private float[] invCamRelViewProj = IDENTITY_4X4;
        private SkyAtmosphere atmosphere = SkyAtmosphere.DISABLED;
        private CelestialLighting lighting = CelestialLighting.DEFAULT;
        private StarBasis stars = StarBasis.DEFAULT;
        private CloudConfig clouds = CloudConfig.DEFAULT;
        private CelestialSprites sprites = CelestialSprites.DEFAULT;

        private Builder() {
        }

        public Builder invCamRelViewProj(float[] matrix) {
            this.invCamRelViewProj = Objects.requireNonNull(matrix, "matrix");
            return this;
        }

        public Builder atmosphere(SkyAtmosphere atmosphere) {
            this.atmosphere = Objects.requireNonNull(atmosphere, "atmosphere");
            return this;
        }

        public Builder lighting(CelestialLighting lighting) {
            this.lighting = Objects.requireNonNull(lighting, "lighting");
            return this;
        }

        public Builder stars(StarBasis stars) {
            this.stars = Objects.requireNonNull(stars, "stars");
            return this;
        }

        public Builder clouds(CloudConfig clouds) {
            this.clouds = Objects.requireNonNull(clouds, "clouds");
            return this;
        }

        public Builder sprites(CelestialSprites sprites) {
            this.sprites = Objects.requireNonNull(sprites, "sprites");
            return this;
        }

        public SkyAndCloudUniforms build() {
            return new SkyAndCloudUniforms(invCamRelViewProj, atmosphere, lighting, stars, clouds, sprites);
        }
    }

    /** Returns a zeroed/disabled uniform block leaving background transparent. */
    public static SkyAndCloudUniforms disabledDefaults() {
        return builder().build();
    }

    /** Writes {@link SkyAndCloudUniforms} in little-endian {@code std430} layout at {@code byteOffset}. */
    public static void writeTo(SkyAndCloudUniforms u, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(u, "u");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        float[] m = u.invCamRelViewProj;
        for (int i = 0; i < 16; i++) {
            buf.putFloat(byteOffset + OFFSET_INV_CAM_REL_VIEW_PROJ + i * Float.BYTES, m[i]);
        }
        SkyAtmosphere a = u.atmosphere();
        CelestialLighting l = u.lighting();
        StarBasis s = u.stars();
        CloudConfig c = u.clouds();
        CelestialSprites sp = u.sprites();
        putVec4fBitsW(buf, byteOffset + OFFSET_SKY_COLOR_AND_MODE, a.skyR(), a.skyG(), a.skyB(), a.skyMode());
        putVec4f(buf, byteOffset + OFFSET_SUNRISE_COLOR, a.sunriseR(), a.sunriseG(), a.sunriseB(), a.sunriseA());
        putVec4f(buf, byteOffset + OFFSET_SUN_DIR_AND_RAIN, l.sunDirX(), l.sunDirY(), l.sunDirZ(), l.rainBrightness());
        putVec4fBitsW(buf, byteOffset + OFFSET_MOON_DIR_AND_PHASE, l.moonDirX(), l.moonDirY(), l.moonDirZ(), l.moonPhase());
        putVec4f(buf, byteOffset + OFFSET_STAR_RIGHT_AND_BRIGHT, s.rightX(), s.rightY(), s.rightZ(), s.brightness());
        putVec4f(buf, byteOffset + OFFSET_STAR_UP_AND_HORIZON, s.upX(), s.upY(), s.upZ(), a.horizonBias());
        putVec4fBitsW(buf, byteOffset + OFFSET_STAR_FWD_AND_FLAGS, s.fwdX(), s.fwdY(), s.fwdZ(), a.flags());
        putVec4f(buf, byteOffset + OFFSET_CLOUD_COLOR, c.r(), c.g(), c.b(), c.a());
        putVec4f(buf, byteOffset + OFFSET_CLOUD_PARAMS, c.height(), c.camPosY(), c.wrapX(), c.wrapZ());
        putVec4f(buf, byteOffset + OFFSET_CLOUD_GRID_AND_DIST, c.texW(), c.texH(), c.maxDistBlocks(), l.endFlashIntensity());
        putVec4f(buf, byteOffset + OFFSET_END_FLASH_AND_SUN_ANGLE, l.endFlashDirX(), l.endFlashDirY(), l.endFlashDirZ(), l.sunAngleRad());
        putVec4f(buf, byteOffset + OFFSET_SUN_UV_RECT, sp.sunU0(), sp.sunV0(), sp.sunU1(), sp.sunV1());
        putVec4f(buf, byteOffset + OFFSET_MOON_UV_RECT, sp.moonU0(), sp.moonV0(), sp.moonU1(), sp.moonV1());
        putVec4f(buf, byteOffset + OFFSET_END_FLASH_UV_RECT, sp.endFlashU0(), sp.endFlashV0(), sp.endFlashU1(), sp.endFlashV1());
        buf.putInt(byteOffset + OFFSET_TEX_SLOTS, sp.celestialsSlot());
        buf.putInt(byteOffset + OFFSET_TEX_SLOTS + 4, sp.endSkySlot());
        buf.putInt(byteOffset + OFFSET_TEX_SLOTS + 8, sp.cloudsTexSlot());
        buf.putInt(byteOffset + OFFSET_TEX_SLOTS + 12, sp.reserved0());
        putVec4f(buf, byteOffset + OFFSET_CLOUD_GEOM_PARAMS,
                c.cellSize(), c.thickness(), sp.sunHalfExtent(), sp.moonHalfExtent());
    }

    /** Reads {@link SkyAndCloudUniforms} from little-endian {@code std430} layout at {@code byteOffset}. */
    public static SkyAndCloudUniforms readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        float[] m = new float[16];
        for (int i = 0; i < 16; i++) {
            m[i] = buf.getFloat(byteOffset + OFFSET_INV_CAM_REL_VIEW_PROJ + i * Float.BYTES);
        }
        return new SkyAndCloudUniforms(
                m,
                new SkyAtmosphere(
                        buf.getFloat(byteOffset + OFFSET_SKY_COLOR_AND_MODE),
                        buf.getFloat(byteOffset + OFFSET_SKY_COLOR_AND_MODE + 4),
                        buf.getFloat(byteOffset + OFFSET_SKY_COLOR_AND_MODE + 8),
                        buf.getInt(byteOffset + OFFSET_SKY_COLOR_AND_MODE + 12),
                        buf.getFloat(byteOffset + OFFSET_SUNRISE_COLOR),
                        buf.getFloat(byteOffset + OFFSET_SUNRISE_COLOR + 4),
                        buf.getFloat(byteOffset + OFFSET_SUNRISE_COLOR + 8),
                        buf.getFloat(byteOffset + OFFSET_SUNRISE_COLOR + 12),
                        buf.getFloat(byteOffset + OFFSET_STAR_UP_AND_HORIZON + 12),
                        buf.getInt(byteOffset + OFFSET_STAR_FWD_AND_FLAGS + 12)),
                new CelestialLighting(
                        buf.getFloat(byteOffset + OFFSET_SUN_DIR_AND_RAIN),
                        buf.getFloat(byteOffset + OFFSET_SUN_DIR_AND_RAIN + 4),
                        buf.getFloat(byteOffset + OFFSET_SUN_DIR_AND_RAIN + 8),
                        buf.getFloat(byteOffset + OFFSET_SUN_DIR_AND_RAIN + 12),
                        buf.getFloat(byteOffset + OFFSET_MOON_DIR_AND_PHASE),
                        buf.getFloat(byteOffset + OFFSET_MOON_DIR_AND_PHASE + 4),
                        buf.getFloat(byteOffset + OFFSET_MOON_DIR_AND_PHASE + 8),
                        buf.getInt(byteOffset + OFFSET_MOON_DIR_AND_PHASE + 12),
                        buf.getFloat(byteOffset + OFFSET_END_FLASH_AND_SUN_ANGLE + 12),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_GRID_AND_DIST + 12),
                        buf.getFloat(byteOffset + OFFSET_END_FLASH_AND_SUN_ANGLE),
                        buf.getFloat(byteOffset + OFFSET_END_FLASH_AND_SUN_ANGLE + 4),
                        buf.getFloat(byteOffset + OFFSET_END_FLASH_AND_SUN_ANGLE + 8)),
                new StarBasis(
                        buf.getFloat(byteOffset + OFFSET_STAR_RIGHT_AND_BRIGHT),
                        buf.getFloat(byteOffset + OFFSET_STAR_RIGHT_AND_BRIGHT + 4),
                        buf.getFloat(byteOffset + OFFSET_STAR_RIGHT_AND_BRIGHT + 8),
                        buf.getFloat(byteOffset + OFFSET_STAR_RIGHT_AND_BRIGHT + 12),
                        buf.getFloat(byteOffset + OFFSET_STAR_UP_AND_HORIZON),
                        buf.getFloat(byteOffset + OFFSET_STAR_UP_AND_HORIZON + 4),
                        buf.getFloat(byteOffset + OFFSET_STAR_UP_AND_HORIZON + 8),
                        buf.getFloat(byteOffset + OFFSET_STAR_FWD_AND_FLAGS),
                        buf.getFloat(byteOffset + OFFSET_STAR_FWD_AND_FLAGS + 4),
                        buf.getFloat(byteOffset + OFFSET_STAR_FWD_AND_FLAGS + 8)),
                new CloudConfig(
                        buf.getFloat(byteOffset + OFFSET_CLOUD_COLOR),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_COLOR + 4),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_COLOR + 8),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_COLOR + 12),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_PARAMS),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_PARAMS + 4),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_PARAMS + 8),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_PARAMS + 12),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_GRID_AND_DIST),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_GRID_AND_DIST + 4),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_GRID_AND_DIST + 8),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_GEOM_PARAMS),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_GEOM_PARAMS + 4)),
                new CelestialSprites(
                        buf.getFloat(byteOffset + OFFSET_SUN_UV_RECT),
                        buf.getFloat(byteOffset + OFFSET_SUN_UV_RECT + 4),
                        buf.getFloat(byteOffset + OFFSET_SUN_UV_RECT + 8),
                        buf.getFloat(byteOffset + OFFSET_SUN_UV_RECT + 12),
                        buf.getFloat(byteOffset + OFFSET_MOON_UV_RECT),
                        buf.getFloat(byteOffset + OFFSET_MOON_UV_RECT + 4),
                        buf.getFloat(byteOffset + OFFSET_MOON_UV_RECT + 8),
                        buf.getFloat(byteOffset + OFFSET_MOON_UV_RECT + 12),
                        buf.getFloat(byteOffset + OFFSET_END_FLASH_UV_RECT),
                        buf.getFloat(byteOffset + OFFSET_END_FLASH_UV_RECT + 4),
                        buf.getFloat(byteOffset + OFFSET_END_FLASH_UV_RECT + 8),
                        buf.getFloat(byteOffset + OFFSET_END_FLASH_UV_RECT + 12),
                        buf.getInt(byteOffset + OFFSET_TEX_SLOTS),
                        buf.getInt(byteOffset + OFFSET_TEX_SLOTS + 4),
                        buf.getInt(byteOffset + OFFSET_TEX_SLOTS + 8),
                        buf.getInt(byteOffset + OFFSET_TEX_SLOTS + 12),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_GEOM_PARAMS + 8),
                        buf.getFloat(byteOffset + OFFSET_CLOUD_GEOM_PARAMS + 12)));
    }

    private static void putVec4f(ByteBuffer buf, int off, float x, float y, float z, float w) {
        buf.putFloat(off, x);
        buf.putFloat(off + 4, y);
        buf.putFloat(off + 8, z);
        buf.putFloat(off + 12, w);
    }

    private static void putVec4fBitsW(ByteBuffer buf, int off, float x, float y, float z, int wBits) {
        buf.putFloat(off, x);
        buf.putFloat(off + 4, y);
        buf.putFloat(off + 8, z);
        buf.putInt(off + 12, wBits);
    }
}
