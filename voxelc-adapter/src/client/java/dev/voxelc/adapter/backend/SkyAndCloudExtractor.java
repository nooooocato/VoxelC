package dev.voxelc.adapter.backend;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.voxelc.adapter.backend.vulkan.RenderpearlHandleUnwrapper;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.material.BindlessTextureRegistry;
import java.util.Objects;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.MoonPhase;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Extracts per-frame Minecraft 26.3 {@link SkyRenderState}, cloud scrolling parameters, and
 * bindless celestial/cloud/End-sky texture slots into {@link
 * SkyAndCloudUniformsLayout.SkyAndCloudUniforms}.
 */
public final class SkyAndCloudExtractor {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");

    private static final Identifier SUN_SPRITE = Identifier.withDefaultNamespace("sun");
    private static final Identifier END_FLASH_SPRITE = Identifier.withDefaultNamespace("end_flash");
    private static final Identifier END_SKY_LOCATION =
            Identifier.withDefaultNamespace("textures/environment/end_sky.png");
    private static final Identifier CLOUDS_LOCATION =
            Identifier.withDefaultNamespace("textures/environment/clouds.png");

    private static final float CLOUD_SCROLL_SPEED_X = 0.03f;
    private static final float CLOUD_OFFSET_Z = 3.96f;

    /** Period in game ticks over which cloud scrolling repeats against texture width. */
    public static final long CLOUD_WRAP_TICKS = 400L;

    /**
     * Immutable CPU snapshot of per-frame skybox and cloud rendering parameters.
     *
     * @param skyMode active skybox mode ({@code SKY_MODE_NONE / OVERWORLD / END})
     * @param darkDisc whether the lower dark horizon disc is enabled
     * @param sunAngle celestial sun angle in radians
     * @param moonAngle celestial moon angle in radians
     * @param starAngle starfield rotation angle in radians
     * @param moonPhaseIndex moon phase index in {@code [0, 7]}
     * @param moonPhaseName serialized moon phase sprite name
     * @param rainBrightness clear-sky celestial brightness ({@code 1.0 - rainLevel}: {@code 1.0}
     *     clear, {@code 0.0} heavy rain)
     * @param starBrightness starfield visibility intensity
     * @param skyR sky color red in {@code [0, 1]}
     * @param skyG sky color green in {@code [0, 1]}
     * @param skyB sky color blue in {@code [0, 1]}
     * @param sunriseR sunrise/sunset glow red in {@code [0, 1]}
     * @param sunriseG sunrise/sunset glow green in {@code [0, 1]}
     * @param sunriseB sunrise/sunset glow blue in {@code [0, 1]}
     * @param sunriseA sunrise/sunset glow alpha in {@code [0, 1]}
     * @param endFlashIntensity End dimension flash intensity
     * @param endFlashXAngle End flash elevation angle in degrees
     * @param endFlashYAngle End flash azimuth angle in degrees
     * @param cloudMode cloud render mode ({@code 0 = off, 1 = fast, 2 = fancy})
     * @param cloudHeight cloud layer Y height in world blocks
     * @param cloudRangeBlocks maximum cloud render distance in blocks
     * @param cloudR cloud color red in {@code [0, 1]}
     * @param cloudG cloud color green in {@code [0, 1]}
     * @param cloudB cloud color blue in {@code [0, 1]}
     * @param cloudAlpha cloud opacity in {@code [0, 1]}
     * @param gameTime level tick time for cloud scrolling
     * @param partialTicks sub-tick interpolation fraction
     */
    public record CapturedSkyCloudState(
            int skyMode,
            boolean darkDisc,
            float sunAngle,
            float moonAngle,
            float starAngle,
            int moonPhaseIndex,
            String moonPhaseName,
            float rainBrightness,
            float starBrightness,
            float skyR,
            float skyG,
            float skyB,
            float sunriseR,
            float sunriseG,
            float sunriseB,
            float sunriseA,
            float endFlashIntensity,
            float endFlashXAngle,
            float endFlashYAngle,
            int cloudMode,
            float cloudHeight,
            float cloudRangeBlocks,
            float cloudR,
            float cloudG,
            float cloudB,
            float cloudAlpha,
            long gameTime,
            float partialTicks) {
        /** Backward-compatible constructor defaulting {@code cloudAlpha} to {@code 0.8f}. */
        public CapturedSkyCloudState(
                int skyMode,
                boolean darkDisc,
                float sunAngle,
                float moonAngle,
                float starAngle,
                int moonPhaseIndex,
                String moonPhaseName,
                float rainBrightness,
                float starBrightness,
                float skyR,
                float skyG,
                float skyB,
                float sunriseR,
                float sunriseG,
                float sunriseB,
                float sunriseA,
                float endFlashIntensity,
                float endFlashXAngle,
                float endFlashYAngle,
                int cloudMode,
                float cloudHeight,
                float cloudRangeBlocks,
                float cloudR,
                float cloudG,
                float cloudB,
                long gameTime,
                float partialTicks) {
            this(
                    skyMode,
                    darkDisc,
                    sunAngle,
                    moonAngle,
                    starAngle,
                    moonPhaseIndex,
                    moonPhaseName,
                    rainBrightness,
                    starBrightness,
                    skyR,
                    skyG,
                    skyB,
                    sunriseR,
                    sunriseG,
                    sunriseB,
                    sunriseA,
                    endFlashIntensity,
                    endFlashXAngle,
                    endFlashYAngle,
                    cloudMode,
                    cloudHeight,
                    cloudRangeBlocks,
                    cloudR,
                    cloudG,
                    cloudB,
                    0.8f,
                    gameTime,
                    partialTicks);
        }

        /** Returns a default fog-only state suitable for unit tests or pre-world frames. */
        public static CapturedSkyCloudState noneDefaults() {
            return new CapturedSkyCloudState(
                    SkyAndCloudUniformsLayout.SKY_MODE_NONE,
                    false,
                    0.0f,
                    0.0f,
                    0.0f,
                    0,
                    "full_moon",
                    1.0f,
                    0.0f,
                    0.5f,
                    0.7f,
                    1.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0,
                    192.0f,
                    128.0f,
                    1.0f,
                    1.0f,
                    1.0f,
                    0.8f,
                    0L,
                    0.0f);
        }
    }

