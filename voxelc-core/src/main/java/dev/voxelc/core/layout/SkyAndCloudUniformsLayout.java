package dev.voxelc.core.layout;

import dev.voxelc.schema.layout.LayoutBuffers;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * {@code SkyAndCloudUniforms} buffer layout (320 bytes = 20x {@code vec4}, 16-byte aligned, {@code
 * std430}) used exclusively by the dedicated GPU skybox and cloud raymarch compute pass.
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

    private SkyAndCloudUniformsLayout() {}

    /**
     * Sky gradient, sunrise, horizon bias, mode, and feature flags.
     *
     * @param skyR sky red channel
     * @param skyG sky green channel
     * @param skyB sky blue channel
     * @param skyMode sky mode ({@code SKY_MODE_*})
     * @param sunriseR sunrise glow red channel
     * @param sunriseG sunrise glow green channel
     * @param sunriseB sunrise glow blue channel
     * @param sunriseA sunrise glow alpha
     * @param horizonBias horizon gradient bias
     * @param flags packed sky/cloud feature flags ({@code FLAG_*})
     */
    public record SkyAtmosphere(
            float skyR,
            float skyG,
            float skyB,
            int skyMode,
            float sunriseR,
            float sunriseG,
            float sunriseB,
            float sunriseA,
            float horizonBias,
            int flags) {
        public static final SkyAtmosphere DISABLED =
                new SkyAtmosphere(0f, 0f, 0f, SKY_MODE_DISABLED, 0f, 0f, 0f, 0f, 0f, 0);
    }

    /**
     * Sun, moon, rain brightness, and End flash lighting directions.
     *
     * @param sunDirX sun direction X
     * @param sunDirY sun direction Y
     * @param sunDirZ sun direction Z
     * @param rainBrightness clear-sky brightness factor ({@code 1.0 - rainLevel}: {@code 1.0}
     *     clear, {@code 0.0} heavy rain)
     * @param moonDirX moon direction X
     * @param moonDirY moon direction Y
     * @param moonDirZ moon direction Z
     * @param moonPhase lunar phase index {@code 0..7}
     * @param sunAngleRad sun angle in radians
     * @param endFlashIntensity End flash intensity scalar
     * @param endFlashDirX End flash direction X
     * @param endFlashDirY End flash direction Y
     * @param endFlashDirZ End flash direction Z
     */
    public record CelestialLighting(
            float sunDirX,
            float sunDirY,
            float sunDirZ,
            float rainBrightness,
            float moonDirX,
            float moonDirY,
            float moonDirZ,
            int moonPhase,
            float sunAngleRad,
            float endFlashIntensity,
            float endFlashDirX,
            float endFlashDirY,
            float endFlashDirZ) {
        public static final CelestialLighting DEFAULT =
                new CelestialLighting(0f, 1f, 0f, 1f, 0f, -1f, 0f, 0, 0f, 0f, 0f, 0f, 1f);
    }

    /**
     * Orthonormal starfield basis and brightness scalar.
     *
     * @param rightX starfield right vector X
     * @param rightY starfield right vector Y
     * @param rightZ starfield right vector Z
     * @param brightness starfield brightness scalar
     * @param upX starfield up vector X
     * @param upY starfield up vector Y
     * @param upZ starfield up vector Z
     * @param fwdX starfield forward vector X
     * @param fwdY starfield forward vector Y
     * @param fwdZ starfield forward vector Z
     */
    public record StarBasis(
            float rightX,
            float rightY,
            float rightZ,
            float brightness,
            float upX,
            float upY,
            float upZ,
            float fwdX,
            float fwdY,
            float fwdZ) {
        public static final StarBasis DEFAULT =
                new StarBasis(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f);
    }

    /**
     * Cloud color, height, scrolling wrap, grid dimensions, distance, and 3D DDA geometry.
     *
     * @param r cloud tint red channel
     * @param g cloud tint green channel
     * @param b cloud tint blue channel
     * @param a cloud opacity alpha
     * @param height cloud layer base world Y
     * @param camPosY camera world Y coordinate
     * @param wrapX wrapped horizontal cloud texture scroll in texels
     * @param wrapZ wrapped depth cloud texture scroll in texels
     * @param texW cloud texture width in texels
     * @param texH cloud texture height in texels
     * @param maxDistBlocks maximum cloud raymarch distance in blocks
     * @param cellSize cloud cell width in world blocks
     * @param thickness 3D extruded cloud thickness in world blocks
     */
    public record CloudConfig(
            float r,
            float g,
            float b,
            float a,
            float height,
            float camPosY,
            float wrapX,
            float wrapZ,
            float texW,
            float texH,
            float maxDistBlocks,
            float cellSize,
            float thickness) {
        public static final CloudConfig DEFAULT =
                new CloudConfig(
                        0f,
                        0f,
                        0f,
                        0f,
                        192f,
                        70f,
                        0f,
                        0f,
                        256f,
                        256f,
                        384f,
                        DEFAULT_CLOUD_CELL_SIZE,
                        DEFAULT_CLOUD_THICKNESS);
    }

    /**
     * Celestial sprite UV rectangles, bindless texture slots, and celestial half-extents.
     *
     * @param sunU0 sun sprite min U
     * @param sunV0 sun sprite min V
     * @param sunU1 sun sprite max U
     * @param sunV1 sun sprite max V
     * @param moonU0 moon sprite min U
     * @param moonV0 moon sprite min V
     * @param moonU1 moon sprite max U
     * @param moonV1 moon sprite max V
     * @param endFlashU0 End flash sprite min U
     * @param endFlashV0 End flash sprite min V
     * @param endFlashU1 End flash sprite max U
     * @param endFlashV1 End flash sprite max V
     * @param celestialsSlot bindless {@code set=1} slot for celestials atlas
     * @param endSkySlot bindless {@code set=1} slot for End sky texture
     * @param cloudsTexSlot bindless {@code set=1} slot for clouds texture
     * @param reserved0 reserved alignment word
     * @param sunHalfExtent sun quad half-extent at unit celestial distance
     * @param moonHalfExtent moon quad half-extent at unit celestial distance
     */
    public record CelestialSprites(
            float sunU0,
            float sunV0,
            float sunU1,
            float sunV1,
            float moonU0,
            float moonV0,
            float moonU1,
            float moonV1,
            float endFlashU0,
            float endFlashV0,
            float endFlashU1,
            float endFlashV1,
            int celestialsSlot,
            int endSkySlot,
            int cloudsTexSlot,
            int reserved0,
            float sunHalfExtent,
            float moonHalfExtent) {
        public static final CelestialSprites DEFAULT =
                new CelestialSprites(
                        0f,
                        0f,
                        0f,
                        0f,
                        0f,
                        0f,
                        0f,
                        0f,
                        0f,
                        0f,
                        0f,
                        0f,
                        NO_TEX_SLOT,
                        NO_TEX_SLOT,
                        NO_TEX_SLOT,
                        0,
                        DEFAULT_SUN_HALF_EXTENT,
                        DEFAULT_MOON_HALF_EXTENT);
    }

    /**
     * Immutable CPU mirror of the 320-byte {@code SkyAndCloudUniforms} GPU uniform block,
     * decomposed into 5 cohesive domain sub-records.
     *
     * @param invCamRelViewProj inverse camera-relative view-projection 4x4 matrix
     * @param atmosphere sky gradient, sunrise, horizon bias, mode, and feature flags
     * @param lighting sun, moon, rain brightness, and End flash lighting directions
     * @param stars orthonormal starfield basis and brightness scalar
     * @param clouds cloud color, height, scroll wrap, grid dimensions, and geometry
     * @param sprites celestial UV rectangles, bindless texture slots, and half-extents
     */
    public record SkyAndCloudUniforms(
            float[] invCamRelViewProj,
            SkyAtmosphere atmosphere,
            CelestialLighting lighting,
            StarBasis stars,
            CloudConfig clouds,
            CelestialSprites sprites) {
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

        private Builder() {}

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
            return new SkyAndCloudUniforms(
                    invCamRelViewProj, atmosphere, lighting, stars, clouds, sprites);
        }
    }

    /** Returns a zeroed/disabled uniform block leaving background transparent. */
    public static SkyAndCloudUniforms disabledDefaults() {
        return builder().build();
    }

    /**
     * Writes {@link SkyAndCloudUniforms} in little-endian {@code std430} layout at {@code
     * byteOffset}.
     */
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
        putVec4fBitsW(
                buf,
                byteOffset + OFFSET_SKY_COLOR_AND_MODE,
                a.skyR(),
                a.skyG(),
                a.skyB(),
                a.skyMode());
        putVec4f(
                buf,
                byteOffset + OFFSET_SUNRISE_COLOR,
                a.sunriseR(),
                a.sunriseG(),
                a.sunriseB(),
                a.sunriseA());
        putVec4f(
                buf,
                byteOffset + OFFSET_SUN_DIR_AND_RAIN,
                l.sunDirX(),
                l.sunDirY(),
                l.sunDirZ(),
                l.rainBrightness());
        putVec4fBitsW(
                buf,
                byteOffset + OFFSET_MOON_DIR_AND_PHASE,
                l.moonDirX(),
                l.moonDirY(),
                l.moonDirZ(),
                l.moonPhase());
        putVec4f(
                buf,
                byteOffset + OFFSET_STAR_RIGHT_AND_BRIGHT,
                s.rightX(),
                s.rightY(),
                s.rightZ(),
                s.brightness());
        putVec4f(
                buf,
                byteOffset + OFFSET_STAR_UP_AND_HORIZON,
                s.upX(),
                s.upY(),
                s.upZ(),
                a.horizonBias());
        putVec4fBitsW(
                buf,
                byteOffset + OFFSET_STAR_FWD_AND_FLAGS,
                s.fwdX(),
                s.fwdY(),
                s.fwdZ(),
                a.flags());
        putVec4f(buf, byteOffset + OFFSET_CLOUD_COLOR, c.r(), c.g(), c.b(), c.a());
        putVec4f(
                buf,
                byteOffset + OFFSET_CLOUD_PARAMS,
                c.height(),
                c.camPosY(),
                c.wrapX(),
                c.wrapZ());
        putVec4f(
                buf,
                byteOffset + OFFSET_CLOUD_GRID_AND_DIST,
                c.texW(),
                c.texH(),
                c.maxDistBlocks(),
                l.endFlashIntensity());
        putVec4f(
                buf,
                byteOffset + OFFSET_END_FLASH_AND_SUN_ANGLE,
                l.endFlashDirX(),
                l.endFlashDirY(),
                l.endFlashDirZ(),
                l.sunAngleRad());
        putVec4f(
                buf,
                byteOffset + OFFSET_SUN_UV_RECT,
                sp.sunU0(),
                sp.sunV0(),
                sp.sunU1(),
                sp.sunV1());
        putVec4f(
                buf,
                byteOffset + OFFSET_MOON_UV_RECT,
                sp.moonU0(),
                sp.moonV0(),
                sp.moonU1(),
                sp.moonV1());
        putVec4f(
                buf,
                byteOffset + OFFSET_END_FLASH_UV_RECT,
                sp.endFlashU0(),
                sp.endFlashV0(),
                sp.endFlashU1(),
                sp.endFlashV1());
        buf.putInt(byteOffset + OFFSET_TEX_SLOTS, sp.celestialsSlot());
        buf.putInt(byteOffset + OFFSET_TEX_SLOTS + 4, sp.endSkySlot());
        buf.putInt(byteOffset + OFFSET_TEX_SLOTS + 8, sp.cloudsTexSlot());
        buf.putInt(byteOffset + OFFSET_TEX_SLOTS + 12, sp.reserved0());
        putVec4f(
                buf,
                byteOffset + OFFSET_CLOUD_GEOM_PARAMS,
                c.cellSize(),
                c.thickness(),
                sp.sunHalfExtent(),
                sp.moonHalfExtent());
    }

    /**
     * Reads {@link SkyAndCloudUniforms} from little-endian {@code std430} layout at {@code
     * byteOffset}.
     */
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

    /**
     * Inverts a 4x4 column-major matrix using double-precision cofactors with zero heap allocation.
     * Falls back to identity and returns {@code false} if the matrix is singular.
     *
     * @param src source 16-float column-major matrix
     * @param dst destination 16-float column-major inverse (may alias {@code src} safely)
     * @return {@code true} if invertible, {@code false} if singular (identity written to {@code
     *     dst})
     */
    public static boolean invertColumnMajor4x4(float[] src, float[] dst) {
        double m00 = src[0], m10 = src[1], m20 = src[2], m30 = src[3];
        double m01 = src[4], m11 = src[5], m21 = src[6], m31 = src[7];
        double m02 = src[8], m12 = src[9], m22 = src[10], m32 = src[11];
        double m03 = src[12], m13 = src[13], m23 = src[14], m33 = src[15];

        double a0 = m00 * m11 - m10 * m01;
        double a1 = m00 * m21 - m20 * m01;
        double a2 = m00 * m31 - m30 * m01;
        double a3 = m10 * m21 - m20 * m11;
        double a4 = m10 * m31 - m30 * m11;
        double a5 = m20 * m31 - m30 * m21;

        double b0 = m02 * m13 - m12 * m03;
        double b1 = m02 * m23 - m22 * m03;
        double b2 = m02 * m33 - m32 * m03;
        double b3 = m12 * m23 - m22 * m13;
        double b4 = m12 * m33 - m32 * m13;
        double b5 = m22 * m33 - m32 * m23;

        double det = a0 * b5 - a1 * b4 + a2 * b3 + a3 * b2 - a4 * b1 + a5 * b0;
        if (!Double.isFinite(det) || Math.abs(det) < 1e-20) {
            System.arraycopy(IDENTITY_4X4, 0, dst, 0, 16);
            return false;
        }
        double invDet = 1.0 / det;
        dst[0] = (float) ((+m11 * b5 - m21 * b4 + m31 * b3) * invDet);
        dst[1] = (float) ((-m10 * b5 + m20 * b4 - m30 * b3) * invDet);
        dst[2] = (float) ((+m13 * a5 - m23 * a4 + m33 * a3) * invDet);
        dst[3] = (float) ((-m12 * a5 + m22 * a4 - m32 * a3) * invDet);

        dst[4] = (float) ((-m01 * b5 + m21 * b2 - m31 * b1) * invDet);
        dst[5] = (float) ((+m00 * b5 - m20 * b2 + m30 * b1) * invDet);
        dst[6] = (float) ((-m03 * a5 + m23 * a2 - m33 * a1) * invDet);
        dst[7] = (float) ((+m02 * a5 - m22 * a2 + m32 * a1) * invDet);

        dst[8] = (float) ((+m01 * b4 - m11 * b2 + m31 * b0) * invDet);
        dst[9] = (float) ((-m00 * b4 + m10 * b2 - m30 * b0) * invDet);
        dst[10] = (float) ((+m03 * a4 - m13 * a2 + m33 * a0) * invDet);
        dst[11] = (float) ((-m02 * a4 + m12 * a2 - m32 * a0) * invDet);

        dst[12] = (float) ((-m01 * b3 + m11 * b1 - m21 * b0) * invDet);
        dst[13] = (float) ((+m00 * b3 - m10 * b1 + m20 * b0) * invDet);
        dst[14] = (float) ((-m03 * a3 + m13 * a1 - m23 * a0) * invDet);
        dst[15] = (float) ((+m02 * a3 - m12 * a1 + m22 * a0) * invDet);
        return true;
    }

    /**
     * Synthesizes a minimal 320B {@code SkyAndCloudUniforms} buffer containing {@code
     * invCamRelViewProj} inverted from {@code frameUniformsBytes[0..64]} and {@link
     * #SKY_MODE_DISABLED}, so {@code BLIT_VOXEL} always has a valid inverse view-projection matrix
     * even when {@code ENV_SKY_CLOUDS} is inactive.
     *
     * @param frameUniformsBytes 272B {@code FrameUniforms} source buffer
     * @param dstSkyUniforms 320B little-endian destination buffer (cleared and flipped)
     * @param srcScratch reusable 16-float scratch array
     * @param invScratch reusable 16-float scratch array
     */
    public static void writeMinimalInvViewProj(
            ByteBuffer frameUniformsBytes,
            ByteBuffer dstSkyUniforms,
            float[] srcScratch,
            float[] invScratch) {
        int base = frameUniformsBytes.position() + FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ;
        for (int i = 0; i < 16; i++) {
            srcScratch[i] = frameUniformsBytes.getFloat(base + i * Float.BYTES);
        }
        invertColumnMajor4x4(srcScratch, invScratch);
        dstSkyUniforms.clear();
        for (int i = 0; i < BYTE_SIZE; i += Integer.BYTES) {
            dstSkyUniforms.putInt(i, 0);
        }
        for (int i = 0; i < 16; i++) {
            dstSkyUniforms.putFloat(OFFSET_INV_CAM_REL_VIEW_PROJ + i * Float.BYTES, invScratch[i]);
        }
        dstSkyUniforms.putInt(OFFSET_SKY_COLOR_AND_MODE + 12, SKY_MODE_DISABLED);
        dstSkyUniforms.putInt(OFFSET_TEX_SLOTS, NO_TEX_SLOT);
        dstSkyUniforms.putInt(OFFSET_TEX_SLOTS + 4, NO_TEX_SLOT);
        dstSkyUniforms.putInt(OFFSET_TEX_SLOTS + 8, NO_TEX_SLOT);
        dstSkyUniforms.position(0).limit(BYTE_SIZE);
    }

    private static void putVec4f(ByteBuffer buf, int off, float x, float y, float z, float w) {
        buf.putFloat(off, x);
        buf.putFloat(off + 4, y);
        buf.putFloat(off + 8, z);
        buf.putFloat(off + 12, w);
    }

    private static void putVec4fBitsW(
            ByteBuffer buf, int off, float x, float y, float z, int wBits) {
        buf.putFloat(off, x);
        buf.putFloat(off + 4, y);
        buf.putFloat(off + 8, z);
        buf.putInt(off + 12, wBits);
    }
}
