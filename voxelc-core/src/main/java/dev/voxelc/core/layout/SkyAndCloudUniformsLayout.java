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

    private SkyAndCloudUniformsLayout() {
    }

    /**
     * Immutable CPU mirror of the 320-byte {@code SkyAndCloudUniforms} GPU uniform block.
     */
    public record SkyAndCloudUniforms(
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
        /** Convenience constructor using default cloud/celestial geometry dimensions. */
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
                    skyR, skyG, skyB, skyMode,
                    sunriseR, sunriseG, sunriseB, sunriseA,
                    sunDirX, sunDirY, sunDirZ, rainBrightness,
                    moonDirX, moonDirY, moonDirZ, moonPhase,
                    starRightX, starRightY, starRightZ, starBrightness,
                    starUpX, starUpY, starUpZ, horizonBias,
                    starFwdX, starFwdY, starFwdZ, flags,
                    cloudR, cloudG, cloudB, cloudA,
                    cloudHeight, camPosY, cloudWrapX, cloudWrapZ,
                    cloudTexW, cloudTexH, cloudMaxDistBlocks, endFlashIntensity,
                    endFlashDirX, endFlashDirY, endFlashDirZ, sunAngleRad,
                    sunU0, sunV0, sunU1, sunV1,
                    moonU0, moonV0, moonU1, moonV1,
                    endFlashU0, endFlashV0, endFlashU1, endFlashV1,
                    celestialsSlot, endSkySlot, cloudsTexSlot, reserved0,
                    DEFAULT_CLOUD_CELL_SIZE, DEFAULT_CLOUD_THICKNESS,
                    DEFAULT_SUN_HALF_EXTENT, DEFAULT_MOON_HALF_EXTENT);
        }

        public SkyAndCloudUniforms {
            Objects.requireNonNull(invCamRelViewProj, "invCamRelViewProj");
            if (invCamRelViewProj.length != 16) {
                throw new IllegalArgumentException("invCamRelViewProj must have 16 floats");
            }
            invCamRelViewProj = Arrays.copyOf(invCamRelViewProj, 16);
        }

        @Override
        public float[] invCamRelViewProj() {
            return Arrays.copyOf(invCamRelViewProj, 16);
        }
    }

    /** Returns a zeroed/disabled uniform block leaving background transparent. */
    public static SkyAndCloudUniforms disabledDefaults() {
        float[] id = new float[] {
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f
        };
        return new SkyAndCloudUniforms(
                id,
                0f, 0f, 0f, SKY_MODE_DISABLED,
                0f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, -1f, 0f, 0,
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0,
                0f, 0f, 0f, 0f,
                192f, 70f, 0f, 0f,
                256f, 256f, 384f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 0f,
                0f, 0f, 0f, 0f,
                0f, 0f, 0f, 0f,
                NO_TEX_SLOT, NO_TEX_SLOT, NO_TEX_SLOT, 0);
    }

    /** Writes {@link SkyAndCloudUniforms} in little-endian {@code std430} layout at {@code byteOffset}. */
    public static void writeTo(SkyAndCloudUniforms u, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(u, "u");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        float[] m = u.invCamRelViewProj;
        for (int i = 0; i < 16; i++) {
            buf.putFloat(byteOffset + OFFSET_INV_CAM_REL_VIEW_PROJ + i * Float.BYTES, m[i]);
        }
        putVec4fBitsW(buf, byteOffset + OFFSET_SKY_COLOR_AND_MODE, u.skyR(), u.skyG(), u.skyB(), u.skyMode());
        putVec4f(buf, byteOffset + OFFSET_SUNRISE_COLOR, u.sunriseR(), u.sunriseG(), u.sunriseB(), u.sunriseA());
        putVec4f(buf, byteOffset + OFFSET_SUN_DIR_AND_RAIN, u.sunDirX(), u.sunDirY(), u.sunDirZ(), u.rainBrightness());
        putVec4fBitsW(buf, byteOffset + OFFSET_MOON_DIR_AND_PHASE, u.moonDirX(), u.moonDirY(), u.moonDirZ(), u.moonPhase());
        putVec4f(buf, byteOffset + OFFSET_STAR_RIGHT_AND_BRIGHT, u.starRightX(), u.starRightY(), u.starRightZ(), u.starBrightness());
        putVec4f(buf, byteOffset + OFFSET_STAR_UP_AND_HORIZON, u.starUpX(), u.starUpY(), u.starUpZ(), u.horizonBias());
        putVec4fBitsW(buf, byteOffset + OFFSET_STAR_FWD_AND_FLAGS, u.starFwdX(), u.starFwdY(), u.starFwdZ(), u.flags());
        putVec4f(buf, byteOffset + OFFSET_CLOUD_COLOR, u.cloudR(), u.cloudG(), u.cloudB(), u.cloudA());
        putVec4f(buf, byteOffset + OFFSET_CLOUD_PARAMS, u.cloudHeight(), u.camPosY(), u.cloudWrapX(), u.cloudWrapZ());
        putVec4f(buf, byteOffset + OFFSET_CLOUD_GRID_AND_DIST, u.cloudTexW(), u.cloudTexH(), u.cloudMaxDistBlocks(), u.endFlashIntensity());
        putVec4f(buf, byteOffset + OFFSET_END_FLASH_AND_SUN_ANGLE, u.endFlashDirX(), u.endFlashDirY(), u.endFlashDirZ(), u.sunAngleRad());
        putVec4f(buf, byteOffset + OFFSET_SUN_UV_RECT, u.sunU0(), u.sunV0(), u.sunU1(), u.sunV1());
        putVec4f(buf, byteOffset + OFFSET_MOON_UV_RECT, u.moonU0(), u.moonV0(), u.moonU1(), u.moonV1());
        putVec4f(buf, byteOffset + OFFSET_END_FLASH_UV_RECT, u.endFlashU0(), u.endFlashV0(), u.endFlashU1(), u.endFlashV1());
        buf.putInt(byteOffset + OFFSET_TEX_SLOTS, u.celestialsSlot());
        buf.putInt(byteOffset + OFFSET_TEX_SLOTS + 4, u.endSkySlot());
        buf.putInt(byteOffset + OFFSET_TEX_SLOTS + 8, u.cloudsTexSlot());
        buf.putInt(byteOffset + OFFSET_TEX_SLOTS + 12, u.reserved0());
        putVec4f(buf, byteOffset + OFFSET_CLOUD_GEOM_PARAMS,
                u.cloudCellSize(), u.cloudThickness(), u.sunHalfExtent(), u.moonHalfExtent());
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
                buf.getFloat(byteOffset + OFFSET_SKY_COLOR_AND_MODE),
                buf.getFloat(byteOffset + OFFSET_SKY_COLOR_AND_MODE + 4),
                buf.getFloat(byteOffset + OFFSET_SKY_COLOR_AND_MODE + 8),
                buf.getInt(byteOffset + OFFSET_SKY_COLOR_AND_MODE + 12),
                buf.getFloat(byteOffset + OFFSET_SUNRISE_COLOR),
                buf.getFloat(byteOffset + OFFSET_SUNRISE_COLOR + 4),
                buf.getFloat(byteOffset + OFFSET_SUNRISE_COLOR + 8),
                buf.getFloat(byteOffset + OFFSET_SUNRISE_COLOR + 12),
                buf.getFloat(byteOffset + OFFSET_SUN_DIR_AND_RAIN),
                buf.getFloat(byteOffset + OFFSET_SUN_DIR_AND_RAIN + 4),
                buf.getFloat(byteOffset + OFFSET_SUN_DIR_AND_RAIN + 8),
                buf.getFloat(byteOffset + OFFSET_SUN_DIR_AND_RAIN + 12),
                buf.getFloat(byteOffset + OFFSET_MOON_DIR_AND_PHASE),
                buf.getFloat(byteOffset + OFFSET_MOON_DIR_AND_PHASE + 4),
                buf.getFloat(byteOffset + OFFSET_MOON_DIR_AND_PHASE + 8),
                buf.getInt(byteOffset + OFFSET_MOON_DIR_AND_PHASE + 12),
                buf.getFloat(byteOffset + OFFSET_STAR_RIGHT_AND_BRIGHT),
                buf.getFloat(byteOffset + OFFSET_STAR_RIGHT_AND_BRIGHT + 4),
                buf.getFloat(byteOffset + OFFSET_STAR_RIGHT_AND_BRIGHT + 8),
                buf.getFloat(byteOffset + OFFSET_STAR_RIGHT_AND_BRIGHT + 12),
                buf.getFloat(byteOffset + OFFSET_STAR_UP_AND_HORIZON),
                buf.getFloat(byteOffset + OFFSET_STAR_UP_AND_HORIZON + 4),
                buf.getFloat(byteOffset + OFFSET_STAR_UP_AND_HORIZON + 8),
                buf.getFloat(byteOffset + OFFSET_STAR_UP_AND_HORIZON + 12),
                buf.getFloat(byteOffset + OFFSET_STAR_FWD_AND_FLAGS),
                buf.getFloat(byteOffset + OFFSET_STAR_FWD_AND_FLAGS + 4),
                buf.getFloat(byteOffset + OFFSET_STAR_FWD_AND_FLAGS + 8),
                buf.getInt(byteOffset + OFFSET_STAR_FWD_AND_FLAGS + 12),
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
                buf.getFloat(byteOffset + OFFSET_CLOUD_GRID_AND_DIST + 12),
                buf.getFloat(byteOffset + OFFSET_END_FLASH_AND_SUN_ANGLE),
                buf.getFloat(byteOffset + OFFSET_END_FLASH_AND_SUN_ANGLE + 4),
                buf.getFloat(byteOffset + OFFSET_END_FLASH_AND_SUN_ANGLE + 8),
                buf.getFloat(byteOffset + OFFSET_END_FLASH_AND_SUN_ANGLE + 12),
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
                buf.getFloat(byteOffset + OFFSET_CLOUD_GEOM_PARAMS),
                buf.getFloat(byteOffset + OFFSET_CLOUD_GEOM_PARAMS + 4),
                buf.getFloat(byteOffset + OFFSET_CLOUD_GEOM_PARAMS + 8),
                buf.getFloat(byteOffset + OFFSET_CLOUD_GEOM_PARAMS + 12)
        );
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