    /**
     * Resolved bindless slots and UV rects for celestial, End-sky, and cloud textures.
     *
     * @param celestialsSlot bindless slot for the celestials atlas (or {@code NO_TEX_SLOT})
     * @param endSkySlot bindless slot for the End sky texture (or {@code NO_TEX_SLOT})
     * @param cloudsSlot bindless slot for the clouds texture (or {@code NO_TEX_SLOT})
     * @param cloudsWidth clouds texture width in texels
     * @param cloudsHeight clouds texture height in texels
     * @param sunU0 sun sprite minimum U coordinate
     * @param sunV0 sun sprite minimum V coordinate
     * @param sunU1 sun sprite maximum U coordinate
     * @param sunV1 sun sprite maximum V coordinate
     * @param moonU0 moon sprite minimum U coordinate
     * @param moonV0 moon sprite minimum V coordinate
     * @param moonU1 moon sprite maximum U coordinate
     * @param moonV1 moon sprite maximum V coordinate
     * @param flashU0 End flash sprite minimum U coordinate
     * @param flashV0 End flash sprite minimum V coordinate
     * @param flashU1 End flash sprite maximum U coordinate
     * @param flashV1 End flash sprite maximum V coordinate
     */
    public record SkyTextureBindings(
            int celestialsSlot,
            int endSkySlot,
            int cloudsSlot,
            int cloudsWidth,
            int cloudsHeight,
            float sunU0,
            float sunV0,
            float sunU1,
            float sunV1,
            float moonU0,
            float moonV0,
            float moonU1,
            float moonV1,
            float flashU0,
            float flashV0,
            float flashU1,
            float flashV1) {
        /** Unbound fallback bindings. */
        public static final SkyTextureBindings UNBOUND =
                new SkyTextureBindings(
                        SkyAndCloudUniformsLayout.NO_TEX_SLOT,
                        SkyAndCloudUniformsLayout.NO_TEX_SLOT,
                        SkyAndCloudUniformsLayout.NO_TEX_SLOT,
                        256,
                        256,
                        0.0f,
                        0.0f,
                        1.0f,
                        1.0f,
                        0.0f,
                        0.0f,
                        1.0f,
                        1.0f,
                        0.0f,
                        0.0f,
                        1.0f,
                        1.0f);
    }

    private volatile SkyTextureBindings cachedTextureBindings;
    private volatile long cachedBindlessGeneration = -1L;
    private volatile String cachedMoonPhase = "";
    private volatile long cachedCelestialView;
    private volatile long cachedEndSkyView;
    private volatile long cachedCloudsView;
    private boolean loggedCelestialsFailure;
    private boolean loggedEndSkyFailure;
    private boolean loggedCloudsFailure;
    private boolean loggedResolveFailure;

    /** Creates a {@link SkyAndCloudExtractor} with empty cross-frame bindless texture caches. */
    public SkyAndCloudExtractor() {}

    /**
     * Purely extracts skybox and cloud state from {@code LevelRenderer.render(...)} without storing
     * per-frame mailbox fields on this extractor.
     */
    public CapturedSkyCloudState extractFrameState(
            LevelRenderState levelRenderState, CameraRenderState cameraState, boolean renderSky) {
        if (levelRenderState == null) {
            return null;
        }
        SkyRenderState sky = levelRenderState.skyRenderState;
        boolean skyBlocked = isSkyBlocked(cameraState, renderSky);
        int skyMode = resolveSkyMode(sky, skyBlocked);

        int argb = levelRenderState.cloudColor;
        int cloudAlphaByte = (argb >>> 24) & 0xFF;
        long cloudPacked = resolveCloudModeAndRangePacked(skyBlocked, skyMode, cloudAlphaByte);
        int cloudMode = (int) (cloudPacked >>> 32);
        float cloudRangeBlocks = Float.intBitsToFloat((int) cloudPacked);

        return buildCapturedSkyState(
                sky, skyMode, cloudMode, cloudRangeBlocks, argb, levelRenderState);
    }

    private static boolean isSkyBlocked(CameraRenderState cameraState, boolean renderSky) {
        if (!renderSky) {
            return true;
        }
        if (cameraState == null) {
            return false;
        }
        if (cameraState.fogType == FogType.POWDER_SNOW || cameraState.fogType == FogType.LAVA) {
            return true;
        }
        return cameraState.entityRenderState != null
                && cameraState.entityRenderState.doesMobEffectBlockSky;
    }

    private static int resolveSkyMode(SkyRenderState sky, boolean skyBlocked) {
        if (skyBlocked || sky == null || sky.skybox == null) {
            return SkyAndCloudUniformsLayout.SKY_MODE_NONE;
        }
        return switch (sky.skybox) {
            case OVERWORLD -> SkyAndCloudUniformsLayout.SKY_MODE_OVERWORLD;
            case END -> SkyAndCloudUniformsLayout.SKY_MODE_END;
            case NONE -> SkyAndCloudUniformsLayout.SKY_MODE_NONE;
        };
    }

    private static long resolveCloudModeAndRangePacked(
            boolean skyBlocked, int skyMode, int cloudAlphaByte) {
        int cloudMode = 0;
        float cloudRangeBlocks = 128.0f;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                CloudStatus status = mc.options.cloudStatus().get();
                if (!skyBlocked
                        && skyMode == SkyAndCloudUniformsLayout.SKY_MODE_OVERWORLD
                        && cloudAlphaByte > 0
                        && status != null
                        && status != CloudStatus.OFF) {
                    cloudMode = status == CloudStatus.FANCY ? 2 : 1;
                }
                cloudRangeBlocks = Math.max(16, mc.options.cloudRange().get() * 16);
            }
        } catch (Throwable _) {
            // Headless unit test without Minecraft options.
        }
        return (((long) cloudMode) << 32)
                | (Float.floatToRawIntBits(cloudRangeBlocks) & 0xFFFFFFFFL);
    }

    private static CapturedSkyCloudState buildCapturedSkyState(
            SkyRenderState sky,
            int skyMode,
            int cloudMode,
            float cloudRangeBlocks,
            int cloudArgb,
            LevelRenderState levelRenderState) {
        float cloudAlpha = ((cloudArgb >>> 24) & 0xFF) / 255.0f;
        float cloudR = ((cloudArgb >>> 16) & 0xFF) / 255.0f;
        float cloudG = ((cloudArgb >>> 8) & 0xFF) / 255.0f;
        float cloudB = (cloudArgb & 0xFF) / 255.0f;
        if (sky == null) {
            return new CapturedSkyCloudState(
                    skyMode,
                    false,
                    0.0f,
                    0.0f,
                    0.0f,
                    MoonPhase.FULL_MOON.index(),
                    MoonPhase.FULL_MOON.getSerializedName(),
                    1.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    0.0f,
                    cloudMode,
                    levelRenderState.cloudHeight,
                    cloudRangeBlocks,
                    cloudR,
                    cloudG,
                    cloudB,
                    cloudAlpha,
                    levelRenderState.gameTime,
                    levelRenderState.worldPartialTicks);
        }
        MoonPhase phase = sky.moonPhase != null ? sky.moonPhase : MoonPhase.FULL_MOON;
        var skyVec = sky.skyColor;
        var sunriseVec = sky.sunriseAndSunsetColor;
        float skyR = skyVec != null ? skyVec.x() : 0.0f;
        float skyG = skyVec != null ? skyVec.y() : 0.0f;
        float skyB = skyVec != null ? skyVec.z() : 0.0f;
        float srR = sunriseVec != null ? sunriseVec.x() : 0.0f;
        float srG = sunriseVec != null ? sunriseVec.y() : 0.0f;
        float srB = sunriseVec != null ? sunriseVec.z() : 0.0f;
        float srA = sunriseVec != null ? sunriseVec.w() : 0.0f;
        return new CapturedSkyCloudState(
                skyMode,
                sky.shouldRenderDarkDisc,
                sky.sunAngle,
                sky.moonAngle,
                sky.starAngle,
                phase.index(),
                phase.getSerializedName(),
                sky.rainBrightness,
                sky.starBrightness,
                skyR,
                skyG,
                skyB,
                srR,
                srG,
                srB,
                srA,
                sky.endFlashIntensity,
                sky.endFlashXAngle,
                sky.endFlashYAngle,
                cloudMode,
                levelRenderState.cloudHeight,
                cloudRangeBlocks,
                cloudR,
                cloudG,
                cloudB,
                cloudAlpha,
                levelRenderState.gameTime,
                levelRenderState.worldPartialTicks);
    }

    /**
     * Resolves celestial atlas, End sky, and cloud textures into cached live bindless {@code set=1}
     * slots.
     */
    public SkyTextureBindings resolveTextures(
            boolean bindlessBackendAttached,
            long bindlessGeneration,
            BindlessTextureRegistry registry,
            String moonPhaseName) {
        if (!bindlessBackendAttached || registry == null) {
            return SkyTextureBindings.UNBOUND;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getTextureManager() == null) {
                return SkyTextureBindings.UNBOUND;
            }
            String phase =
                    (moonPhaseName != null && !moonPhaseName.isBlank())
                            ? moonPhaseName
                            : "full_moon";
            long gen = bindlessGeneration;
            TextureAtlas celestials =
                    mc.getAtlasManager() != null
                            ? mc.getAtlasManager().getAtlasOrThrow(AtlasIds.CELESTIALS)
                            : null;
            AbstractTexture endSkyTex = mc.getTextureManager().getTexture(END_SKY_LOCATION);
            AbstractTexture cloudsTex = mc.getTextureManager().getTexture(CLOUDS_LOCATION);

            long celView =
                    celestials != null
                            ? RenderpearlHandleUnwrapper.unwrapView(celestials.getTextureView())
                            : 0L;
            long endView =
                    endSkyTex != null
                            ? RenderpearlHandleUnwrapper.unwrapView(endSkyTex.getTextureView())
                            : 0L;
            long cloudView =
                    cloudsTex != null
                            ? RenderpearlHandleUnwrapper.unwrapView(cloudsTex.getTextureView())
                            : 0L;

            SkyTextureBindings cached = cachedTextureBindings;
            if (cached != null
                    && cachedBindlessGeneration == gen
                    && phase.equals(cachedMoonPhase)
                    && celView == cachedCelestialView
                    && endView == cachedEndSkyView
                    && cloudView == cachedCloudsView) {
                return cached;
            }

            GpuSampler nearestClamp =
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            GpuSampler nearestRepeat = RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST);
            GpuSampler linearRepeat = RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR);

            int celestialsSlot = SkyAndCloudUniformsLayout.NO_TEX_SLOT;
            float sunU0 = 0.0f, sunV0 = 0.0f, sunU1 = 1.0f, sunV1 = 1.0f;
            float moonU0 = 0.0f, moonV0 = 0.0f, moonU1 = 1.0f, moonV1 = 1.0f;
            float flashU0 = 0.0f, flashV0 = 0.0f, flashU1 = 1.0f, flashV1 = 1.0f;

            try {
                if (celestials != null) {
                    celestialsSlot =
                            registerBindlessTexture(
                                    registry,
                                    "voxelc:sky/celestials",
                                    celestials.getTextureView(),
                                    nearestClamp);
                    TextureAtlasSprite sun = celestials.getSprite(SUN_SPRITE);
                    if (sun != null) {
                        sunU0 = sun.getU0();
                        sunV0 = sun.getV0();
                        sunU1 = sun.getU1();
                        sunV1 = sun.getV1();
                    }
                    TextureAtlasSprite moon =
                            celestials.getSprite(Identifier.withDefaultNamespace("moon/" + phase));
                    if (moon != null) {
                        moonU0 = moon.getU0();
                        moonV0 = moon.getV0();
                        moonU1 = moon.getU1();
                        moonV1 = moon.getV1();
                    }
                    TextureAtlasSprite flash = celestials.getSprite(END_FLASH_SPRITE);
                    if (flash != null) {
                        flashU0 = flash.getU0();
                        flashV0 = flash.getV0();
                        flashU1 = flash.getU1();
                        flashV1 = flash.getV1();
                    }
                }
            } catch (Throwable ex) {
                logResolveFailureOnce("celestials", ex);
            }

            int endSkySlot = SkyAndCloudUniformsLayout.NO_TEX_SLOT;
            try {
                endSkySlot =
                        resolveSimpleTextureSlot(
                                mc, registry, "voxelc:sky/end_sky", END_SKY_LOCATION, linearRepeat);
            } catch (Throwable ex) {
                logResolveFailureOnce("end_sky", ex);
            }

            int cloudsSlot = SkyAndCloudUniformsLayout.NO_TEX_SLOT;
            int cloudsW = 256;
            int cloudsH = 256;
            try {
                if (cloudsTex != null) {
                    // Always force nearestRepeat (VK_SAMPLER_ADDRESS_MODE_REPEAT + NEAREST) so
                    // sky_and_clouds.slang's
                    // 128-step cloud DDA can replace integer modulo wrapping with hardware REPEAT +
                    // invTexDim FMA.
                    cloudsSlot =
                            registerBindlessTexture(
                                    registry,
                                    "voxelc:sky/clouds",
                                    cloudsTex.getTextureView(),
                                    nearestRepeat);
                    GpuTexture gpuTex = cloudsTex.getTexture();
                    if (gpuTex != null) {
                        cloudsW = Math.max(1, gpuTex.getWidth(0));
                        cloudsH = Math.max(1, gpuTex.getHeight(0));
                    }
                }
            } catch (Throwable ex) {
                logResolveFailureOnce("clouds", ex);
            }

            SkyTextureBindings resolved =
                    new SkyTextureBindings(
                            celestialsSlot,
                            endSkySlot,
                            cloudsSlot,
                            cloudsW,
                            cloudsH,
                            sunU0,
                            sunV0,
                            sunU1,
                            sunV1,
                            moonU0,
                            moonV0,
                            moonU1,
                            moonV1,
                            flashU0,
                            flashV0,
                            flashU1,
                            flashV1);
            cachedBindlessGeneration = gen;
            cachedMoonPhase = phase;
            cachedCelestialView = celView;
            cachedEndSkyView = endView;
            cachedCloudsView = cloudView;
            cachedTextureBindings = resolved;
            return resolved;
        } catch (Throwable ex) {
            logResolveFailureOnce("resolveTextures", ex);
            return SkyTextureBindings.UNBOUND;
        }
    }

    private void logResolveFailureOnce(String stage, Throwable ex) {
        if (markStageFailureLoggedForTest(stage)) {
            LOGGER.warn(
                    "VoxelC sky/cloud texture bindless lookup failed at stage '{}'.", stage, ex);
        }
    }

    /**
     * Marks a lookup stage failure as logged, returning {@code true} on first failure per reload.
     */
    public boolean markStageFailureLoggedForTest(String stage) {
        return switch (stage) {
            case "celestials" -> !loggedCelestialsFailure && (loggedCelestialsFailure = true);
            case "end_sky" -> !loggedEndSkyFailure && (loggedEndSkyFailure = true);
            case "clouds" -> !loggedCloudsFailure && (loggedCloudsFailure = true);
            default -> !loggedResolveFailure && (loggedResolveFailure = true);
        };
    }

    /** Returns the currently cached texture bindings, or {@code null} when invalidated. */
    public SkyTextureBindings cachedTextureBindings() {
        return cachedTextureBindings;
    }

    /**
     * Invalidates cached bindless texture slots and per-stage failure flags without clearing sky
     * state.
     */
    public void invalidateTextureSlots() {
        cachedTextureBindings = null;
        cachedBindlessGeneration = -1L;
        cachedMoonPhase = "";
        cachedCelestialView = 0L;
        cachedEndSkyView = 0L;
        cachedCloudsView = 0L;
        loggedCelestialsFailure = false;
        loggedEndSkyFailure = false;
        loggedCloudsFailure = false;
        loggedResolveFailure = false;
    }

    /**
     * Packs {@link SkyAndCloudUniformsLayout.SkyAndCloudUniforms} (320B) from camera + sky +
     * bindless bindings.
     */
    public static SkyAndCloudUniformsLayout.SkyAndCloudUniforms buildUniforms(
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            CapturedSkyCloudState state,
            SkyTextureBindings tex) {
        Objects.requireNonNull(camFrame, "camFrame");
        CapturedSkyCloudState sky = state != null ? state : CapturedSkyCloudState.noneDefaults();
        SkyTextureBindings bindings = tex != null ? tex : SkyTextureBindings.UNBOUND;

        Matrix4f invViewProj = new Matrix4f(camFrame.camRelViewProj()).invert();
        float[] invMat = new float[16];
        invViewProj.get(invMat);

        Vector3f sunDir = celestialDirection(sky.sunAngle());
        Vector3f moonDir = celestialDirection(sky.moonAngle());
        Vector3f endFlashDir = endFlashDirection(sky.endFlashXAngle(), sky.endFlashYAngle());

        Matrix4f starRot =
                new Matrix4f().rotateY((float) Math.toRadians(-90.0)).rotateX(sky.starAngle());
        Vector3f starRight = starRot.transformDirection(new Vector3f(1.0f, 0.0f, 0.0f)).normalize();
        Vector3f starUp = starRot.transformDirection(new Vector3f(0.0f, 1.0f, 0.0f)).normalize();
        Vector3f starFwd = starRot.transformDirection(new Vector3f(0.0f, 0.0f, 1.0f)).normalize();

        int flags = 0;
        if (sky.darkDisc()) {
            flags |= SkyAndCloudUniformsLayout.FLAG_DARK_DISC;
        }
        if (sky.cloudMode() > 0 && bindings.cloudsSlot() != SkyAndCloudUniformsLayout.NO_TEX_SLOT) {
            flags |= SkyAndCloudUniformsLayout.FLAG_CLOUDS_ENABLED;
        }
        if (sky.cloudMode() >= 2) {
            flags |= SkyAndCloudUniformsLayout.FLAG_CLOUDS_FANCY;
        }

        int texW = Math.max(1, bindings.cloudsWidth());
        int texH = Math.max(1, bindings.cloudsHeight());
        double ticks = (sky.gameTime() % ((long) texW * CLOUD_WRAP_TICKS)) + sky.partialTicks();
        double rawX = camFrame.camPosX() + ticks * CLOUD_SCROLL_SPEED_X;
        double rawZ = camFrame.camPosZ() + CLOUD_OFFSET_Z;
        float cloudWrapTexelX =
                (float) wrapPeriod(rawX / SkyAndCloudUniformsLayout.DEFAULT_CLOUD_CELL_SIZE, texW);
        float cloudWrapTexelZ =
                (float) wrapPeriod(rawZ / SkyAndCloudUniformsLayout.DEFAULT_CLOUD_CELL_SIZE, texH);
        int cloudEarlyOutRevZBits =
                computeCloudEarlyOutRevZBits(
                        camFrame.camRelViewProj(),
                        invViewProj,
                        (flags & SkyAndCloudUniformsLayout.FLAG_CLOUDS_ENABLED) != 0,
                        (flags & SkyAndCloudUniformsLayout.FLAG_CLOUDS_FANCY) != 0,
                        sky.cloudHeight(),
                        (float) camFrame.camPosY(),
                        SkyAndCloudUniformsLayout.DEFAULT_CLOUD_THICKNESS);

        return SkyAndCloudUniformsLayout.builder()
                .invCamRelViewProj(invMat)
                .atmosphere(
                        new SkyAndCloudUniformsLayout.SkyAtmosphere(
                                sky.skyR(),
                                sky.skyG(),
                                sky.skyB(),
                                sky.skyMode(),
                                sky.sunriseR(),
                                sky.sunriseG(),
                                sky.sunriseB(),
                                sky.sunriseA(),
                                0.0f,
                                flags))
                .lighting(
                        new SkyAndCloudUniformsLayout.CelestialLighting(
                                sunDir.x(),
                                sunDir.y(),
                                sunDir.z(),
                                sky.rainBrightness(),
                                moonDir.x(),
                                moonDir.y(),
                                moonDir.z(),
                                sky.moonPhaseIndex(),
                                sky.sunAngle(),
                                sky.endFlashIntensity(),
                                endFlashDir.x(),
                                endFlashDir.y(),
                                endFlashDir.z()))
                .stars(
                        new SkyAndCloudUniformsLayout.StarBasis(
                                starRight.x(),
                                starRight.y(),
                                starRight.z(),
                                sky.starBrightness(),
                                starUp.x(),
                                starUp.y(),
                                starUp.z(),
                                starFwd.x(),
                                starFwd.y(),
                                starFwd.z()))
                .clouds(
                        new SkyAndCloudUniformsLayout.CloudConfig(
                                sky.cloudR(),
                                sky.cloudG(),
                                sky.cloudB(),
                                sky.cloudAlpha(),
                                sky.cloudHeight(),
                                (float) camFrame.camPosY(),
                                cloudWrapTexelX,
                                cloudWrapTexelZ,
                                (float) texW,
                                (float) texH,
                                sky.cloudRangeBlocks(),
                                SkyAndCloudUniformsLayout.DEFAULT_CLOUD_CELL_SIZE,
                                SkyAndCloudUniformsLayout.DEFAULT_CLOUD_THICKNESS))
                .sprites(
                        new SkyAndCloudUniformsLayout.CelestialSprites(
                                bindings.sunU0(),
                                bindings.sunV0(),
                                bindings.sunU1(),
                                bindings.sunV1(),
                                bindings.moonU0(),
                                bindings.moonV0(),
                                bindings.moonU1(),
                                bindings.moonV1(),
                                bindings.flashU0(),
                                bindings.flashV0(),
                                bindings.flashU1(),
                                bindings.flashV1(),
                                bindings.celestialsSlot(),
                                bindings.endSkySlot(),
                                bindings.cloudsSlot(),
                                cloudEarlyOutRevZBits,
                                SkyAndCloudUniformsLayout.DEFAULT_SUN_HALF_EXTENT,
                                SkyAndCloudUniformsLayout.DEFAULT_MOON_HALF_EXTENT))
                .build();
    }

    /**
     * Computes a conservative cloud early-out Reversed-Z bound packed into {@code texSlots.w}:
     * {@code 0} when disabled or indeterminate, {@code -1.0f} bits when the frustum is strictly
     * disjoint from the cloud slab, or {@code > 0} bits giving a conservative upper-bound
     * Reversed-Z closer than any possible cloud hit so opaque pixels with {@code revZ > bound} can
     * skip marching.
     */
    public static int computeCloudEarlyOutRevZBits(
            Matrix4f camRelViewProj,
            Matrix4f invViewProj,
            boolean cloudsEnabled,
            boolean cloudsFancy,
            float cloudHeight,
            float camPosY,
            float cloudThickness) {
        if (!cloudsEnabled || camRelViewProj == null || invViewProj == null) {
            return 0;
        }
        float yBot = cloudHeight - camPosY;
        float thickness = cloudsFancy ? Math.max(cloudThickness, 0.1f) : 0.05f;
        float yTop = yBot + thickness;
        float minCloudDist = Math.max(0.0f, Math.max(yBot, -yTop));
        if (!(minCloudDist > 0.0f) || !Float.isFinite(minCloudDist)) {
            return 0;
        }

        final float[][] sampleNdc = {
            {-1.0f, -1.0f},
            {1.0f, -1.0f},
            {-1.0f, 1.0f},
            {1.0f, 1.0f},
            {0.0f, 0.0f}
        };
        Vector4f nearH = new Vector4f();
        Vector4f farH = new Vector4f();
        Vector4f clipCheck = new Vector4f();
        Vector3f near = new Vector3f();
        Vector3f far = new Vector3f();
        Vector3f dir = new Vector3f();
        float minCornerDirY = Float.POSITIVE_INFINITY;
        float maxCornerDirY = Float.NEGATIVE_INFINITY;
        float maxCloudRevZ = 0.0f;

        for (int i = 0; i < sampleNdc.length; i++) {
            float nx = sampleNdc[i][0];
            float ny = sampleNdc[i][1];
            nearH.set(nx, ny, 1.0f, 1.0f).mul(invViewProj);
            farH.set(nx, ny, 0.001f, 1.0f).mul(invViewProj);
            if (Math.abs(nearH.w) <= 1e-6f || Math.abs(farH.w) <= 1e-6f) {
                return 0;
            }
            near.set(nearH.x / nearH.w, nearH.y / nearH.w, nearH.z / nearH.w);
            far.set(farH.x / farH.w, farH.y / farH.w, farH.z / farH.w);
            if (far.lengthSquared() <= near.lengthSquared()) {
                return 0;
            }
            dir.set(far).sub(near);
            float lenSq = dir.lengthSquared();
            if (!(lenSq > 1e-12f) || !Float.isFinite(lenSq)) {
                return 0;
            }
            dir.mul((float) (1.0 / Math.sqrt(lenSq)));
            if (i < 4) {
                minCornerDirY = Math.min(minCornerDirY, dir.y);
                maxCornerDirY = Math.max(maxCornerDirY, dir.y);
            }
            clipCheck
                    .set(dir.x * minCloudDist, dir.y * minCloudDist, dir.z * minCloudDist, 1.0f)
                    .mul(camRelViewProj);
            if (clipCheck.w <= 1e-6f) {
                return 0;
            }
            float revZ = clipCheck.z / clipCheck.w;
            if (!Float.isFinite(revZ)) {
                return 0;
            }
            maxCloudRevZ = Math.max(maxCloudRevZ, revZ);
        }

        if ((yBot > 0.0f && maxCornerDirY <= -1e-4f) || (yTop < 0.0f && minCornerDirY >= 1e-4f)) {
            return Float.floatToRawIntBits(-1.0f);
        }
        float conservativeRevZ = maxCloudRevZ + 1e-4f;
        if (!(conservativeRevZ > 0.0f) || conservativeRevZ >= 1.0f) {
            return 0;
        }
        return Float.floatToRawIntBits(conservativeRevZ);
    }

    /**
     * Matches {@code SkyRenderer.renderSunMoonAndStars}: Y(-90 deg) then X(angleRad) on local +Y.
     */
    static Vector3f celestialDirection(float angleRad) {
        return new Matrix4f()
                .rotateY((float) Math.toRadians(-90.0))
                .rotateX(angleRad)
                .transformDirection(new Vector3f(0.0f, 1.0f, 0.0f))
                .normalize();
    }

    /**
     * Matches {@code SkyRenderer.renderEndFlash}: Y(180 - yAngle) then X(-90 - xAngle) on local +Y.
     */
    static Vector3f endFlashDirection(float xAngleDeg, float yAngleDeg) {
        return new Matrix4f()
                .rotateY((float) Math.toRadians(180.0f - yAngleDeg))
                .rotateX((float) Math.toRadians(-90.0f - xAngleDeg))
                .transformDirection(new Vector3f(0.0f, 1.0f, 0.0f))
                .normalize();
    }

    private static double wrapPeriod(double value, double period) {
        double m = value - Math.floor(value / period) * period;
        return m >= period ? 0.0 : m;
    }

    private static int resolveSimpleTextureSlot(
            Minecraft mc,
            BindlessTextureRegistry registry,
            String key,
            Identifier id,
            GpuSampler sampler) {
        AbstractTexture tex = mc.getTextureManager().getTexture(id);
        return tex != null
                ? registerBindlessTexture(registry, key, tex.getTextureView(), sampler)
                : SkyAndCloudUniformsLayout.NO_TEX_SLOT;
    }

    private static int registerBindlessTexture(
            BindlessTextureRegistry registry, String key, GpuTextureView view, GpuSampler sampler) {
        long viewHandle = RenderpearlHandleUnwrapper.unwrapView(view);
        long samplerHandle = RenderpearlHandleUnwrapper.unwrapSampler(sampler);
        if (viewHandle == 0L || samplerHandle == 0L) {
            return SkyAndCloudUniformsLayout.NO_TEX_SLOT;
        }
        int slot = registry.registerOrUpdate(key, viewHandle, samplerHandle);
        return slot < 0 ? SkyAndCloudUniformsLayout.NO_TEX_SLOT : slot;
    }
}
